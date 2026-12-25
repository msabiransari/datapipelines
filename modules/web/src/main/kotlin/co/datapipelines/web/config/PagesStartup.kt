package co.datapipelines.web.config

import co.datapipelines.pages.PagesCapabilities
import org.springframework.core.env.Environment
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** A single immutable result per Spring context. Config validation and all post-migration consumers share it. */
class PagesStartup(
    private val environment: Environment,
) {
    private val inventory by lazy { load() }
    internal val enrolled = environment.getProperty(MODE) == "enrolled"

    internal fun verified(): PagesCapabilities = checkNotNull(inventory.value) { inventory.problem.orEmpty() }

    /** A named setting only. Mount contents, enrollment pins and operator paths never reach the startup log. */
    fun violation(): String? = inventory.problem

    private fun load(): Inventory {
        val packaged = packaged()
        val local = packaged.value ?: return packaged
        val path = environment.getProperty(FILE)
        val digest = environment.getProperty(SHA)
        if (path == null && digest == null && !enrolled) return Inventory(value = local)
        if (path.isNullOrBlank() || digest == null || !shaPattern.matches(digest)) {
            return Inventory(problem = "$FILE requires an absolute path and $SHA requires a lowercase SHA-256 digest.")
        }
        return mounted(local, path, digest)
    }

    private fun packaged(): Inventory =
        try {
            val stream = requireNotNull(javaClass.getResourceAsStream(RESOURCE))
            Inventory(value = PagesCapabilities.verifyBuild(stream.use { it.readBytes() }))
        } catch (_: IOException) {
            Inventory(problem = "Unreadable classpath:$RESOURCE")
        } catch (_: IllegalArgumentException) {
            Inventory(problem = "Invalid classpath:$RESOURCE")
        }

    private fun mounted(
        local: PagesCapabilities,
        path: String,
        digest: String,
    ): Inventory =
        try {
            val mount = Path.of(path)
            require(mount.isAbsolute)
            val bytes = Files.readAllBytes(mount)
            val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (actual != digest) {
                Inventory(problem = "$SHA does not match $FILE.")
            } else {
                val fleet = PagesCapabilities.decode(bytes)
                require(local.covers(fleet))
                Inventory(value = fleet)
            }
        } catch (_: IOException) {
            Inventory(problem = "Cannot read $FILE.")
        } catch (_: IllegalArgumentException) {
            Inventory(problem = "Invalid or unsupported $FILE.")
        }

    private class Inventory(
        val value: PagesCapabilities? = null,
        val problem: String? = null,
    )

    companion object {
        const val FILE = "DP_PAGES_FLEET_CAPABILITIES_FILE"
        const val SHA = "DP_PAGES_FLEET_CAPABILITIES_SHA256"
        const val MODE = "DP_PAGES_ADMISSION_MODE"
        const val RESOURCE = PagesCapabilities.RESOURCE
        private val shaPattern = Regex("[a-f0-9]{64}")
    }
}
