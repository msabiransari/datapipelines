package co.datapipelines.pages.store

import co.datapipelines.pages.witness.CustodyFile
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.util.UUID

/** Custodian-only record retained across an ambiguous witness commit and registry distribution. */
internal class EnrollmentAttempt(
    registry: Path,
    identity: WitnessIdentity,
    previous: WitnessHead?,
    epoch: Long,
    generation: Long,
    before: RegistryPin?,
    after: RegistryPin,
) {
    private val path = registry.resolveSibling("${registry.fileName}.attempt.json")
    private val context =
        mapOf(
            "format" to 1L,
            "installation_id" to identity.installation.toString(),
            "witness_id" to identity.witness.toString(),
            "predecessor_digest" to previous?.digest,
            "predecessor_sequence" to previous?.sequence,
            "predecessor_fence" to previous?.fence,
            "epoch" to epoch,
            "admission_generation" to generation,
            "before_generation" to before?.generation,
            "before_digest" to before?.digest,
            "after_generation" to after.generation,
            "after_digest" to after.digest,
        )

    init {
        require(previous == null || previous.identity == identity)
        require(epoch >= 0 && generation > 0 && after.generation == Math.incrementExact(before?.generation ?: 0L))
    }

    /** The host has already verified virginity or continuity, drained peers and fenced writers. */
    fun resume(): UUID = uuid(read())

    fun begin(): UUID {
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            val id = UUID.randomUUID()
            val record = context + mapOf("attempt_id" to id.toString(), "seed" to null)
            CustodyFile.publish(path, WitnessCoordinates.encode(record)) { requireHistory(Files.notExists(path, NOFOLLOW_LINKS)) }
        }
        return uuid(read())
    }

    fun intent(id: UUID): ByteArray? {
        val record = read()
        requireHistory(uuid(record) == id)
        return if (record["seed"] == null) null else WitnessCoordinates.encode(record)
    }

    /** A retry at the original head must rederive the same intent byte for byte. */
    fun prepare(
        id: UUID,
        verified: ByteArray,
    ): ByteArray {
        val record = read()
        requireHistory(uuid(record) == id)
        val seed = WitnessCoordinates.document(verified)
        requireHistory(REQUEST.all { seed[it] == record[it] } && seed.keys.containsAll(REQUEST))
        val next = WitnessCoordinates.encode(record + ("seed" to seed))
        if (record["seed"] == null) {
            CustodyFile.publish(path, next) { requireHistory(read() == record) }
        } else {
            requireHistory(next.contentEquals(WitnessCoordinates.encode(record)))
        }
        return next
    }

    /** Caller has reread the exact committed seed and verified every published peer. */
    fun complete(
        id: UUID,
        committed: ByteArray,
    ) {
        val expected = intent(id) ?: throw StoreRefusal(StoreFailure.HOLD)
        requireHistory(committed.contentEquals(expected))
        Files.delete(path)
        FileChannel.open(path.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun uuid(record: Map<String, Any?>): UUID {
        val raw = record["attempt_id"] as? String ?: throw StoreRefusal(StoreFailure.HOLD)
        return try {
            UUID.fromString(raw).also { requireHistory(it.toString() == raw) }
        } catch (_: IllegalArgumentException) {
            throw StoreRefusal(StoreFailure.HOLD)
        }
    }

    private fun read(): Map<String, Any?> {
        requireHistory(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toRealPath() == path)
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
        requireHistory(bytes.size <= LIMIT)
        val record =
            try {
                WitnessCoordinates.document(bytes)
            } catch (_: IllegalArgumentException) {
                throw StoreRefusal(StoreFailure.HOLD)
            }
        requireHistory(record.keys == context.keys + setOf("attempt_id", "seed"))
        requireHistory(context.all { (key, value) -> record[key] == value })
        requireHistory(bytes.contentEquals(WitnessCoordinates.encode(record)))
        return record
    }

    private companion object {
        const val LIMIT = 1_048_576
        val REQUEST = setOf("format", "installation_id", "attempt_id", "predecessor_digest")
    }
}
