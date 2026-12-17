package co.datapipelines.application.promotion

import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets

/**
 * Golden vector and boundary tests for [PromotionCanonicalJson] (#1291 A1):
 * - Unsigned UTF-8 key ordering and minimal Unicode escaping
 * - Exact plain base-ten decimal normalization (`3.10` -> `3.1`, `-0.0` -> `0`, `1e3` -> `1000`)
 * - Composite keys (`["a/b","c"]` vs `["a","b/c"]`)
 * - Bounded depth, numeric expansion, total bytes, and lone surrogate rejection
 * - Deterministic `plan_sha256` and `payload_sha256`.
 */
class PromotionCanonicalJsonTest {
    @Test
    fun `a control character is written by its short escape where JSON has one, else by its number, whatever the sender wrote`() {
        val escapes = """{"v":"\b\t\n\f\r\u0000\u001f\"\\"}"""
        val numbers = """{"v":"\u0008\u0009\u000A\u000c\u000d\u0000\u001F\u0022\u005c"}"""

        listOf(escapes, numbers).forEach { sent ->
            PromotionCanonicalJson.encode(PromotionPayloadJson.read(sent.toByteArray())).decodeToString() shouldBe escapes
        }
    }

    @Test
    fun `canonical encoding matches golden vectors for Unicode, decimals and composite keys`() {
        val unicodeNode =
            PromotionPayloadJson.read(
                """{"z":"line1\nline2\t\"quoted\"\\end\u0001","é":"café","日本語":"値","a":"😀","Z":"upper"}""".toByteArray(
                    StandardCharsets.UTF_8,
                ),
            )
        val unicodeCanonical = PromotionCanonicalJson.encode(unicodeNode).decodeToString()
        // Unsigned UTF-8 order: "Z" (0x5A) < "a" (0x61) < "z" (0x7A) < "é" (0xC3 0xA9) < "日本語" (0xE6 ...)
        unicodeCanonical shouldBe
            """{"Z":"upper","a":"😀","z":"line1\nline2\t\"quoted\"\\end\u0001","é":"café","日本語":"値"}"""

        val decimalNode =
            PromotionPayloadJson.read(
                """{"trailing":3.10,"neg_zero":-0.0,"zero_frac":0.000,"sci_pos":1e3,"sci_neg":5.00e-4,"int":42}""".toByteArray(
                    StandardCharsets.UTF_8,
                ),
            )
        PromotionCanonicalJson.encode(decimalNode).decodeToString() shouldBe
            """{"int":42,"neg_zero":0,"sci_neg":0.0005,"sci_pos":1000,"trailing":3.1,"zero_frac":0}"""

        val compA = PromotionPayloadJson.read("""{"identity":["a/b","c"],"version":1}""".toByteArray())
        val compB = PromotionPayloadJson.read("""{"identity":["a","b/c"],"version":1}""".toByteArray())
        val hashA = PromotionCanonicalJson.sha256Hex(compA)
        val hashB = PromotionCanonicalJson.sha256Hex(compB)
        (hashA == hashB) shouldBe false
        hashA.length shouldBe 64
        hashB.length shouldBe 64
    }

    @Test
    fun `plan_sha256 excludes plan_sha256 and payload_sha256 while payload_sha256 binds plan_sha256`() {
        val step1 =
            PromotionPayloadJson.read(
                (
                    """{"envelope_version":1,"workspace":"default","source_env":"dev",""" +
                        """"operation_id":"00000000-0000-0000-0000-000000000001","step_id":1,""" +
                        """"family":"template","format_version":1,"stage_required":false,"entries":[],"lake_references":[]}"""
                ).toByteArray(),
            )
        val planHash = PromotionCanonicalJson.planSha256(listOf(step1))
        step1.put("plan_sha256", planHash)
        val payloadHash = PromotionCanonicalJson.payloadSha256(step1)
        step1.put("payload_sha256", payloadHash)

        // Recomputing plan_sha256 after adding plan_sha256 and payload_sha256 produces the exact same digest
        PromotionCanonicalJson.planSha256(listOf(step1)) shouldBe planHash
        // Recomputing payload_sha256 after adding payload_sha256 produces the exact same digest
        PromotionCanonicalJson.payloadSha256(step1) shouldBe payloadHash

        // Changing stage_required changes both payload_sha256 and plan_sha256
        val mutated = step1.deepCopy().apply { put("stage_required", true) }
        (PromotionCanonicalJson.payloadSha256(mutated) == payloadHash) shouldBe false
        (PromotionCanonicalJson.planSha256(listOf(mutated)) == planHash) shouldBe false
    }

    @Test
    fun `canonicalization enforces depth, total bytes, numeric expansion, finite numbers and valid UTF-16 surrogates`() {
        val deep = PromotionPayloadJson.read("""{"a":{"b":{"c":{"d":1}}}}""".toByteArray())
        shouldThrow<IllegalArgumentException> {
            PromotionCanonicalJson.encode(deep, PromotionCanonicalJson.Limits(maxDepth = 3))
        }.message shouldContain "depth"

        val big = PromotionPayloadJson.read("""{"text":"0123456789abcdef"}""".toByteArray())
        shouldThrow<IllegalArgumentException> {
            PromotionCanonicalJson.encode(big, PromotionCanonicalJson.Limits(maxBytes = 10))
        }.message shouldContain "byte limit"

        val hugeExp = PromotionPayloadJson.read("""{"n":1e100000}""".toByteArray())
        shouldThrow<IllegalArgumentException> {
            PromotionCanonicalJson.encode(hugeExp, PromotionCanonicalJson.Limits(maxNumericDigits = 128))
        }.message shouldContain "numeric expansion"

        shouldThrow<IllegalArgumentException> {
            PromotionCanonicalJson.encode(DoubleNode.valueOf(Double.NaN))
        }.message shouldContain "non-finite"

        val badSurrogate = PromotionCodecSupport.MAPPER.createObjectNode().put("s", "\uD800")
        shouldThrow<IllegalArgumentException> {
            PromotionCanonicalJson.encode(badSurrogate)
        }.message shouldContain "surrogate"
    }

    /** One step whose canonical form is written out here, so its digests can be computed by any SHA-256 tool. */
    private fun goldenStep(stepId: Int) =
        PromotionPayloadJson.read(
            (
                """{"entries":[],"envelope_version":1,"family":"template","format_version":1,"lake_references":[],""" +
                    """"operation_id":"00000000-0000-0000-0000-000000000001","source_env":"dev","stage_required":false,""" +
                    """"step_id":$stepId,"workspace":"default"}"""
            ).toByteArray(),
        )

    @Test
    fun `plan_sha256 is the digest of the canonical array, computed without one`() {
        // Both values: `sha256sum` over `[step1]` and `[step1,step2]`, outside this code base.
        PromotionCanonicalJson.planSha256(listOf(goldenStep(1))) shouldBe
            "a0bfc7d6666deb4f40906e2888a1e685295cc61a95600b519cb96ac2a4522961"
        PromotionCanonicalJson.planSha256(listOf(goldenStep(1), goldenStep(2))) shouldBe
            "fe95b0c8c4f205a31eb768864b8e6aa6c7b0cdc4dd86b1a820b7e60df1731259"
        val array =
            PromotionCodecSupport.MAPPER
                .createArrayNode()
                .add(goldenStep(1))
                .add(goldenStep(2))
        PromotionCanonicalJson.sha256Hex(array) shouldBe PromotionCanonicalJson.planSha256(listOf(goldenStep(1), goldenStep(2)))
    }

    @Test
    fun `a plan is bounded per step - its total has no limit, and one step past the limit is refused`() {
        val stepBytes = PromotionCanonicalJson.encode(goldenStep(1)).size
        val perStep = PromotionCanonicalJson.Limits(maxBytes = stepBytes)
        PromotionCanonicalJson.planSha256(listOf(goldenStep(1), goldenStep(2)), perStep) shouldBe
            "fe95b0c8c4f205a31eb768864b8e6aa6c7b0cdc4dd86b1a820b7e60df1731259"
        shouldThrow<CanonicalLimitException> {
            PromotionCanonicalJson.planSha256(listOf(goldenStep(1), goldenStep(10)), perStep)
        }.let { it.bound to it.maximum } shouldBe (CanonicalLimitException.Bound.BYTES to stepBytes)
    }

    @Test
    fun `every bound is refused by its own name`() {
        fun boundOf(
            limits: PromotionCanonicalJson.Limits,
            node: com.fasterxml.jackson.databind.JsonNode,
        ) = shouldThrow<CanonicalLimitException> { PromotionCanonicalJson.encode(node, limits) }.let { it.bound.wire to it.maximum }

        val objects = PromotionCodecSupport.MAPPER
        val default = PromotionCanonicalJson.Limits.DEFAULT
        boundOf(PromotionCanonicalJson.Limits(maxBytes = 3), objects.readTree("""{"a":1}""")) shouldBe ("max_request_bytes" to 3)
        boundOf(PromotionCanonicalJson.Limits(maxDepth = 1), objects.readTree("""{"a":[]}""")) shouldBe ("max_depth" to 1)
        boundOf(default, PromotionPayloadJson.read("""{"a":1e2000}""".toByteArray())) shouldBe ("max_numeric_digits" to 1024)
        boundOf(default, objects.createObjectNode().put("a", "x\uD800")) shouldBe ("unpaired_surrogate" to null)
        boundOf(default, objects.createObjectNode().put("a", "\uDC00x")) shouldBe ("unpaired_surrogate" to null)
        boundOf(default, objects.createObjectNode().put("\uD800", 1)) shouldBe ("unpaired_surrogate" to null)
        boundOf(default, objects.createObjectNode().put("a", byteArrayOf(1))) shouldBe ("unsupported_node" to null)
        boundOf(default, DoubleNode.valueOf(Double.POSITIVE_INFINITY)) shouldBe ("unsupported_node" to null)
    }
}
