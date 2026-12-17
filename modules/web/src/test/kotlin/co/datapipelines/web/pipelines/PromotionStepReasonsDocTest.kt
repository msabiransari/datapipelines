package co.datapipelines.web.pipelines

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * #1291 R3-D6/R3-D9 - the promotion push as two documents tell it, against the code that answers it: the `step_malformed`
 * reasons of `docs/pipeline-contract.md` section 13 and of `docs/rest-api.md` section 18.2 are exactly the `REASON_` constants of
 * [PromotionStepShape], and the JSON examples of section 18.2 are bodies this build reads.
 */
class PromotionStepReasonsDocTest {
    private val declared: Set<String> =
        PromotionStepShape::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.name.startsWith("REASON_") }
            .map { it.apply { isAccessible = true }.get(null) as String }
            .toSet()

    private val catalogue = File(repoRoot(), "docs/pipeline-contract.md").readText()
    private val section =
        File(repoRoot(), "docs/rest-api.md").readText().substringAfter("\n### 18.2 Promotion push").substringBefore("\n### 18.3 ")

    /** The catalogue row's one list: the backticked names after "`details.reason` is one of", up to the first `;`. */
    private fun catalogued(text: String): Set<String> {
        val row = text.lines().single { it.startsWith("| `pipeline.promotion.step_malformed` |") }
        return NAME.findAll(row.substringAfter("`details.reason` is one of").substringBefore(";")).map { it.groupValues[1] }.toSet()
    }

    /** The answer table's `step_malformed` rows: the backticked names after the word `reason`, up to the first `;`. */
    private fun answered(text: String): Set<String> =
        text
            .lines()
            .filter { it.startsWith("| ") && "step_malformed`" in it && "`reason` `" in it }
            .flatMap { row -> NAME.findAll(row.substringAfter("`reason` ").substringBefore(";")).map { it.groupValues[1] } }
            .toSet()

    @Test
    fun `both documents name exactly the reasons the code declares`() {
        declared.size shouldBeGreaterThanOrEqual REASON_FLOOR
        withClue("docs/pipeline-contract.md section 13, step_malformed") { catalogued(catalogue) shouldContainExactlyInAnyOrder declared }
        withClue("docs/rest-api.md section 18.2") { answered(section) shouldContainExactlyInAnyOrder declared }
    }

    @Test
    fun `one renamed reason in either document is seen`() {
        declared.forEach { reason ->
            withClue(reason) {
                catalogued(catalogue.replace("`$reason`", "`${reason}_x`")) shouldNotBe declared
                answered(section.replace("`$reason`", "`${reason}_x`")) shouldNotBe declared
            }
        }
    }

    @Test
    fun `the documented step, receipt and settlement are read by the strict parsers`() {
        val examples = examples()
        val step = examples.single { it.has("entries") }
        val receipt = examples.single { it.has("data") }["data"]
        val (stopped, request) = examples.filter { it.has("reconcile_only") }.partition { it.has("result") }
        request shouldHaveSize 1
        stopped shouldHaveSize 1

        val push = PromotionWireParser.parsePushObject(step as ObjectNode).shouldBeInstanceOf<ParsedPushBody.DataStep>().step
        PromotionAnswerRule.acceptsReceipt(push, receipt) shouldBe true
        val settlement =
            PromotionWireParser.parsePushObject(request.single() as ObjectNode).shouldBeInstanceOf<ParsedPushBody.Reconcile>().request
        stopped.single()["workspace"].asText() shouldBe settlement.workspace
        stopped.single()["source_env"].asText() shouldBe settlement.sourceEnv
        PromotionAnswerRule.acceptsReconcileStopped(settlement, stopped.single()) shouldBe true
    }

    private fun examples(): List<JsonNode> =
        JSON_BLOCK.findAll(section).map { PromotionWireParser.EXACT_STRICT_MAPPER.readTree(it.groupValues[1]) }.toList()

    private fun repoRoot(): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }

    private companion object {
        /** Below this the code's own list was not read. */
        const val REASON_FLOOR = 10
        val NAME = Regex("`([a-z0-9_]+)`")
        val JSON_BLOCK = Regex("```json\\n(.*?)\\n```", RegexOption.DOT_MATCHES_ALL)
    }
}
