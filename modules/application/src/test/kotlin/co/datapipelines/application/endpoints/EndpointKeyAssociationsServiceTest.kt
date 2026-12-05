package co.datapipelines.application.endpoints

import co.datapipelines.application.endpoints.EndpointKeyService.AssociationChanges
import co.datapipelines.application.endpoints.EndpointKeyService.NamespaceWritesBlock
import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1137 — the two [EndpointKeyService] members the Keys page's association editor stands on:
 * [EndpointKeyService.namespaceWritesBlocks] (why a box may not be ticked, read without writing) and
 * [EndpointKeyService.applyAssociations] (one save, validated whole before its first write). The audit sink is a
 * RECORDING fake, so a missing or extra event is observable (rules/14).
 */
class EndpointKeyAssociationsServiceTest {
    private val bindings = mockk<EndpointKeyBindingRepository>()
    private val published = mockk<PublishedEndpointRepository>()
    private val audit = RecordingAudit()

    private fun service(
        authoring: Boolean = true,
        managed: ManagedEndpointKeys = ManagedEndpointKeys.NONE,
    ) = EndpointKeyService(mockk<ApiKeyService>(), bindings, audit, published, AuthoringGuard(authoring), managed)

    init {
        every { published.findByWorkspace(WORKSPACE) } returns listOf(route("/school/v1/seed"), route("/school/v1/seed", PUT))
        every { published.findByPath("/school/v1/seed", PUT) } returns route("/school/v1/seed", PUT)
        every { published.findByPath("/school/v1/other", PUT) } returns null
        every { bindings.insert(any()) } returns true
        every { bindings.delete(any(), any(), any(), any()) } returns true
        every { bindings.setNamespaceWrites(any(), any(), any(), any(), any()) } answers {
            EndpointKeyBindingRepository.NamespaceWritesState(allow = arg(4), bound = true, created = false)
        }
    }

    @Test
    fun `blocks - the root and every node above a published route may be enabled, any other node says why not`() {
        val blocks = service().namespaceWritesBlocks(principal(), KEY, listOf("/", "/school", "/school/v1", "/old", "/school/v2"))

        blocks shouldBe mapOf("/old" to NamespaceWritesBlock.NO_PUBLISHED_ROUTE, "/school/v2" to NamespaceWritesBlock.NO_PUBLISHED_ROUTE)
    }

    @Test
    fun `blocks - authoring off, then a managed key, block every node of the key whatever the tree`() {
        val paths = listOf("/", "/school/v1", "/old")

        service(authoring = false, managed = { _, _ -> true }).namespaceWritesBlocks(principal(), KEY, paths) shouldBe
            paths.associateWith { NamespaceWritesBlock.AUTHORING_DISABLED }
        service(managed = { keyId, workspace -> keyId == KEY && workspace == WORKSPACE })
            .namespaceWritesBlocks(principal(), KEY, paths) shouldBe paths.associateWith { NamespaceWritesBlock.MANAGED_KEY }
        verify(exactly = 0) { bindings.setNamespaceWrites(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `apply - every kind of change is written once, binds and markers before removals, each with its audit event`() {
        val changes =
            AssociationChanges(
                bindGet = setOf("/school"),
                markOn = setOf("/school"),
                markOff = setOf("/school/v1"),
                unbindGet = setOf("/old"),
                grantAdd = setOf(PUT to "/school/v1/seed"),
                grantRemove = setOf(PUT to "/school/v1/gone"),
            )

        service().applyAssociations(principal(), KEY, changes)

        verifyOrder {
            bindings.insert(match { it.pathPrefix == "/school" && it.method == EndpointMethod.GET })
            bindings.setNamespaceWrites("/school", KEY, WORKSPACE, ACTOR, true)
            bindings.setNamespaceWrites("/school/v1", KEY, WORKSPACE, ACTOR, false)
            bindings.delete("/old", KEY, WORKSPACE, EndpointMethod.GET)
            bindings.insert(match { it.pathPrefix == "/school/v1/seed" && it.method == PUT })
            bindings.delete("/school/v1/gone", KEY, WORKSPACE, PUT)
        }
        audit.events shouldBe listOf(BOUND, NAMESPACE, NAMESPACE, UNBOUND, BOUND, UNBOUND)
    }

    @Test
    fun `apply - an empty save writes nothing and audits nothing`() {
        service().applyAssociations(principal(), KEY, AssociationChanges())

        verify(exactly = 0) { bindings.insert(any()) }
        verify(exactly = 0) { bindings.delete(any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    @Test
    fun `apply - one refused change refuses the whole save before its first write, whichever kind it is`() {
        val valid = AssociationChanges(bindGet = setOf("/school"), unbindGet = setOf("/old"))
        val refusals =
            listOf(
                Triple(service(), valid.copy(bindGet = setOf("/school", "/elsewhere")), PipelineErrorCodes.Endpoint.PATH_INVALID),
                Triple(service(authoring = false), valid.copy(markOn = setOf("/school")), PipelineErrorCodes.Endpoint.AUTHORING_DISABLED),
                Triple(
                    service(managed = {
                        _,
                        _,
                        ->
                        true
                    }),
                    valid.copy(markOn = setOf("/school")),
                    PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED,
                ),
                Triple(service(), valid.copy(markOn = setOf("/old")), PipelineErrorCodes.Endpoint.PATH_INVALID),
                Triple(service(), valid.copy(grantAdd = setOf(PUT to "/school/v1/other")), PipelineErrorCodes.Endpoint.PATH_INVALID),
            )

        refusals.forEach { (service, changes, code) ->
            shouldThrow<DatapipelinesException> { service.applyAssociations(principal(), KEY, changes) }.code shouldBe code
        }
        verify(exactly = 0) { bindings.insert(any()) }
        verify(exactly = 0) { bindings.delete(any(), any(), any(), any()) }
        verify(exactly = 0) { bindings.setNamespaceWrites(any(), any(), any(), any(), any()) }
        audit.events shouldBe emptyList()
    }

    private fun route(
        pattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ) = PublishedEndpoint.of(
        id = UUID.nameUUIDFromBytes("$method $pattern".toByteArray()),
        workspaceId = WORKSPACE,
        pathPattern = pattern,
        isEnabled = true,
        createdBy = ACTOR,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        method = method,
    )

    private fun principal() =
        AuthenticatedPrincipal(
            userId = ACTOR,
            email = "a@b.c",
            displayName = "A",
            authMethod = AuthMethod.OIDC,
            workspaceName = "default",
            workspace = WorkspaceContext(WORKSPACE, "default"),
        )

    /** Records every audit event by name, in order. */
    private class RecordingAudit : AuditEventSink {
        val events = mutableListOf<String>()

        override fun log(
            event: String,
            userId: UUID?,
            keyId: String?,
            sourceIp: String?,
            userAgent: String?,
            details: Map<String, Any?>,
        ) {
            events += event
        }
    }

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val PUT = EndpointMethod.PUT
        const val KEY = "dpk_DEVKEYAAAAAA"
        const val BOUND = "endpoint.key_bound"
        const val UNBOUND = "endpoint.key_unbound"
        const val NAMESPACE = "endpoint.key_namespace_writes"
    }
}
