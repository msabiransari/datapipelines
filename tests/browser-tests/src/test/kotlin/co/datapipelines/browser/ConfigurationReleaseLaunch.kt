package co.datapipelines.browser

import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * The one builder of this module's commands that launch a packaged release (#1367). The selected JAR alone supplies the classes
 * and the catalog. What could add to either is refused here, before a process exists.
 */
internal object ConfigurationReleaseLaunch {
    private val passive = listOf("-Djava.io.tmpdir=", "-Xmx")
    private val jvmOptions = setOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH")

    fun server(
        release: Path,
        directory: Path,
        arguments: List<String>,
        environment: Map<String, String>,
        options: List<String>,
    ): List<String> {
        val other = options.firstOrNull { option -> passive.none(option::startsWith) }
        require(other == null) { "The launch sets ${other?.substringBefore('=')}" }
        environment.keys.firstOrNull(::changesTheClasses)?.let { throw IllegalArgumentException("The environment sets $it") }
        val place = directory.toRealPath()
        require(!place.startsWith(checkout())) { "The release would run inside the checkout" }
        require(Files.notExists(place.resolve("loader.properties"))) { "The working directory holds loader.properties" }
        return options + listOf("-jar", release.toString()) + arguments
    }

    /** Takes from a child what this JVM inherited and [server] refuses to set. */
    fun clean(environment: MutableMap<String, String>) {
        environment.keys.removeAll { changesTheClasses(it) }
    }

    fun digest(release: Path): String {
        val sum = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(release).use { DigestInputStream(it, sum).transferTo(OutputStream.nullOutputStream()) }
        return sum.digest().joinToString("") { "%02x".format(it) }
    }

    private fun changesTheClasses(name: String): Boolean =
        name in jvmOptions || name.lowercase().replace('_', '.').let { it.startsWith("loader.") || it.endsWith(".catalog") }

    private fun checkout(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
            .toRealPath()
}
