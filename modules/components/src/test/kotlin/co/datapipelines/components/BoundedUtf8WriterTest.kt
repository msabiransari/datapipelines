package co.datapipelines.components

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The response bound counts UTF-8 bytes as they are written and stops at the first excess byte. */
class BoundedUtf8WriterTest {
    @Test
    fun `multibyte and surrogate text fits exactly and one byte less overflows`() {
        val text = "aé€😀" // 1 + 2 + 3 + 4 bytes
        BoundedUtf8Writer(10, keep = true).apply { write(text) }.bytes().size shouldBe 10
        assertThrows<ResponseOverflow> { BoundedUtf8Writer(9, keep = true).write(text) }
    }

    @Test
    fun `a surrogate pair split across writes is counted once`() {
        val writer = BoundedUtf8Writer(4, keep = true)
        val emoji = "😀"
        writer.write(emoji.substring(0, 1))
        writer.write(emoji.substring(1))
        writer.bytes().toString(Charsets.UTF_8) shouldBe emoji
    }

    @Test
    fun `count-only mode keeps nothing`() {
        val writer = BoundedUtf8Writer(100, keep = false)
        writer.write("hello")
        writer.bytes().size shouldBe 0
    }
}
