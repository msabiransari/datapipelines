package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** The deployment supplies the digest independently. No admission path reopens the file after hashing. */
internal object EnrollmentFleet {
    fun read(environment: Map<String, String>): PagesCapabilities {
        val file = Path.of(environment.getValue("DP_PAGES_FLEET_CAPABILITIES_FILE"))
        val digest = environment.getValue("DP_PAGES_FLEET_CAPABILITIES_SHA256")
        require(file.isAbsolute && file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
        require(bytes.size in 1..LIMIT)
        require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == digest)
        return PagesCapabilities.decode(bytes)
    }

    /** Host admission supplies one verified packaged inventory per resolved serving image under the custody lock. */
    fun verifyIntersection(
        proposed: PagesCapabilities,
        images: List<PagesCapabilities>,
    ) {
        require(images.isNotEmpty())
        val catalog = images.map { it.catalogIds }.reduce { left, right -> left.intersect(right) }
        require(proposed.catalogIds == catalog)
        require(proposed.schemas == intersection(images.map { it.schemas }))
        require(proposed.writers == intersection(images.map { it.writers }))
    }

    private fun intersection(members: List<Map<String, IntRange>>): Map<String, IntRange> =
        buildMap {
            members.first().forEach { (name, initial) ->
                val supported =
                    members.drop(1).fold(initial) { current, inventory ->
                        val next = inventory[name] ?: IntRange.EMPTY
                        maxOf(current.first, next.first)..minOf(current.last, next.last)
                    }
                if (!supported.isEmpty()) put(name, supported)
            }
        }

    private const val LIMIT = 1_048_576
}
