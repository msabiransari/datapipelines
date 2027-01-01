package co.datapipelines.web.parity

import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Six-family behaviour against a recorded run. `promotion-parity/base.json` was first recorded on #1290's base commit; #1291
 * RE-RECORDED it on its own branch, because envelope v1 replaced the wire those bodies, inventories, refusals and audit
 * details were in. So it proves nothing about the wire before #1291. [ParityScenario] runs over this tree and every member
 * must be equal: inventories, listings, refusals, pushed bodies, stored rows, hashes and audit details.
 *
 * A difference now means that a change moved the envelope v1 behaviour of a built-in family. Where that is meant, the
 * change re-records the file (`build/promotion-parity/observed.json` of this test) and its review reads the difference;
 * where it is not, the change is wrong.
 */
class PromotionBaseParityTest {
    @Test
    fun `all six families behave as the base commit's recorded run`() {
        val observed =
            ParityScene(legacy = true).use { scene ->
                val capture = ParityScenario(scene).run()
                scene.target.inventories.isNotEmpty() shouldBe true
                for (answer in scene.target.inventories) {
                    answer.path("families").has("page") shouldBe false
                    answer.path("families").has("shape") shouldBe false
                }
                scene.target.steps.isNotEmpty() shouldBe true
                scene.target.steps.any { it.has("exposure_stamp") } shouldBe false
                capture
            }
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
