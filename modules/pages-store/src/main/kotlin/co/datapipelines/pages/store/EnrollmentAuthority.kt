package co.datapipelines.pages.store

import co.datapipelines.pages.witness.RegistryPin
import java.nio.file.Path
import java.util.UUID

/** Checked external deployment history, never reconstructed by observing an empty participant. */
internal class EnrollmentAuthority private constructor(
    val pins: Map<String, Any?>,
    val installation: UUID,
    val epoch: Long,
    val admission: Long,
    val phase: History,
    val registry: RegistryPin?,
    val peers: List<Path>,
) {
    enum class History { VIRGIN, ENROLLED }

    companion object {
        fun verified(
            fields: Map<String, Any?>,
            profile: StoreProfile,
        ): EnrollmentAuthority {
            require(fields.keys == KEYS && fields["format"] == 1L)
            val raw = requireNotNull(fields["witness_pin"] as? Map<*, *>)
            val pins = raw.entries.associate { requireNotNull(it.key as? String) to it.value }
            require(pins["installation_id"] == profile.installation.toString())
            require(fields["enrollment_file"] == profile.enrollment.toString())
            val phase = History.entries.single { it.name.lowercase() == fields["history"] }
            val pin =
                if (phase == History.VIRGIN) {
                    require(fields["generation"] == null && fields["digest"] == null)
                    null
                } else {
                    RegistryPin(fields.number("generation"), requireNotNull(fields["digest"] as? String))
                }
            val peers =
                requireNotNull(fields["peers"] as? List<*>).map {
                    val path = Path.of(requireNotNull(it as? String))
                    require(path.isAbsolute && path.normalize() == path && path != profile.enrollment)
                    path
                }
            require(peers.isNotEmpty() && peers.distinct().size == peers.size)
            require(fields["fenced"] == true)
            return EnrollmentAuthority(pins, profile.installation, fields.number("epoch"), fields.number("admission"), phase, pin, peers)
        }

        private fun Map<String, Any?>.number(key: String): Long = requireNotNull(this[key] as? Long).also { require(it > 0) }

        private val KEYS =
            setOf("format", "history", "witness_pin", "epoch", "admission", "generation", "digest", "peers", "enrollment_file", "fenced")
    }
}
