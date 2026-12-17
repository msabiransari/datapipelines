package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1291 R3-D4 - the bound of one step follows `datapipelines.web.max-request-bytes`, a plan has none, and a passed bound is
 * the sender's refused press or the receiver's malformed step, never an uncaught argument failure.
 */
class PromotionWireLimitsTest {
    private val raised = PromotionWireLimits(8L * MIB)
    private val payloads = mockk<PromotionStepPayloads>()

    @Test
    fun `a plan over 4 MiB of steps each under the cap is serialized with one plan digest`() {
        val built = serialize(PromotionWireLimits(), bodies = List(STEPS) { "x".repeat(LARGE_BODY) })

        val pushes = (built as PromotionSendExecutor.BuiltSteps.Ready).pushes
        pushes shouldHaveSize STEPS
        pushes.sumOf { it.rawBytes.size } shouldBeGreaterThan 4 * MIB
        pushes.forEach { (it.rawBytes.size <= RequestLimits.DEFAULT_MAX_REQUEST_BYTES) shouldBe true }
        pushes.map { it.step.planSha256 }.distinct() shouldBe listOf(PromotionWireParser.planSha256(pushes.map { it.step }))
        pushes.forEach { it.step.payloadSha256 shouldBe PromotionWireParser.payloadSha256(it.step) }
    }

    @Test
    fun `a third step over the cap refuses the press and names the configured value`() {
        val refused =
            shouldThrow<ApiException> { serialize(PromotionWireLimits(), listOf("a", "b", "x".repeat(2 * MIB))) }

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
        refused.details shouldBe mapOf("limit" to "max_request_bytes", "maximum" to 2 * MIB)
        refused.message.orEmpty() shouldContain "datapipelines.web.max-request-bytes"
        refused.message.orEmpty() shouldContain "Nothing was sent"
    }

    @Test
    fun `serialized bytes over the cap refuse the press when the canonical form is under it`() {
        // A decimal's trailing zeros travel on the wire and are not in the canonical form.
        val zeros = """{"n":[${List(ZEROS) { "1.00000000000000000000" }.joinToString(",")}]}"""
        val cap = PromotionWireLimits(ZEROS * 10L)

        val refused = shouldThrow<ApiException> { serializePayloads(cap, listOf(payload(zeros))) }

        refused.details shouldBe mapOf("limit" to "max_request_bytes", "maximum" to ZEROS * 10)
    }

    @Test
    fun `every other bound refuses the press too, with a number only where the bound is one`() {
        fun detailsOf(payload: ObjectNode) =
            shouldThrow<ApiException> { serializePayloads(PromotionWireLimits(), listOf(payload)) }
                .also { it.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED }
                .details

        detailsOf(payload("""{"n":1e2000}""")) shouldBe mapOf("limit" to "max_numeric_digits", "maximum" to 1024)
        detailsOf(payload(nested(DEPTH_PAST))) shouldBe mapOf("limit" to "max_depth", "maximum" to 64)
        detailsOf(payload("{}").put("s", "\uD800")) shouldBe mapOf("limit" to "unpaired_surrogate")
    }

    @Test
    fun `the limit follows the configured cap - 5 MiB passes a configured 8 MiB and is refused at the default`() {
        val push = stepOf("x".repeat(5 * MIB))

        raised.payloadSha256OrMalformed(push) shouldBe
            co.datapipelines.application.promotion.PromotionCanonicalJson.payloadSha256(
                PromotionWireParser.EXACT_STRICT_MAPPER.valueToTree(push),
                co.datapipelines.application.promotion.PromotionCanonicalJson
                    .Limits(maxBytes = 64 * MIB),
            )
        (serialize(raised, listOf("x".repeat(5 * MIB))) as PromotionSendExecutor.BuiltSteps.Ready).pushes shouldHaveSize 1

        val received = shouldThrow<ApiException> { PromotionWireLimits().payloadSha256OrMalformed(push) }
        received.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
        received.details shouldBe mapOf("reason" to "entry_invalid", "limit" to "max_request_bytes")
        val sent = shouldThrow<ApiException> { serialize(PromotionWireLimits(), listOf("x".repeat(5 * MIB))) }
        sent.details shouldBe mapOf("limit" to "max_request_bytes", "maximum" to 2 * MIB)
    }

    @Test
    fun `the codec bound covers the highest cap an operator may configure`() {
        PromotionWireLimits.CODEC.maxBytes.toLong() shouldBe RequestLimits.MAX_REQUEST_BYTES
        PromotionWireLimits(RequestLimits.MAX_REQUEST_BYTES).canonical.maxBytes shouldBe PromotionWireLimits.CODEC.maxBytes
    }

    private fun serialize(
        limits: PromotionWireLimits,
        bodies: List<String>,
    ) = serializePayloads(limits, bodies.map { payload("{}").put("body", it) })

    private fun serializePayloads(
        limits: PromotionWireLimits,
        bodies: List<ObjectNode>,
    ): PromotionSendExecutor.BuiltSteps {
        val steps =
            bodies.mapIndexed { i, payload ->
                val release = PlannedRelease(id = "t$i", version = 1, bodyHash = HASH, name = "t$i", pins = emptyList())
                every { payloads.stepEntryOf(any(), FamilyKey.TEMPLATE, release, 1) } returns entry("t$i", payload)
                PlannedStep(FamilyKey.TEMPLATE, listOf(PlannedObject("t$i", "t$i")), listOf(release))
            }
        return PromotionSendRechecks("dev", payloads, null, null, null, limits).serializePlanSteps(
            workspaceId = UUID.randomUUID(),
            workspaceName = "default",
            operationId = UUID.randomUUID().toString(),
            plan = PromotionPlan(steps),
            formats = mapOf(FamilyKey.TEMPLATE to 1),
            stageFlags = steps.map { false },
        )
    }

    private fun stepOf(body: String): PromotionWire.PushStep =
        PromotionWire.PushStep(
            envelopeVersion = 1,
            workspace = "default",
            sourceEnv = "dev",
            operationId = UUID.randomUUID().toString(),
            stepId = 1,
            planSha256 = HASH,
            family = "template",
            formatVersion = 1,
            entries = listOf(entry("t", payload("{}").put("body", body))),
            lakeReferences = emptyList(),
            stageRequired = false,
            payloadSha256 = HASH,
        )

    private fun entry(
        id: String,
        payload: ObjectNode,
    ) = PromotionWire.StepEntry(identity = listOf(id), version = 1, bodyHash = HASH, payload = payload, pins = emptyList())

    private fun payload(json: String): ObjectNode = PromotionWireParser.EXACT_STRICT_MAPPER.readTree(json) as ObjectNode

    private fun nested(depth: Int): String = """{"a":""".repeat(depth) + "1" + "}".repeat(depth)

    private companion object {
        const val MIB = 1024 * 1024
        const val STEPS = 3
        const val LARGE_BODY = 1_900_000
        const val ZEROS = 10_000
        const val DEPTH_PAST = 70
        val HASH = "0".repeat(64)
    }
}
