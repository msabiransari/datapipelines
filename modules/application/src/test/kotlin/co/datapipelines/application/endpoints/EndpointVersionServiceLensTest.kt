package co.datapipelines.application.endpoints

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * A lensed reader's versions (promotion-tree-walk R2a at level 2, §E): of an API the lens's API arm admits, the list and
 * the single-version read answer the RELEASED versions and no other — whatever they pin; a draft never travels and a
 * discarded number never travels. An API the arm does not admit is the absent answer for the list and every number.
 */
class EndpointVersionServiceLensTest {
    private val endpoints = mockk<PublishedEndpointRepository>()
    private val versions = mockk<PublishedEndpointVersionRepository>()
    private val api =
        PublishedEndpoint.of(
            id = UUID.randomUUID(),
            workspaceId = WORKSPACE,
            pathPattern = "/acme/v1/orders",
            isEnabled = true,
            createdBy = ACTOR,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
            current = CurrentVersion(1, PipelineVersionStatus.RELEASED, EndpointVersionBody(HIDDEN_PIPELINE, 1, 30, "")),
        )

    init {
        every { endpoints.findById(WORKSPACE, api.id) } returns api
        every { versions.list(api.id) } returns
            listOf(
                version(3, PipelineVersionStatus.DRAFT),
                version(2, PipelineVersionStatus.DISCARDED),
                version(1, PipelineVersionStatus.RELEASED),
            )
    }

    @Test
    fun `an admitted API - released 1 pinning a pipeline the pipeline arm hides, discarded 2, draft 3 - answers exactly 1`() {
        val service = service(LensedView(ReadLens.NOTHING, ReadLens.NOTHING, endpoints = ReadLens.Only(setOf("/acme/v1/orders"))))

        service.versions(principal(), api.id)?.map { it.version.version } shouldBe listOf(1)
        service.version(principal(), api.id, 1)?.version?.version shouldBe 1
        service.version(principal(), api.id, 3).shouldBeNull()
        service.version(principal(), api.id, 2).shouldBeNull()
    }

    @Test
    fun `an API the arm does not admit is the absent answer for the list and for every number`() {
        val service = service(LensedView(ReadLens.Everything, ReadLens.NOTHING, endpoints = ReadLens.Only(setOf("POST /acme/v1/orders"))))

        service.versions(principal(), api.id).shouldBeNull()
        listOf(1, 2, 3).forEach { service.version(principal(), api.id, it).shouldBeNull() }
    }

    @Test
    fun `a reader who is not lensed reads every version, newest first`() {
        service(LensedView.EVERYTHING).versions(principal(), api.id)?.map { it.version.version } shouldBe listOf(3, 2, 1)
        service(null).versions(principal(), api.id)?.map { it.version.version } shouldBe listOf(3, 2, 1)
    }

    private fun service(view: LensedView?): EndpointVersionService {
        val authoring = AuthoringGuard(false)
        return EndpointVersionService(
            endpoints = endpoints,
            versions = versions,
            pins =
                EndpointPinValidator(
                    pipelineRepository = mockk<PipelineRepository>(),
                    pipelines = mockk<PipelineService>(),
                    readOnlyRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, MAX_DEPTH),
                    authoring = authoring,
                ),
            restorePins = mockk(),
            registry = mockk(relaxed = true),
            audit = mockk(relaxed = true),
            timeouts = EndpointPublishService.TimeoutBounds(defaultSeconds = 30, minSeconds = 1, maxSeconds = 300),
            authoring = authoring,
            lens = view?.let { PromoterLens { _ -> it } },
        )
    }

    private fun version(
        number: Int,
        status: PipelineVersionStatus,
    ) = PublishedEndpointVersion(
        endpointId = api.id,
        version = number,
        status = status,
        body = EndpointVersionBody(HIDDEN_PIPELINE, 1, 30, ""),
        bodyHash = "h$number",
        createdAt = Instant.EPOCH,
        createdBy = ACTOR,
        releasedAt = null,
        releasedBy = null,
    )

    private fun principal() =
        AuthenticatedPrincipal(
            userId = ACTOR,
            email = "p@e.test",
            displayName = "P",
            authMethod = AuthMethod.OIDC,
            workspace = WorkspaceContext(WORKSPACE, "acme"),
        )

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        const val HIDDEN_PIPELINE = "acme/hidden/p"
        const val MAX_DEPTH = 5
    }
}
