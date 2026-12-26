package co.datapipelines.web.pipelines

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * #1291 A1 — Envelope v1 wire contract and cutover boundaries:
 * - Envelope v1 `Inventory`, `PushStep`, `StepReceipt`, `ReconcileRequest`, `ReconcileStopped` round-trip.
 * - Legacy push without `envelope_version` refuses with `pipeline.promotion.sender_outdated` (409).
 * - Future push with `envelope_version > 1` refuses with `pipeline.promotion.steps_unsupported` (409).
 * - Closed-field strictness rejects undeclared pointer/legacy fields, duplicate JSON keys, invalid UTF-8, and trailing tokens.
 * - Exact decimal text (`3.10`) survives `PromotionWireParser` round-trip verbatim.
 */
class PromotionWireVersionsTest {
    private val mapper = PipelineJson.objectMapper()

    @Test
    fun `envelope v1 inventory round-trips all registered families, visibility and capabilities`() {
        val inventory = sampleEnvelopeV1Inventory()
        val bytes = mapper.writeValueAsBytes(inventory)
        val decoded = mapper.readValue(bytes, PromotionWire.Inventory::class.java)

        decoded shouldBe inventory
        decoded.canAnswerLakeTableStates() shouldBe true
        decoded.families
            .getValue("api_endpoint")
            .storedReleases
            .single()
            .visibility shouldBe PromotionWire.VISIBILITY_STAGED
    }

    private fun sampleEnvelopeV1Inventory(): PromotionWire.Inventory =
        PromotionWire.Inventory(
            envelopeVersion = PromotionWire.ENVELOPE_VERSION,
            deployment = "uat",
            authoringEnabled = false,
            businessEnabled = false,
            workspace = "acme",
            datasources = listOf("warehouse"),
            lakeTableStates = true,
            families =
                linkedMapOf(
                    "pipeline" to
                        PromotionWire.FamilyInventory(
                            transferClassification = "portable",
                            formatVersions = listOf(1),
                            storedReleases =
                                listOf(
                                    PromotionWire.StoredRelease(
                                        identity = listOf("11111111-1111-4111-8111-111111111111"),
                                        name = "acme/orders",
                                        version = 3,
                                        bodyHash = HASH,
                                        formatVersion = 1,
                                        visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                                        currentVersion = 2,
                                        pointerState = PromotionWire.POINTER_RELEASED,
                                    ),
                                ),
                        ),
                    "api_endpoint" to
                        PromotionWire.FamilyInventory(
                            transferClassification = "portable",
                            formatVersions = listOf(1),
                            capabilities = mapOf("methods" to listOf("POST", "PUT", "DELETE"), "exact_pin" to true),
                            storedReleases =
                                listOf(
                                    PromotionWire.StoredRelease(
                                        identity = listOf("/acme/v1/orders", "GET"),
                                        name = "/acme/v1/orders",
                                        version = 1,
                                        bodyHash = HASH,
                                        formatVersion = 1,
                                        visibility = PromotionWire.VISIBILITY_STAGED,
                                        currentVersion = null,
                                        pointerState = PromotionWire.POINTER_NONE,
                                    ),
                                ),
                        ),
                ),
        )

    @Test
    fun `legacy inventory with promotion_steps is rejected by strict decode and scalar coercions fail`() {
        val legacyJson = """{"deployment":"uat","authoring_enabled":false,"workspace":"acme","promotion_steps":2}"""
        shouldThrow<com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException> {
            mapper.readValue(legacyJson, PromotionWire.Inventory::class.java)
        }

        val badBool =
            """{"envelope_version":1,"deployment":"uat","authoring_enabled":false,""" +
                """"workspace":"acme","lake_table_states":"true"}"""
        val badVer = """{"envelope_version":"1","deployment":"uat","authoring_enabled":false,"workspace":"acme"}"""
        listOf(badBool, badVer).forEach { doc ->
            shouldThrow<com.fasterxml.jackson.databind.exc.MismatchedInputException> {
                mapper.readValue(doc, PromotionWire.Inventory::class.java)
            }
        }
    }

    @Test
    fun `legacy push without envelope_version refuses sender_outdated and future envelope_version refuses steps_unsupported`() {
        val legacyPush = """{"source_env":"dev","key_fingerprint":"fp","workspace":"acme","run_id":"$OP_ID","pipelines":[]}"""
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(legacyPush.toByteArray()) }.code shouldBe
            PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED

        val futurePush = validPushJson().replace(""""envelope_version":1""", """"envelope_version":2""")
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(futurePush.toByteArray()) }.code shouldBe
            PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
    }

    @Test
    fun `closed-field envelope v1 parser rejects undeclared pointer fields, duplicate keys, invalid UTF-8 and trailing tokens`() {
        val withPointer = validPushJson().replace(""""stage_required":false""", """"stage_required":false,"current_version":1""")
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(withPointer.toByteArray()) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE

        val dupKey = """{"envelope_version":1,"envelope_version":1,"workspace":"acme"}"""
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(dupKey.toByteArray()) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE

        val invalidUtf8 = byteArrayOf('{'.code.toByte(), 0xFF.toByte(), '}'.code.toByte())
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(invalidUtf8) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE

        val trailing = validPushJson() + " {}"
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(trailing.toByteArray()) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
    }

    @Test
    fun `exact decimal 3_10 survives PromotionWireParser parse and serialization verbatim`() {
        val payload = PromotionWireParser.EXACT_STRICT_MAPPER.readTree("""{"precipitation_mm":3.10}""") as ObjectNode
        val entry = PromotionWire.StepEntry(listOf("t.jsonata"), 1, HASH, payload, emptyList())
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = 1,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = OP_ID,
                stepId = 1,
                planSha256 = HASH,
                family = "template",
                formatVersion = 1,
                entries = listOf(entry),
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = HASH,
            )
        val raw = PromotionWireParser.writePushBytes(draft)
        String(raw) shouldContain "3.10"

        val parsed = PromotionWireParser.parsePushBody(raw) as ParsedPushBody.DataStep
        val reparsedBytes = PromotionWireParser.writePushBytes(parsed.step)
        String(reparsedBytes) shouldContain "3.10"
    }

    @Test
    fun `reconcile_only request and ReconcileStopped and StepReceipt round-trip cleanly`() {
        val req =
            PromotionWire.ReconcileRequest(
                envelopeVersion = 1,
                reconcileOnly = true,
                workspace = "acme",
                sourceEnv = "dev",
                operationId = OP_ID,
                stepId = 2,
                planSha256 = HASH,
                payloadSha256 = HASH,
            )
        val parsed = PromotionWireParser.parsePushBody(PromotionWireParser.writeReconcileBytes(req)) as ParsedPushBody.Reconcile
        parsed.request shouldBe req

        val stopped = PromotionReceiveHelpers.buildReconcileStopped(req)
        mapper.readValue(mapper.writeValueAsBytes(stopped), PromotionWire.ReconcileStopped::class.java) shouldBe stopped

        val receipt =
            PromotionWire.StepReceipt(
                envelopeVersion = 1,
                operationId = OP_ID,
                stepId = 1,
                planSha256 = HASH,
                payloadSha256 = HASH,
                workspace = "acme",
                family = "api_endpoint",
                formatVersion = 1,
                objects =
                    listOf(
                        PromotionWire.ReceiptObject(
                            identity = listOf("/acme/v1/orders", "GET"),
                            objectCreated = true,
                            outcomes =
                                listOf(
                                    PromotionWire.ReceiptOutcome(1, HASH, PromotionWire.RESULT_ADDED, PromotionWire.VISIBILITY_STAGED),
                                ),
                        ),
                    ),
                counts = PromotionWire.ReceiptCounts(1, 1, 0, 1),
                lakeWarnings = PromotionWire.LakeWarnings(compared = true),
            )
        val canonical = PromotionWireParser.writeCanonicalReceiptBytes(receipt)
        mapper.readValue(canonical, PromotionWire.StepReceipt::class.java) shouldBe receipt
    }

    @Test
    fun `a negotiated exposure stamp binds both digests while legacy pushes retain their bytes`() {
        val codec = PromotionWireParser
        val original = (codec.parsePushBody(validPushJson().toByteArray()) as ParsedPushBody.DataStep).step
        codec.writePushBytes(original).decodeToString() shouldBe validPushJson()
        val bound = original.copy(exposureStamp = HASH)
        (codec.parsePushBody(codec.writePushBytes(bound)) as ParsedPushBody.DataStep).step shouldBe bound
        val changed = bound.copy(exposureStamp = "b".repeat(64))
        (codec.payloadSha256(bound) == codec.payloadSha256(changed)) shouldBe false
        (codec.planSha256(listOf(bound)) == codec.planSha256(listOf(changed))) shouldBe false
        val tree = codec.parseStrictObject(codec.writePushBytes(bound))
        for (invalid in listOf("null", "false", "1", "[]", "{}", "\"\"", "\"short\"")) {
            tree.set<com.fasterxml.jackson.databind.JsonNode>("exposure_stamp", mapper.readTree(invalid))
            shouldThrow<ApiException> { codec.parsePushObject(tree) }
        }
    }

    @Test
    fun `a malformed retained stamp never falls back to the legacy unstamped step`() {
        val field = "exposure_stamp"
        val expected = mapOf("reason" to "digest_invalid", "path" to field)
        val codec = PromotionWireParser
        val root = codec.parseStrictObject(validPushJson().toByteArray())
        for (bad in listOf(HASH.drop(1), "${HASH}0", HASH.uppercase(), "g".repeat(64), " $HASH", "$HASH ")) {
            root.put(field, bad)
            val failure = shouldThrow<ApiException> { codec.parsePushBody(mapper.writeValueAsBytes(root)) }
            failure.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
            failure.details shouldBe expected
        }
        root.put(field, HASH)
        val bytes = mapper.writeValueAsBytes(root)
        val accepted = codec.parsePushBody(bytes) as ParsedPushBody.DataStep
        accepted.step.exposureStamp shouldBe HASH
        val duplicate = bytes.decodeToString().dropLast(1) + ""","$field":"$HASH"}"""
        shouldThrow<ApiException> { codec.parsePushBody(duplicate.toByteArray()) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
    }

    private fun validPushJson(): String =
        """{"envelope_version":1,"workspace":"acme","source_env":"dev","operation_id":"$OP_ID","step_id":1,""" +
            """"plan_sha256":"$HASH","family":"pipeline","format_version":1,"entries":[],"lake_references":[],""" +
            """"stage_required":false,"payload_sha256":"$HASH"}"""

    private companion object {
        const val OP_ID = "3f2b0c1e-6a4d-4c7e-9b1a-2d5e8f0a1b2c"
        val HASH = "a".repeat(64)
    }
}
