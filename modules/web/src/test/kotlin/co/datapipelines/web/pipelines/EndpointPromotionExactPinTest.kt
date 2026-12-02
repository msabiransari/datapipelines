package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.CurrentVersion
import co.datapipelines.application.endpoints.EndpointBodyContract
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPinValidator
import co.datapipelines.application.endpoints.EndpointPromotionImport
import co.datapipelines.application.endpoints.EndpointPublishService
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * #1040 (published-mutation-apis §7) — a POST, PUT or DELETE route travels EXACTLY pinned, to a receiver that advertises
 * it can import it so, or the whole transfer is refused before anything is sent or applied.
 *
 * Sender: a method entry carries its method, the exact pipeline version and that version's body hash and the pinned
 * version's body mode; a GET entry beside it is the legacy entry. Neither names a key (#1153). A receiver advertising
 * nothing (every build before #1040), or one missing the route's method or body mode, refuses the batch naming the
 * routes.
 *
 * Receiver: a method entry without its pin, hash or a known body mode refuses the batch before any import; a valid
 * one is imported on the sender's exact pin, and nothing is bound.
 */
class EndpointPromotionExactPinTest {
    private val publishing = mockk<EndpointPublishService>(relaxed = true)
    private val importer = mockk<EndpointPromotionImport>(relaxed = true)
    private val endpoints = mockk<PublishedEndpointRepository>()
    private val pipelines = mockk<PipelineRepository>()

    // STRICT: with no capabilities advertised the sender must refuse before reading any pin.
    private val pins = mockk<EndpointPinValidator>()
    private val inventory = mockk<PromotionInventoryService>()

    private val promotion = EndpointPromotion(publishing, importer, endpoints, pipelines, pins)

    // #523 — the receiver saves one STEP of the five level-1 families; an endpoints arm answers before any family is
    // reached (§A rows 3 and 7), so the families are a STRICT double: touching one would throw.
    private val service =
        PromotionReceiveService(
            inventory,
            mockk<PromotionStepFamilies>(),
            mockk(relaxed = true),
            TransactionTemplate(mockk(relaxed = true)),
            false,
        )

    // ---------------------------------------------------------------------------------------
    // Sender
    // ---------------------------------------------------------------------------------------

    @Test
    fun `a capable receiver gets the method entry with its exact pin, hash and body mode, beside the unchanged GET entry`() {
        val get = published("/lending/v1/applications", EndpointMethod.GET, version = 2)
        val post = published("/lending/v1/applications", EndpointMethod.POST, version = 3)
        stubSender(listOf(get, post))
        every { pins.bodyContract(WORKSPACE_ID, PIPELINE, 3) } returns EndpointBodyContract(EndpointBodyContract.Mode.REQUIRED, emptyList())

        val entries = promotion.entriesFor(WORKSPACE_ID, listOf(PIPELINE), EndpointPromotion.CAPABILITIES)

        val (getEntry, postEntry) = entries.partition { it.method == null }.let { it.first.single() to it.second.single() }
        assertSoftly {
            // The GET entry is the legacy entry: no method, no pin fields.
            getEntry shouldBe
                PromotionWire.EndpointEntry(
                    path = "/lending/v1/applications",
                    pipeline = PIPELINE,
                    timeoutSeconds = 30,
                    description = "",
                )
            postEntry.method shouldBe "POST"
            postEntry.pipelineVersion shouldBe 3
            postEntry.pipelineBodyHash shouldBe "hash-3"
            postEntry.requestBody shouldBe "required"
        }
    }

    @Test
    fun `a receiver that advertises nothing refuses a method route before any pin is read or anything is sent`() {
        stubSender(listOf(published("/lending/v1/applications", EndpointMethod.PUT, version = 3)))

        val refused = shouldThrow<DatapipelinesException> { promotion.entriesFor(WORKSPACE_ID, listOf(PIPELINE), null) }

        assertSoftly(refused) {
            code shouldBe PipelineErrorCodes.Endpoint.PROMOTION_METHOD_UNSUPPORTED
            message.orEmpty() shouldContain "PUT /lending/v1/applications"
            details["unsupported_routes"] shouldBe listOf(mapOf("method" to "PUT", "path" to "/lending/v1/applications"))
            details["target_advertises"] shouldBe false
        }
        verify(exactly = 0) { pins.bodyContract(any(), any(), any()) }
    }

    @Test
    fun `a receiver missing the route's method or its body mode refuses the batch, naming only the routes it cannot take`() {
        val delete = published("/lending/v1/applications/{id}", EndpointMethod.DELETE, version = 3)
        val post = published("/lending/v1/applications", EndpointMethod.POST, version = 3)
        stubSender(listOf(delete, post))
        every { pins.bodyContract(WORKSPACE_ID, PIPELINE, 3) } returns EndpointBodyContract(EndpointBodyContract.Mode.NONE, emptyList())
        val noDelete = EndpointPromotion.CAPABILITIES.copy(methods = listOf("POST", "PUT"))

        val refused = shouldThrow<DatapipelinesException> { promotion.entriesFor(WORKSPACE_ID, listOf(PIPELINE), noDelete) }

        refused.details["unsupported_routes"] shouldBe listOf(mapOf("method" to "DELETE", "path" to "/lending/v1/applications/{id}"))

        val noBodyless = EndpointPromotion.CAPABILITIES.copy(requestBodyModes = listOf("optional", "required"))
        val refusedMode = shouldThrow<DatapipelinesException> { promotion.entriesFor(WORKSPACE_ID, listOf(PIPELINE), noBodyless) }
        refusedMode.details["unsupported_routes"] shouldBe
            listOf(
                mapOf("method" to "POST", "path" to "/lending/v1/applications"),
                mapOf("method" to "DELETE", "path" to "/lending/v1/applications/{id}"),
            )
    }

    @Test
    fun `a receiver that does not take exact pins is incapable whatever methods it lists`() {
        val capabilities = EndpointPromotion.CAPABILITIES
        assertSoftly {
            capabilities.admits("POST", "required") shouldBe true
            capabilities.copy(exactPin = false).admits("POST", "required") shouldBe false
            capabilities.admits("PATCH", "required") shouldBe false
            capabilities.admits("POST", "streamed") shouldBe false
        }
    }

    // ---------------------------------------------------------------------------------------
    // Receiver
    // ---------------------------------------------------------------------------------------

    /**
     * #523 — `apply` no longer imports an endpoint (O10 removes the caller, not the code): the body without `run_id` is an
     * old sender's (row 3), with one it is a level-2 step (row 7); the endpoint importer is not reached either way. The
     * import assertion this case made is kept on the collaborator `apply` used to call, [EndpointPromotion.apply].
     */
    @Test
    fun `an exact method entry is imported on the sender's pin`() {
        stubReceiver()

        val outdated = shouldThrow<co.datapipelines.web.api.ApiException> { service.apply(batch(exactEntry()), peer) }
        val unsupported =
            shouldThrow<co.datapipelines.web.api.ApiException> { service.apply(batch(exactEntry()).copy(runId = RUN_ID), peer) }
        assertSoftly {
            outdated.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED
            unsupported.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
        }
        verify(exactly = 0) { importer.importExact(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { inventory.contextFor(any()) }

        promotion.apply(exactEntry(), promoter)

        verify(exactly = 1) {
            importer.importExact(
                WORKSPACE_ID,
                ACTOR,
                "/lending/v1/applications",
                EndpointMethod.POST,
                EndpointPromotionImport.ExactPin(PIPELINE, 3, "hash-3", 30, ""),
            )
        }
        // Never the legacy path: no current-pin import.
        verify(exactly = 0) { importer.importPromoted(any(), any(), any(), any(), any(), any()) }
    }

    /**
     * #523 — through `apply` each body answers row 3 or row 7 and nothing is imported; the refusal this case asserted is
     * kept on [EndpointPromotion.refuseIfMethodUnsupported], called directly with the same entries.
     */
    @Test
    fun `a method entry that cannot be imported exactly refuses the whole batch before anything is imported`() {
        stubReceiver()
        val broken =
            listOf(
                exactEntry().copy(pipelineVersion = null),
                exactEntry().copy(pipelineBodyHash = " "),
                exactEntry().copy(requestBody = "streamed"),
                exactEntry().copy(method = "PATCH"),
            )

        broken.forEach { entry ->
            val outdated = shouldThrow<co.datapipelines.web.api.ApiException> { service.apply(batch(validGetEntry(), entry), peer) }
            outdated.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED
            val unsupported =
                shouldThrow<co.datapipelines.web.api.ApiException> {
                    service.apply(batch(validGetEntry(), entry).copy(runId = RUN_ID), peer)
                }
            unsupported.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED

            val refused = shouldThrow<DatapipelinesException> { promotion.refuseIfMethodUnsupported(listOf(validGetEntry(), entry)) }
            refused.code shouldBe PipelineErrorCodes.Endpoint.PROMOTION_METHOD_UNSUPPORTED
            refused.details["unsupported_routes"] shouldBe listOf(mapOf("path" to "/lending/v1/applications"))
        }
        verify(exactly = 0) { importer.importExact(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { importer.importPromoted(any(), any(), any(), any(), any(), any()) }
    }

    // ---------------------------------------------------------------------------------------

    private fun stubSender(routes: List<PublishedEndpoint>) {
        val record = record()
        every { pipelines.findByName(WORKSPACE_ID, PIPELINE) } returns record
        every { pipelines.findVersionDetail(WORKSPACE_ID, record.id, any()) } answers {
            val version = thirdArg<Int>()
            PipelineVersionDetail(record.id, version, PipelineVersionStatus.RELEASED, "hash-$version", Instant.EPOCH, ACTOR)
        }
        every { endpoints.findLegacy(WORKSPACE_ID) } returns emptyList()
        every { endpoints.findByWorkspace(WORKSPACE_ID) } returns routes
    }

    private fun stubReceiver() {
        every { inventory.contextFor(WORKSPACE_NAME) } returns WorkspaceContext(WORKSPACE_ID, WORKSPACE_NAME)
        every { publishing.get(any(), any()) } returns null
    }

    private fun exactEntry() =
        PromotionWire.EndpointEntry(
            path = "/lending/v1/applications",
            pipeline = PIPELINE,
            timeoutSeconds = 30,
            method = "POST",
            pipelineVersion = 3,
            pipelineBodyHash = "hash-3",
            requestBody = "required",
        )

    private fun validGetEntry() = PromotionWire.EndpointEntry(path = "/lending/v1/home", pipeline = PIPELINE, timeoutSeconds = 30)

    private fun batch(vararg entries: PromotionWire.EndpointEntry) =
        PromotionWire.Batch(sourceEnv = "dev", keyFingerprint = "abcd1234", workspace = WORKSPACE_NAME, endpoints = entries.toList())

    private val peer =
        AuthenticatedPrincipal(
            userId = ACTOR,
            email = "system@datapipelines.test",
            displayName = "System",
            authMethod = AuthMethod.PROMOTION,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    /** The principal the receiver handed [EndpointPromotion.apply] before #523: the peer, stamped with the workspace. */
    private val promoter = peer.copy(workspaceName = WORKSPACE_NAME, workspace = WorkspaceContext(WORKSPACE_ID, WORKSPACE_NAME))

    private fun published(
        path: String,
        method: EndpointMethod,
        version: Int,
    ) = PublishedEndpoint.of(
        id = UUID.randomUUID(),
        workspaceId = WORKSPACE_ID,
        pathPattern = path,
        isEnabled = true,
        createdBy = ACTOR,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        current = CurrentVersion(1, PipelineVersionStatus.RELEASED, EndpointVersionBody(PIPELINE, version, 30, "")),
        method = method,
    )

    private fun record() =
        PipelineRecord(
            id = PIPELINE_ID,
            name = PIPELINE,
            displayName = PIPELINE,
            description = "",
            ownerId = ACTOR,
            currentVersion = 3,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )

    private companion object {
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val PIPELINE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-0000000000f1")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
        const val WORKSPACE_NAME = "default"
        const val PIPELINE = "lending/applications"
        const val RUN_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
    }
}
