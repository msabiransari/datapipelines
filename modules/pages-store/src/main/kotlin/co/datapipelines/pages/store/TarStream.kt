package co.datapipelines.pages.store

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Collections

/**
 * One directory as a deterministic POSIX tar, produced while it is read. Only plain files and directories are admitted,
 * so an extraction cannot be led outside its own root.
 */
internal class TarStream(
    private val root: Path,
) {
    private class Item(
        val name: String,
        val path: Path,
        val size: Long,
        val directory: Boolean,
    )

    private val items: List<Item> =
        Files.walk(root).use { found -> found.filter { it != root }.sorted().toList() }.map { path ->
            val directory = Files.isDirectory(path, NOFOLLOW_LINKS)
            check(directory || Files.isRegularFile(path, NOFOLLOW_LINKS))
            Item(root.relativize(path).toString() + if (directory) "/" else "", path, if (directory) 0L else Files.size(path), directory)
        }

    val length: Long = items.sumOf { BLOCK + it.size + padding(it.size) } + END

    fun open(): InputStream {
        val parts =
            items.asSequence().flatMap { item ->
                sequence {
                    yield(ByteArrayInputStream(header(item)))
                    if (!item.directory) {
                        yield(Files.newInputStream(item.path, NOFOLLOW_LINKS))
                        yield(ByteArrayInputStream(ByteArray(padding(item.size))))
                    }
                }
            } + sequenceOf<InputStream>(ByteArrayInputStream(ByteArray(END)))
        return SequenceInputStream(Collections.enumeration(LazyParts(parts)))
    }

    /** SequenceInputStream asks for one stream at a time, so one file is open at a time. */
    private class LazyParts(
        private val parts: Sequence<InputStream>,
    ) : AbstractCollection<InputStream>() {
        override val size: Int get() = error("Streamed")

        override fun iterator(): Iterator<InputStream> = parts.iterator()
    }

    private fun header(item: Item): ByteArray {
        val block = ByteArray(BLOCK)

        fun put(
            offset: Int,
            text: ByteArray,
        ) = text.copyInto(block, offset)

        fun octal(
            offset: Int,
            width: Int,
            value: Long,
        ) {
            val digits = value.toString(OCTAL).padStart(width - 1, '0')
            check(digits.length == width - 1)
            put(offset, digits.toByteArray())
        }
        val (prefix, name) = split(item.name)
        put(0, name)
        octal(MODE_AT, SHORT, mode(item.path))
        octal(UID_AT, SHORT, 0L)
        octal(GID_AT, SHORT, 0L)
        octal(SIZE_AT, LONG, item.size)
        octal(TIME_AT, LONG, Files.getLastModifiedTime(item.path, NOFOLLOW_LINKS).toMillis() / MILLIS)
        put(TYPE_AT, (if (item.directory) "5" else "0").toByteArray())
        put(MAGIC_AT, "ustar\u000000".toByteArray())
        put(PREFIX_AT, prefix)
        put(SUM_AT, "        ".toByteArray())
        val sum = block.sumOf { it.toInt() and BYTE_MASK }
        put(SUM_AT, "%06o\u0000 ".format(sum).toByteArray())
        return block
    }

    private fun split(full: String): Pair<ByteArray, ByteArray> {
        if (full.toByteArray(UTF_8).size <= NAME) return ByteArray(0) to full.toByteArray(UTF_8)
        val cut = full.indices.first { full[it] == '/' && full.substring(it + 1).toByteArray(UTF_8).size <= NAME }
        val prefix = full.substring(0, cut).toByteArray(UTF_8)
        check(prefix.size <= PREFIX)
        return prefix to full.substring(cut + 1).toByteArray(UTF_8)
    }

    private fun mode(path: Path): Long =
        Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).sumOf { 1L shl (PosixFilePermission.entries.size - 1 - it.ordinal) }

    private fun padding(size: Long): Int = ((BLOCK - size % BLOCK) % BLOCK).toInt()

    private companion object {
        const val BLOCK = 512
        const val END = 2 * BLOCK
        const val NAME = 100
        const val PREFIX = 155
        const val OCTAL = 8
        const val SHORT = 8
        const val LONG = 12
        const val MODE_AT = 100
        const val UID_AT = 108
        const val GID_AT = 116
        const val SIZE_AT = 124
        const val TIME_AT = 136
        const val SUM_AT = 148
        const val TYPE_AT = 156
        const val MAGIC_AT = 257
        const val PREFIX_AT = 345
        const val MILLIS = 1_000L
        const val BYTE_MASK = 0xFF
    }
}
