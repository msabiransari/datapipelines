package co.datapipelines.pages.store

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

/**
 * Recursive inspection of an operator distribution for Application module content (original brief line 146):
 * every regular file under the root, and every zip, jar or tar inside it at any depth. A finding is the archive
 * path of an Application JAR or of a class under the Application package.
 */
internal class ApplicationContentScan private constructor() {
    private val findings = mutableListOf<String>()
    private var classes = 0
    private var archives = 0

    data class Result(
        val findings: List<String>,
        val classes: Int,
        val archives: Int,
    )

    private fun inspect(
        label: String,
        name: String,
        bytes: ByteArray,
    ) {
        if (APPLICATION_JAR.matches(name)) findings += label
        if (name.endsWith(".class")) classes++
        if (APPLICATION_CLASS.containsMatchIn(label.substringAfterLast("!/"))) findings += label
        val entries =
            when {
                name.endsWith(".tar") -> tarEntries(bytes)
                ZIP.matches(name) -> zipEntries(bytes)
                else -> return
            }
        archives++
        entries.forEach { (entry, data) -> inspect("$label!/$entry", entry.substringAfterLast('/'), data) }
    }

    companion object {
        private val APPLICATION_JAR = Regex("""application(-[^/]*)?\.jar""")
        private val APPLICATION_CLASS = Regex("""(^|/)co/datapipelines/application/.*\.class$""")
        private val ZIP = Regex(""".*\.(jar|zip|war)""")
        private const val BLOCK = 512

        fun scan(root: Path): Result {
            val scan = ApplicationContentScan()
            val files = Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).sorted().toList() }
            files.forEach { scan.inspect(it.toString(), it.fileName.toString(), Files.readAllBytes(it)) }
            return Result(scan.findings.toList(), scan.classes, scan.archives)
        }

        private fun zipEntries(bytes: ByteArray): List<Pair<String, ByteArray>> =
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                generateSequence { zip.nextEntry }
                    .filterNot { it.isDirectory }
                    .map { it.name to zip.readAllBytes() }
                    .toList()
            }

        /** POSIX ustar with the GNU long-name record, as Gradle's distTar writes it. */
        private fun tarEntries(bytes: ByteArray): List<Pair<String, ByteArray>> {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            var offset = 0
            var longName: String? = null
            while (offset + BLOCK <= bytes.size && bytes[offset] != 0.toByte()) {
                val header = bytes.copyOfRange(offset, offset + BLOCK)
                val size = text(header, 124, 12).trim().toLong(8).toInt()
                val data = bytes.copyOfRange(offset + BLOCK, offset + BLOCK + size)
                val prefix = text(header, 345, 155)
                val name = longName ?: if (prefix.isEmpty()) text(header, 0, 100) else "$prefix/${text(header, 0, 100)}"
                longName = null
                when (header[156].toInt().toChar()) {
                    'L' -> longName = data.toString(Charsets.UTF_8).trimEnd('\u0000')
                    '0', '\u0000' -> entries += name to data
                }
                offset += BLOCK + (size + BLOCK - 1) / BLOCK * BLOCK
            }
            return entries
        }

        private fun text(
            header: ByteArray,
            start: Int,
            length: Int,
        ): String = header.copyOfRange(start, start + length).toString(Charsets.UTF_8).substringBefore('\u0000')
    }
}
