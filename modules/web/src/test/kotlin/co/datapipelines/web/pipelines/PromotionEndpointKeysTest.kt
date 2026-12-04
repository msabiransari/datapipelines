package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.CurrentVersion
import co.datapipelines.application.endpoints.EndpointBodyContract
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPromotionImport
import co.datapipelines.application.endpoints.EndpointPublishService
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * #1153 (promotion-tree-walk D5, R9) — nothing about API keys travels in a promotion batch.
 *
 * Sender: the endpoint entries of a promoted pipeline, written with the mapper the target client writes with, carry
 * the route (path, pipeline, and for a method route its method, exact pin and body mode) and no member that names a
 * key — neither `bindings` nor `grants`. The collaborator is constructed without any key or binding repository, so it
 * has nothing to read one from.
 *
 * Receiver: an entry is imported and nothing else; the method check still refuses a method entry that cannot travel
 * exactly, for the whole batch, before anything is imported. Who may call an imported API is the receiver's own
 * bindings (the two-server cases, Orders 75 to 85).
 */
class PromotionEndpointKeysTest {
    private val inventory = mockk<PromotionInventoryService>()
    private val auditLogger = mockk<AuditLogger>(relaxed = true)
    private val publishing = mockk<EndpointPublishService>(relaxed = true)

    /** #786 F.2 — the receiver-only import every promoted entry goes through (#879 owns promotion's richer shape). */
    private val importer = mockk<EndpointPromotionImport>(relaxed = true)
    private val endpoints = mockk<PublishedEndpointRepository>()
    private val pipelines = mockk<PipelineRepository>()

    // Strict: only the travelling POST route's pin is read.
    private val pins = mockk<co.datapipelines.application.endpoints.EndpointPinValidator>()

    private val promotion = EndpointPromotion(publishing, importer, endpoints, pipelines, pins)

    // #523 — the receiver saves one STEP of the five level-1 families; an endpoints arm answers before any family is
    // reached (§A rows 3 and 7), so the families are a STRICT double: touching one would throw.
    private val service =
        PromotionReceiveService(
            inventory,
            mockk<PromotionStepFamilies>(),
            auditLogger,
            TransactionTemplate(mockk(relaxed = true)),
            false,
        )

    @Test
    fun `the sender's entries for a GET API and a POST route carry the routes and no key member`() {
        val record = record("lending_home", UUID.randomUUID())
        every { pipelines.findByName(WORKSPACE_ID, "lending_home") } returns record
        every { pipelines.findVersionDetail(WORKSPACE_ID, record.id, 1) } returns
            PipelineVersionDetail(record.id, 1, PipelineVersionStatus.RELEASED, "hash-1", Instant.EPOCH, ACTOR)
        every { pins.bodyContract(WORKSPACE_ID, "lending_home", 1) } returns
            EndpointBodyContract(EndpointBodyContract.Mode.NONE, emptyList())
        every { endpoints.findLegacy(WORKSPACE_ID) } returns emptyList()
        every { endpoints.findByWorkspace(WORKSPACE_ID) } returns
            listOf(
                published("/lending/v1/home", "lending_home", EndpointMethod.GET),
                published("/lending/v1/applications", "lending_home", EndpointMethod.POST),
            )

        val entries = promotion.entriesFor(WORKSPACE_ID, listOf("lending_home"), EndpointPromotion.CAPABILITIES)
        val written = PipelineJson.objectMapper().readTree(PipelineJson.objectMapper().writeValueAsString(entries))
        // FIRST the floor: both routes travel, each with what identifies it on the wire.
        withClue("the entries as written: $written") { written.size() shouldBe 2 }
        val byPath = written.associateBy { it.path("path").asText() }
        val get = checkNotNull(byPath["/lending/v1/home"]) { "the GET entry is missing: $written" }
        val post = checkNotNull(byPath["/lending/v1/applications"]) { "the POST entry is missing: $written" }
        assertAll(
            { get.path("pipeline").asText() shouldBe "lending_home" },
            { get.has("method") shouldBe false },
            { post.path("method").asText() shouldBe "POST" },
            { post.path("pipeline_version").asInt() shouldBe 1 },
            { post.path("pipeline_body_hash").asText() shouldBe "hash-1" },
            { post.path("request_body").asText() shouldBe "none" },
        )
        // THEN the property: no entry carries a member that names a key.
        written.map { entry ->
            entry
                .fieldNames()
                .asSequence()
                .filter { it == "bindings" || it == "grants" }
                .toList()
        } shouldBe
            listOf(emptyList(), emptyList())
    }

    /**
     * #523 — through `apply` the body answers row 3 (no `run_id`) or row 7 (an endpoints step) and nothing is imported;
     * the whole-batch method refusal is kept on [EndpointPromotion.refuseIfMethodUnsupported], called directly.
     */
    @Test
    fun `a batch entry naming a non-GET method is refused whole, before anything is imported`() {
        // #1037, #1040: a POST entry without its exact pin (the shape a #1037-era entry would
        // have) cannot be imported exactly; importing it would reinterpret the route, so the
        // batch is refused instead.
        stubContext()
        every { publishing.get(any(), any()) } returns null
        val entries =
            listOf(
                PromotionWire.EndpointEntry(path = "/lending/home", pipeline = "lending_home", timeoutSeconds = 30),
                PromotionWire.EndpointEntry(
                    path = "/lending/applications",
                    pipeline = "lending_apply",
                    timeoutSeconds = 30,
                    method = "POST",
                ),
            )

        assertRefusedBeforeAnyFamily(batch(entries))
        val refused = shouldThrow<DatapipelinesException> { promotion.refuseIfMethodUnsupported(entries) }

        assertAll(
            { refused.code shouldBe PipelineErrorCodes.Endpoint.PROMOTION_METHOD_UNSUPPORTED },
            { refused.details["unsupported_routes"] shouldBe listOf(mapOf("path" to "/lending/applications")) },
        )
        verify(exactly = 0) { importer.importPromoted(any(), any(), any(), any(), any(), any()) }
    }

    /** #523 — as above: `apply` imports nothing; the legacy GET import is kept on [EndpointPromotion.apply], called directly. */
    @Test
    fun `an entry naming GET explicitly is the legacy GET entry`() {
        stubContext()
        every { publishing.get(any(), any()) } returns null
        val entry =
            PromotionWire.EndpointEntry(
                path = "/lending/home",
                pipeline = "lending_home",
                timeoutSeconds = 30,
                method = "GET",
            )

        assertRefusedBeforeAnyFamily(batch(listOf(entry)))
        verify(exactly = 0) { importer.importPromoted(any(), any(), any(), any(), any(), any()) }

        promotion.apply(entry, peer.copy(workspaceName = WORKSPACE_NAME, workspace = WorkspaceContext(WORKSPACE_ID, WORKSPACE_NAME)))

        verify(exactly = 1) { importer.importPromoted(WORKSPACE_ID, ACTOR, "/lending/home", "lending_home", 30, "") }
    }

    /** Without `run_id`: `sender_outdated`; with one: `steps_unsupported`; the workspace is never resolved. */
    private fun assertRefusedBeforeAnyFamily(batch: PromotionWire.Batch) {
        val outdated = shouldThrow<co.datapipelines.web.api.ApiException> { service.apply(batch, peer) }
        val unsupported = shouldThrow<co.datapipelines.web.api.ApiException> { service.apply(batch.copy(runId = RUN_ID), peer) }
        assertAll(
            { outdated.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED },
            { unsupported.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED },
        )
        verify(exactly = 0) { inventory.contextFor(any()) }
    }

    private fun stubContext() {
        every { inventory.contextFor(WORKSPACE_NAME) } returns WorkspaceContext(WORKSPACE_ID, WORKSPACE_NAME)
    }

    /**
     * The peer `PromotionServerKeyFilter` authenticated — the config-value credential, so the
     * System actor (#215 B6), with the receiver's key role. The batch is applied AS this principal.
     */
    private val peer =
        AuthenticatedPrincipal(
            userId = ACTOR,
            email = "system@datapipelines.test",
            displayName = "System",
            authMethod = AuthMethod.PROMOTION,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    private fun batch(entries: List<PromotionWire.EndpointEntry>) =
        PromotionWire.Batch(
            sourceEnv = "dev",
            keyFingerprint = "abcd1234",
            workspace = WORKSPACE_NAME,
            endpoints = entries,
        )

    private fun record(
        name: String,
        id: UUID,
    ) = PipelineRecord(
        id = id,
        name = name,
        displayName = name,
        description = "",
        ownerId = ACTOR,
        currentVersion = 1,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

    private fun published(
        pathPattern: String,
        pipelineName: String,
        method: EndpointMethod,
    ) = PublishedEndpoint.of(
        id = UUID.randomUUID(),
        workspaceId = WORKSPACE_ID,
        pathPattern = pathPattern,
        isEnabled = true,
        createdBy = ACTOR,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        current = CurrentVersion(1, PipelineVersionStatus.RELEASED, EndpointVersionBody(pipelineName, 1, 30, "")),
        method = method,
    )

    private companion object {
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
        const val WORKSPACE_NAME = "default"
        const val RUN_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
    }
}
