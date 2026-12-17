package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #523 §A / #1291 A1 — Receiver envelope v1 admission and step-shape checks through
 * [PromotionWireParser.parsePushBody], [PromotionStepShape.check], and [PromotionReceiveService.applyPush].
 */
class PromotionReceiveStepShapeTest {
    private val mapper = PipelineJson.objectMapper()
    private val inventory = mockk<PromotionInventoryService>()
    private val registry: PromotableFamilyRegistry =
        BuiltInPromotableFamilies.readOnlyRegistry(mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    private val families =
        PromotionStepFamilies(
            registry.portableKeys.map { key -> mockk<PromotionStepPort> { every { family } returns key } },
            registry.portableKeys.toSet(),
            registry,
        )

    private fun service(authoring: Boolean = false) =
        PromotionReceiveService(
            inventory,
            families,
            mockk(relaxed = true),
            TransactionTemplate(mockk(relaxed = true)),
            authoring,
        )

    private val peer =
        AuthenticatedPrincipal(
            userId = UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    init {
        every { inventory.contextFor("acme") } returns WorkspaceContext(WORKSPACE_ID, "acme")
        every { inventory.contextFor("nowhere") } throws WorkspaceNotFoundException("nowhere")
    }

    private fun pin(
        id: String,
        version: Int,
        family: String = "pipeline",
    ) = PromotionWire.StepPin(family = family, identity = listOf(id), version = version, bodyHash = HASH)

    private fun entry(
        identity: List<String> = listOf(A),
        version: Int = 1,
        bodyHash: String = HASH,
        pins: List<PromotionWire.StepPin> = emptyList(),
    ): PromotionWire.StepEntry {
        val payload: ObjectNode =
            mapper.createObjectNode().apply {
                put("id", identity.firstOrNull().orEmpty())
                put("name", "acme/${identity.firstOrNull().orEmpty()}")
                put("version", version)
                put("body_hash", bodyHash)
            }
        return PromotionWire.StepEntry(identity = identity, version = version, bodyHash = bodyHash, payload = payload, pins = pins)
    }

    private fun push(
        workspace: String = "acme",
        operationId: String = OP_ID,
        stepId: Int = 1,
        family: String = "pipeline",
        formatVersion: Int = 1,
        entries: List<PromotionWire.StepEntry> = listOf(entry()),
        recomputeHashes: Boolean = true,
    ): PromotionWire.PushStep {
        val draft =
            PromotionWire.PushStep(
                envelopeVersion = PromotionWire.ENVELOPE_VERSION,
                workspace = workspace,
                sourceEnv = "dev",
                operationId = operationId,
                stepId = stepId,
                planSha256 = HASH,
                family = family,
                formatVersion = formatVersion,
                entries = entries,
                lakeReferences = emptyList(),
                stageRequired = false,
                payloadSha256 = HASH,
            )
        if (!recomputeHashes) return draft
        val withPlan = draft.copy(planSha256 = PromotionWireParser.planSha256(listOf(draft)))
        return withPlan.copy(payloadSha256 = PromotionWireParser.payloadSha256(withPlan))
    }

    private fun ApiException.shouldAnswer(
        code: String,
        status: Int,
        reason: String? = null,
    ) = assertSoftly {
        withClue("code") { this.code shouldBe code }
        withClue("status") { ApiErrorCatalog.statusFor(code).value() shouldBe status }
        if (reason != null) withClue("reason") { this.details["reason"] shouldBe reason }
    }

    @Test
    fun `authoring on answers target_is_authoring before workspace lookup`() {
        val refused = shouldThrow<ApiException> { service(authoring = true).applyPush(push(), peer) }
        refused.shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING, 409)
        refused.details shouldBe mapOf("authoring_enabled" to true)
        verify(exactly = 0) { inventory.contextFor(any()) }
    }

    @Test
    fun `legacy push without envelope_version answers sender_outdated 409`() {
        val legacy = """{"source_env":"dev","key_fingerprint":"fp","workspace":"acme","run_id":"$OP_ID","pipelines":[]}"""
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(legacy.toByteArray()) }
            .shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED, 409)
    }

    @Test
    fun `invalid operation_id, step_id, or digest answers step_malformed 400`() {
        listOf("not-a-uuid", OP_ID.uppercase(), "").forEach { badOp ->
            val raw = String(PromotionWireParser.writePushBytes(push())).replace(OP_ID, badOp)
            shouldThrow<ApiException> { PromotionWireParser.parsePushBody(raw.toByteArray()) }
                .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_OPERATION_ID_INVALID)
        }
        val badStep = String(PromotionWireParser.writePushBytes(push())).replace(""""step_id":1""", """"step_id":0""")
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(badStep.toByteArray()) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_STEP_ID_INVALID)

        val badDigest = String(PromotionWireParser.writePushBytes(push())).replace(push().payloadSha256, "not-a-sha")
        shouldThrow<ApiException> { PromotionWireParser.parsePushBody(badDigest.toByteArray()) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_DIGEST_INVALID)
    }

    @Test
    fun `payload_sha256 mismatch refuses step_malformed 400 before reading entries`() {
        val bad = push(recomputeHashes = false).copy(payloadSha256 = "f".repeat(64))
        shouldThrow<ApiException> { service().applyPush(bad, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_PAYLOAD_SHA_MISMATCH)
    }

    @Test
    fun `empty entries answers no_entry 400`() {
        shouldThrow<ApiException> { service().applyPush(push(entries = emptyList()), peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_NO_ENTRY)
    }

    @Test
    fun `unknown family, local-only family, or unsupported format version answers steps_unsupported 409`() {
        shouldThrow<ApiException> { service().applyPush(push(family = "unknown_family"), peer) }
            .shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED, 409)
        shouldThrow<ApiException> { service().applyPush(push(family = "schedule"), peer) }
            .shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED, 409)
        shouldThrow<ApiException> { service().applyPush(push(formatVersion = 99), peer) }
            .shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED, 409)
    }

    @Test
    fun `duplicate version, non-ascending versions, and untied objects answer step_malformed 400`() {
        val dup = push(entries = listOf(entry(listOf(A), 1), entry(listOf(A), 1)))
        shouldThrow<ApiException> { service().applyPush(dup, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_VERSIONS_NOT_ASCENDING)

        val descending = push(entries = listOf(entry(listOf(A), 2), entry(listOf(A), 1)))
        shouldThrow<ApiException> { service().applyPush(descending, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_VERSIONS_NOT_ASCENDING)

        val untied = push(entries = listOf(entry(listOf(A), 1), entry(listOf(B), 1)))
        shouldThrow<ApiException> { service().applyPush(untied, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_OBJECTS_NOT_TIED)
    }

    @Test
    fun `tied cross-version mutual references B1, A1, B2 pass step shape`() {
        val tied =
            push(
                entries =
                    listOf(
                        entry(listOf(B), 1),
                        entry(listOf(A), 1, pins = listOf(pin(B, 1))),
                        entry(listOf(B), 2, pins = listOf(pin(A, 1))),
                    ),
            )
        val checked = PromotionStepShape.check(tied, registry.requirePortable(FamilyKey.PIPELINE).descriptor)
        checked.entries.map { it.key.components.single() to it.version } shouldBe listOf(B to 1, A to 1, B to 2)
    }

    @Test
    fun `invalid identity or version or pin fields answer step_malformed 400`() {
        val blankIdentity = push(entries = listOf(entry(identity = listOf(""))))
        shouldThrow<ApiException> { service().applyPush(blankIdentity, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_IDENTITY_MISSING)

        val badVersion = push(entries = listOf(entry(version = 0)))
        shouldThrow<ApiException> { service().applyPush(badVersion, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_VERSION_MISSING)

        val badPin = push(entries = listOf(entry(pins = listOf(pin(B, 0)))))
        shouldThrow<ApiException> { service().applyPush(badPin, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_PINS_INVALID)

        val badApiArity = push(family = "api_endpoint", entries = listOf(entry(identity = listOf("/only-one"))))
        shouldThrow<ApiException> { service().applyPush(badApiArity, peer) }
            .shouldAnswer(STEP_MALFORMED, 400, PromotionStepShape.REASON_IDENTITY_MISSING)
    }

    @Test
    fun `an entry without pins or with a null one is the strict binder's refusal, so no step reason names it`() {
        listOf<(ObjectNode) -> Unit>({ it.remove("pins") }, { it.putNull("pins") }).forEach { spoil ->
            val body = PromotionWireParser.EXACT_STRICT_MAPPER.readTree(PromotionWireParser.writePushBytes(push())) as ObjectNode
            spoil(body["entries"][0] as ObjectNode)

            val refusal = shouldThrow<ApiException> { PromotionWireParser.parsePushObject(body) }

            refusal.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
            refusal.details["path"] shouldBe "entries[0].pins"
        }
    }

    private companion object {
        val WORKSPACE_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000100")
        const val OP_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
        const val A = "11111111-1111-4111-8111-11111111111a"
        const val B = "22222222-2222-4222-8222-22222222222b"
        val HASH = "a".repeat(64)
        const val STEP_MALFORMED = PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
    }
}
