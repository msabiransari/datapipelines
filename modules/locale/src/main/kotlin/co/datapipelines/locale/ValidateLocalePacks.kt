package co.datapipelines.locale

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name

/**
 * The build's check of the packs in a resource directory, run by the `validateLocalePacks` task before the JAR is
 * packaged. It fails with every problem found.
 */
internal object ValidateLocalePacks {
    @JvmStatic
    fun main(args: Array<String>) {
        val catalogs = validate(Path.of(args.single()))
        println("The locale packs are valid: ${catalogs.keys}")
    }

    /** [resourceRoot] is a resource source directory, `src/main/resources`. */
    fun validate(resourceRoot: Path): Map<String, MessageCatalog> {
        val directory = resourceRoot.resolve(LocalePacks.DIRECTORY)
        val present = if (Files.isDirectory(directory)) Files.list(directory).use { it.toList() } else emptyList()
        val byName = present.associateBy { it.name }
        return LocalePacks.load(unexpectedFiles = (byName.keys - LocalePacks.fileNames).sorted()) { fileName ->
            byName[fileName]?.takeIf { Files.isRegularFile(it) }?.let { Files.readAllBytes(it) }
        }
    }
}
