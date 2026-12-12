package co.datapipelines.datasources

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager

/** Stages engine-version and platform-specific test extensions checked against the shipped manifest. */
internal object VerifiedDuckDbExtensions {
    private const val COPY_BUF_BYTES = 8_192

    fun prepareVerifiedExtensions(
        root: Path,
        targetRoot: Path,
        needed: List<String>,
    ): Path {
        val coreVersion = queryDuckDbCoreVersion()
        val platform = containerPlatform()
        val manifest = parseExtensionManifest(root.resolve("deploy/duckdb-extensions.sha256"))
        val targetDir = Files.createDirectories(targetRoot.resolve(coreVersion).resolve(platform))
        val missing = copyOrFindMissing(needed, coreVersion, platform, manifest, targetDir)
        if (missing.isNotEmpty()) {
            bootstrapMissingExtensions(targetRoot, missing)
        }
        verifyDigests(needed, coreVersion, platform, manifest, targetDir)
        return targetRoot
    }

    private fun copyOrFindMissing(
        needed: List<String>,
        coreVersion: String,
        platform: String,
        manifest: Map<String, String>,
        targetDir: Path,
    ): List<String> {
        val candidates =
            listOf(
                Path.of("/opt/duckdb/extensions"),
                Path.of(System.getProperty("user.home"), ".duckdb", "extensions"),
            )
        val missing = mutableListOf<String>()
        for (ext in needed) {
            val relKey = "$coreVersion/$platform/$ext.duckdb_extension"
            val expectedSha = requireNotNull(manifest[relKey]) { "Missing $relKey in deploy/duckdb-extensions.sha256" }
            val matched = candidates.map { it.resolve(relKey) }.firstOrNull { Files.isRegularFile(it) && sha256Hex(it) == expectedSha }
            if (matched != null) {
                Files.copy(matched, targetDir.resolve("$ext.duckdb_extension"))
            } else {
                missing += ext
            }
        }
        return missing
    }

    private fun bootstrapMissingExtensions(
        targetRoot: Path,
        missing: List<String>,
    ) {
        DriverManager.getConnection("jdbc:duckdb:").use { duck ->
            duck.createStatement().use { st ->
                st.execute("SET extension_directory = '${targetRoot.toAbsolutePath()}'")
                missing.forEach { ext -> st.execute("INSTALL $ext") }
            }
        }
    }

    private fun verifyDigests(
        needed: List<String>,
        coreVersion: String,
        platform: String,
        manifest: Map<String, String>,
        targetDir: Path,
    ) {
        for (ext in needed) {
            val relKey = "$coreVersion/$platform/$ext.duckdb_extension"
            val expectedSha = manifest.getValue(relKey)
            val actualSha = sha256Hex(targetDir.resolve("$ext.duckdb_extension"))
            check(actualSha == expectedSha) { "Extension digest mismatch for $relKey: expected $expectedSha, got $actualSha" }
        }
    }

    private fun queryDuckDbCoreVersion(): String =
        DriverManager.getConnection("jdbc:duckdb:").use { duck ->
            duck.createStatement().use { st ->
                st.executeQuery("PRAGMA version").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    private fun containerPlatform(): String =
        when (System.getProperty("os.arch").lowercase()) {
            "aarch64", "arm64" -> "linux_arm64"
            else -> "linux_amd64"
        }

    private fun parseExtensionManifest(path: Path): Map<String, String> =
        Files
            .readAllLines(path)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val parts = line.split(Regex("\\s+"), limit = 2)
                parts[1] to parts[0]
            }

    private fun sha256Hex(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(COPY_BUF_BYTES)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
