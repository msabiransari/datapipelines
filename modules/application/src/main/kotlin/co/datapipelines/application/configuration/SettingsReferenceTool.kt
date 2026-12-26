package co.datapipelines.application.configuration

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * The build's entry point for the generated parts of the manual. `generate` writes the rendered manual to its output file
 * and `check` compares the committed manual with a fresh rendering. Neither starts the application or reads its
 * configuration.
 */
object SettingsReferenceTool {
    private const val USAGE = "usage: generate|check <settings.yml> <configuration.md> <output.md>"
    private const val ARGUMENTS = 4

    @JvmStatic
    fun main(args: Array<String>) {
        val problem = run(args.toList())
        if (problem != null) {
            System.err.println(problem)
            exitProcess(1)
        }
    }

    /** Does the work and returns what is wrong, or null. In both modes the output file receives the fresh rendering. */
    fun run(args: List<String>): String? {
        if (args.size != ARGUMENTS || args[0] !in setOf("generate", "check")) return USAGE
        val (settings, manual, output) = args.drop(1).map(Path::of)
        return try {
            val committed = Files.readString(manual)
            val rendered = SettingsReferenceRenderer.render(SettingsCatalogLoader.loadReference(Files.readAllBytes(settings)), committed)
            output.toAbsolutePath().parent?.let(Files::createDirectories)
            Files.writeString(output, rendered)
            if (args[0] == "check") difference(committed, rendered) else null
        } catch (e: SettingsCatalogException) {
            e.message
        }
    }

    private fun difference(
        committed: String,
        rendered: String,
    ): String? {
        if (committed == rendered) return null
        val (old, new) = committed.lines() to rendered.lines()
        val at = old.zip(new).indexOfFirst { (a, b) -> a != b }.takeIf { it >= 0 } ?: minOf(old.size, new.size)
        val key = Regex("^(?:\\| |- )`([^`]+)`").find(new.getOrElse(at) { "" })?.let { " (`${it.groupValues[1]}`)" }.orEmpty()
        return "docs/configuration.md does not match config/settings.yml from line ${at + 1}$key. " +
            "Edit config/settings.yml and run ./gradlew :modules:application:generateSettingsReference"
    }
}
