package co.datapipelines.pages.witness

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** Deployment-protected statement on each peer. Its digest covers the separate closed registry, including tombstones. */
class ServingReceipt private constructor(
    val identity: WitnessIdentity,
    val pin: RegistryPin,
    val epoch: Long,
    val admission: Long,
    val witness: WitnessLocation,
    val primary: String?,
    val participantPrimaries: Set<String>,
    val role: String?,
) {
    fun directory(): ((WitnessEntry) -> Unit) -> WitnessHead {
        val target = requireNotNull(witness as? WitnessLocation.Directory)
        return { visitor -> DirectoryReadback.replay(target, identity, visitor) }
    }

    fun databasePin(): PrimaryWitnessPin =
        PrimaryWitnessPin(
            identity,
            requireNotNull(witness as? WitnessLocation.Postgres),
            checkNotNull(primary),
            checkNotNull(role),
            false,
            participantPrimaries,
        )

    companion object {
        /** Only a custodian with independent physical deployment data may publish this document. */
        fun read(
            file: Path,
            expected: UUID,
            target: WitnessLocation,
        ): ServingReceipt {
            val path = file.resolveSibling("${file.fileName}.admission")
            val objectFields = WitnessCoordinates.document(protectedBytes(path))
            require(objectFields["format"] == 1L && objectFields["installation_id"] == expected.toString())
            val location = WitnessCoordinates.location(requireNotNull(objectFields["witness_target"] as? Map<*, *>))
            require(location == target)
            val identity = WitnessIdentity(expected, objectFields.uuid("witness_id"))
            val pin = RegistryPin(objectFields.number("generation"), objectFields.text("digest"))
            val epoch = objectFields.number("epoch")
            val generation = objectFields.number("admission")
            val profile =
                when (location) {
                    is WitnessLocation.Directory -> {
                        require(objectFields.keys == BASE)
                        ServingReceipt(identity, pin, epoch, generation, target, null, emptySet(), null)
                    }

                    is WitnessLocation.Postgres -> {
                        require(objectFields.keys == DATABASE)
                        val ids = requireNotNull(objectFields["participant_primaries"] as? List<*>).map { requireNotNull(it as? String) }
                        require(ids.distinct() == ids)
                        val primary = objectFields.text("system_identifier")
                        ServingReceipt(identity, pin, epoch, generation, target, primary, ids.toSet(), objectFields.text("role"))
                    }
                }
            if (location is WitnessLocation.Postgres) profile.databasePin()
            return profile
        }

        private fun protectedBytes(path: Path): ByteArray {
            require(path.isAbsolute && path.toRealPath() == path && Files.isRegularFile(path, NOFOLLOW_LINKS))
            return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1).also { raw -> require(raw.size in 1..LIMIT) } }
        }

        private fun Map<String, Any?>.text(name: String) = requireNotNull(this[name] as? String).also { require(it.isNotBlank()) }

        private fun Map<String, Any?>.number(name: String) = requireNotNull(this[name] as? Long).also { require(it > 0L) }

        private fun Map<String, Any?>.uuid(name: String) = UUID.fromString(text(name)).also { require(it.toString() == this[name]) }

        private const val LIMIT = 65_536
        private val BASE = setOf("format", "generation", "digest", "epoch", "admission", "installation_id", "witness_id", "witness_target")
        private val DATABASE = BASE + setOf("system_identifier", "participant_primaries", "role")
    }
}
