package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PortableDesignTest {
    private val bytes = PagesFixtures.staticPage("/portable").toByteArray()

    private fun decode(
        body: ByteArray,
        format: Int,
    ) = PortableDesign.decode(DesignKind.PAGE, body, format, body.size, 64)

    private fun wrap(body: String) = """{"version":17,"pins":[],"definition":$body}""".toByteArray()

    @Test
    fun `the same released body keeps identical canonical wire content and digest across both page formats`() {
        val text = bytes.decodeToString()
        val page = decode(wrap(text), 1)
        val second = decode(page.encode(2), 2)
        second.version shouldBe 17
        page.digest shouldBe second.digest
        page.encode(1).contentEquals(second.encode(2)) shouldBe true
        val sample = decode(wrap(text.replaceFirst("{", """{"demo":{"inputs":{},"rows":{}},""")), 2)
        (sample.digest == page.digest) shouldBe false
        sample.schemaFormat shouldBe 2
        shouldThrow<DatapipelinesException> { sample.encode(1) }.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
        shouldThrow<IllegalArgumentException> { decode(sample.encode(2), 1) }
        shouldThrow<IllegalArgumentException> { decode(wrap(text), 3) }
    }

    @Test
    fun `the receiver bounds the envelope and rejects extra local fields and duplicate keys`() {
        val json = wrap(bytes.decodeToString())

        fun reject(prefix: String) {
            shouldThrow<IllegalArgumentException> { decode(json.decodeToString().replaceFirst("{", "{$prefix,").toByteArray(), 1) }
        }
        reject(""""version":1""")
        reject(""""workspace":"other"""")
        reject(""""approval":true""")
        shouldThrow<IllegalArgumentException> { PortableDesign.decode(DesignKind.PAGE, json, 1, json.size - 1, 64) }
        shouldThrow<IllegalArgumentException> { PortableDesign.decode(DesignKind.PAGE, json, 1, json.size, 1) }
        shouldThrow<IllegalArgumentException> { PortableDesign.decode(DesignKind.SHAPE, json, 1, json.size, 64) }
    }
}
