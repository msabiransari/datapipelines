package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.CustodyFile
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * The closed six-member object a custodian reviews and approves. [prior] is [SettlementPackage.HISTORICAL_UNKNOWN]
 * only for a verified legacy registry, written as the literal `"format-1"`.
 */
internal data class MigrationProposal(
    val operationId: UUID,
    val tuple: BindingTuple,
    val expectedGeneration: Long,
    val prior: SettlementPackage,
    val proposed: SettlementPackage,
    val replacement: EnrollmentRecord,
) {
    val conversion: Boolean get() = prior == SettlementPackage.HISTORICAL_UNKNOWN

    fun encode(): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "operation_id" to operationId.toString(),
                "tuple" to RegistryCodec.tupleFields(tuple),
                "expected_generation" to expectedGeneration,
                "prior" to if (conversion) LEGACY else token(prior),
                "proposed" to token(proposed),
                "replacement" to RegistryCodec.fields(replacement),
            ),
        )

    companion object {
        private const val LEGACY = "format-1"
        private val MEMBERS = setOf("operation_id", "tuple", "expected_generation", "prior", "proposed", "replacement")

        /** Accepts only the canonical bytes [encode] writes, so every later comparison can compare bytes. */
        fun decode(bytes: ByteArray): MigrationProposal {
            val fields = WitnessCoordinates.document(bytes)
            require(fields.keys == MEMBERS)
            val proposal =
                MigrationProposal(
                    UUID.fromString(requireNotNull(fields["operation_id"] as? String)),
                    RegistryCodec.tuple(requireNotNull(fields["tuple"] as? Map<*, *>)),
                    requireNotNull(fields["expected_generation"] as? Long),
                    if (fields["prior"] == LEGACY) SettlementPackage.HISTORICAL_UNKNOWN else selection(fields["prior"]),
                    selection(fields["proposed"]),
                    RegistryCodec.decode(WitnessCoordinates.encode(replacementFields(fields["replacement"]))),
                )
            require(proposal.replacement.generation == Math.incrementExact(proposal.expectedGeneration))
            require(proposal.encode().contentEquals(bytes))
            return proposal
        }

        private fun replacementFields(value: Any?): Map<String, Any?> =
            requireNotNull(value as? Map<*, *>).entries.associate { requireNotNull(it.key as? String) to it.value }

        private fun token(selection: SettlementPackage): Long? =
            when (selection) {
                SettlementPackage.ORDINARY -> null
                SettlementPackage.V1 -> 1L
                SettlementPackage.HISTORICAL_UNKNOWN -> throw IllegalArgumentException("No selection token")
            }

        private fun selection(value: Any?): SettlementPackage =
            when (value) {
                null -> SettlementPackage.ORDINARY
                1L -> SettlementPackage.V1
                else -> throw IllegalArgumentException("Invalid selection")
            }
    }
}

/** One migration file beside the authoritative registry: a regular `0600` file owned by the custodian, never a link. */
internal class MigrationSidecar(
    registry: Path,
    suffix: String,
) {
    val path: Path = registry.resolveSibling("${registry.fileName}$suffix")

    fun exists(): Boolean = Files.exists(path, NOFOLLOW_LINKS)

    /** Throws unless the file is safe and its content is one canonical proposal. */
    fun read(): MigrationProposal {
        requireSafe()
        return MigrationProposal.decode(Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) })
    }

    /** A malformed but safely owned file is just not the pending operation; an unsafe one refuses. */
    fun readOrNull(): MigrationProposal? {
        if (!exists()) return null
        requireSafe()
        return runCatching { read() }.getOrNull()
    }

    fun write(proposal: MigrationProposal) {
        if (exists()) requireSafe()
        CustodyFile.publish(path, proposal.encode()) { if (exists()) requireSafe() }
    }

    fun moveTo(
        target: MigrationSidecar,
        replace: Boolean = false,
    ) {
        if (replace) {
            Files.move(path, target.path, ATOMIC_MOVE, REPLACE_EXISTING)
        } else {
            check(!target.exists())
            Files.move(path, target.path, ATOMIC_MOVE)
        }
        sync()
    }

    fun remove() {
        if (Files.deleteIfExists(path)) sync()
    }

    private fun requireSafe() {
        val facts = Files.readAttributes(path, "unix:mode,uid,nlink", NOFOLLOW_LINKS)
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        check(Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) == PosixFilePermissions.fromString("rw-------"))
        check(facts["uid"] == Files.getAttribute(Path.of("/proc/self"), "unix:uid") && facts["nlink"] == 1)
    }

    private fun sync() {
        FileChannel.open(path.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private companion object {
        const val LIMIT = 1_048_576
    }
}
