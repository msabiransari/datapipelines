package co.datapipelines.web.parity

import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Six-family behaviour against the commit this round started from (#1290 A2). `promotion-parity/base.json` is what
 * [ParityScenario] recorded on that commit's own production sources; here the same scenario runs over this tree and every
 * member must be equal: inventories, listings, refusals, pushed bodies, stored rows, hashes and audit details.
 */
class PromotionBaseParityTest {
    @Test
    fun `all six families behave as the base commit's recorded run`() {
        val observed = ParityScene().use { ParityScenario(it).run() }
        ParityFiles.write("observed.json", observed)
        val base = javaClass.getResource("/promotion-parity/base.json").shouldNotBeNull()
        val expected = ParityTarget.EXACT.readTree(base.readBytes())

        observed.fieldNames().asSequence().toList() shouldBe expected.fieldNames().asSequence().toList()
        expected.fieldNames().forEach { member ->
            withClue(member) { observed[member].toPrettyString() shouldBe expected[member].toPrettyString() }
        }
    }
}

/** Where a run leaves what it observed, for the base capture and for a reader of a failure. */
internal object ParityFiles {
    fun write(
        name: String,
        value: Any,
    ) {
        val directory = File("build/promotion-parity").apply { mkdirs() }
        File(directory, name).writeText(ParityTarget.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n")
    }
}
