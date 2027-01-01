package co.datapipelines.pages.store

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The stored objects below one directory root whose identifiers start with a prefix, links not followed.
 *
 * An upload writes its bytes to a staged file beside the object and removes that file when it ends, so a staged file can be
 * gone between the directory read and the read of its attributes. Only that absence is passed over. A stored object is never
 * removed, so its absence, like every other failure, ends the listing.
 */
internal class StoredObjectListing(
    private val objectsRoot: Path,
    private val prefix: String,
) : SimpleFileVisitor<Path>() {
    private val found = mutableListOf<String>()

    fun sorted(): List<String> = found.sorted()

    override fun visitFile(
        file: Path,
        attrs: BasicFileAttributes,
    ): FileVisitResult {
        val id = objectsRoot.relativize(file).toString().replace('\\', '/')
        if (attrs.isRegularFile && id.startsWith(prefix) && !id.endsWith(STAGED)) found.add(id)
        return FileVisitResult.CONTINUE
    }

    override fun visitFileFailed(
        file: Path,
        exc: IOException,
    ): FileVisitResult = if (exc is NoSuchFileException && "${file.fileName}".endsWith(STAGED)) FileVisitResult.CONTINUE else throw exc

    companion object {
        const val STAGED = ".staged"
    }
}
