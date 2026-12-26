package co.datapipelines.integration

import java.nio.file.Files
import java.nio.file.Path

/**
 * The one builder of the commands that launch a packaged release (#1367). The selected JAR alone supplies the classes and the
 * catalog, so anything that could add or replace either is refused here, before a process exists.
 */
internal object PackagedLaunch {
    private const val COMMAND_MAIN = "co.datapipelines.web.admin.DpAdminMain"
    private const val LAUNCHER = "org.springframework.boot.loader.launch.PropertiesLauncher"

    /** Neither adds a class nor a catalog. The wrapper's own log layout is a resource inside the release. */
    private val passive = listOf("-Djava.io.tmpdir=", "-Xmx", "-Dlogging.config=classpath:")
    private val jvmOptions = setOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH")

    /** `java -jar` over [jar], its ordinary main. */
    fun server(
        jar: Path,
        directory: Path,
        arguments: List<String>,
        environment: Map<String, String> = emptyMap(),
        options: List<String> = emptyList(),
    ): List<String> = checked(options + listOf("-jar", jar.toString()) + arguments, jar, directory, environment)

    /** [wrapper] is the shipped script's own command line over [jar]. */
    fun command(
        jar: Path,
        directory: Path,
        wrapper: List<String>,
        environment: Map<String, String> = emptyMap(),
        options: List<String> = emptyList(),
    ): List<String> = checked(options + wrapper, jar, directory, environment)

    /** Takes from a child what this JVM inherited and [checked] refuses to set. */
    fun clean(environment: MutableMap<String, String>) {
        environment.keys.removeAll { changesTheClasses(it) }
    }

    private fun checked(
        invocation: List<String>,
        jar: Path,
        directory: Path,
        environment: Map<String, String>,
    ): List<String> {
        val entry = invocation.indexOfFirst { it == "-jar" || it == "-cp" }
        require(entry >= 0) { "the command names no release" }
        require(invocation[entry + 1] == jar.toString()) { "the class path is not the selected release alone" }
        val options = invocation.take(entry).filterNot { option -> passive.any(option::startsWith) }
        if (invocation[entry] == "-jar") {
            require(options.isEmpty()) { "a server launch sets ${options.first().substringBefore('=')}" }
        } else {
            require(options == listOf("-Dloader.main=$COMMAND_MAIN")) { "a command launch sets another loader option or main" }
            require(invocation[entry + 2] == LAUNCHER) { "a command launch names another launcher" }
        }
        environment.keys.firstOrNull(::changesTheClasses)?.let { throw IllegalArgumentException("the environment sets $it") }
        val place = directory.toRealPath()
        require(!place.startsWith(PackagedDpAdmin.repoRoot().toPath().toRealPath())) { "the release would run inside the checkout" }
        require(Files.notExists(place.resolve("loader.properties"))) { "the working directory holds loader.properties" }
        return invocation
    }

    /** The launcher reads its settings from the environment as written, with underscores, and in upper case. */
    private fun changesTheClasses(name: String): Boolean =
        name in jvmOptions || name.lowercase().replace('_', '.').let { it.startsWith("loader.") || it.endsWith(".catalog") }
}
