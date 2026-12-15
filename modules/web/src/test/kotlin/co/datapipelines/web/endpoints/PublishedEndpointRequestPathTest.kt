package co.datapipelines.web.endpoints

import co.datapipelines.application.endpoints.EndpointAuthorizer
import co.datapipelines.application.endpoints.EndpointKeyBindingRepository
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.application.endpoints.EndpointRequestValidator
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceLiveness
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.executor.ResultConfig
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiErrorResponse
import co.datapipelines.web.config.EndpointsProperties
import co.datapipelines.web.ownedResults
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

/**
 * The published subtree reads ONE path text per request: the controller decodes the servlet's request URI once
 * (`decodedAppPath()`) and hands that text to the paging split and to the serve service, which decode nothing again.
 *
 * Layer W, built as `PublishedEndpointSessionRefusalTest` builds the service: the controller with a recording
 * service shows WHAT text travels; the controller with the real service shows how a path that cannot be read as one
 * path is answered — exactly as an unmatched path, after the session refusal, with the registry never consulted.
 */
class PublishedEndpointRequestPathTest {
    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun `the controller hands the service the decoded path of a percent-encoded request`() {
        val serve = mockk<PublishedEndpointServeService>()
        val handed = slot<String>()
        every { serve.serve(capture(handed), any(), any(), any(), any()) } returns REFUSED
        signIn(KEY)

        PublishedEndpointController(serve, mockk()).serve(request("GET", "/api/rp/%761/pl%61in"))

        handed.captured shouldBe "/rp/v1/plain"
    }

    @Test
    fun `a mutation request hands the same decoded path`() {
        val serve = mockk<PublishedEndpointServeService>()
        val handed = slot<String>()
        every { serve.serve(capture(handed), any(), any(), any(), any()) } returns REFUSED
        signIn(KEY)

        PublishedEndpointController(serve, mockk()).serve(request("POST", "/api/rm/v1/th%69ng"))

        handed.captured shouldBe "/rm/v1/thing"
    }

    @Test
    fun `the paging split sees the decoded business path`() {
        val paging = mockk<PublishedExecutionPagingService>()
        val business = slot<String>()
        val metadata = slot<String>()
        every { paging.executionResult(capture(business), RUN, any(), any(), any(), any()) } returns ResponseEntity.ok().build()
        every { paging.executionMetadata(capture(metadata), RUN, any()) } returns ResponseEntity.ok().build()
        signIn(KEY)
        val controller = PublishedEndpointController(mockk(), paging)

        controller.serve(request("GET", "/api/rp/v1/pl%61in/executions/$RUN/result"))
        controller.serve(request("GET", "/api/r%70/v1/plain/executions/$RUN"))

        assertAll(
            { business.captured shouldBe "/rp/v1/plain" },
            { metadata.captured shouldBe "/rp/v1/plain" },
        )
    }

    @Test
    fun `a session on a path that cannot be read as one path is refused 401 first`() {
        signIn(SESSION)

        val answer = PublishedEndpointController(realService(), mockk()).serve(request("GET", "/api/rp/v1/pl%2Fain"))

        assertAll(
            { answer.statusCode.value() shouldBe 401 },
            { (answer.body as ApiErrorResponse).error.code shouldBe PipelineErrorCodes.Auth.SESSION_REQUIRED },
            { verify(exactly = 0) { registry.matcher() } },
        )
    }

    @Test
    fun `a key on a path that cannot be read as one path is the unmatched path's opaque 404`() {
        signIn(KEY)
        val controller = PublishedEndpointController(realService(), mockk())

        val slash = controller.serve(request("GET", "/api/rp/v1/pl%2Fain"))
        val malformed = controller.serve(request("GET", "/api/rp/v1/pl%zzin"))
        val mutation = controller.serve(request("POST", "/api/rm/v1/th%2Fing"))

        assertAll(
            { slash.statusCode.value() shouldBe 404 },
            { (slash.body as ApiErrorResponse).error.code shouldBe PipelineErrorCodes.Endpoint.NOT_FOUND },
            { malformed.statusCode.value() shouldBe 404 },
            { (malformed.body as ApiErrorResponse).error.code shouldBe PipelineErrorCodes.Endpoint.NOT_FOUND },
            { mutation.statusCode.value() shouldBe 404 },
            { (mutation.body as ApiErrorResponse).error.code shouldBe PipelineErrorCodes.Endpoint.NOT_FOUND },
            { verify(exactly = 0) { registry.matcher() } },
        )
    }

    @Test
    fun `the service answers a path that cannot be read exactly as the session refusal and the unmatched path`() {
        val service = realService()

        val session = service.serve(null, EndpointMethod.GET, SESSION, EMPTY)
        val key = service.serve(null, EndpointMethod.GET, KEY, EMPTY)

        assertAll(
            { session.shouldBeInstanceOf<PublishedEndpointServeService.Outcome.Refused>().status shouldBe 401 },
            { key.shouldBeInstanceOf<PublishedEndpointServeService.Outcome.Refused>().code shouldBe PipelineErrorCodes.Endpoint.NOT_FOUND },
        )
    }

    private val registry = mockk<EndpointRegistry>()

    private fun realService() =
        PublishedEndpointServeService(
            registry = registry,
            versions = mockk(),
            pipelineRepository = mockk(),
            bindings = mockk<EndpointKeyBindingRepository>(),
            authorizer = EndpointAuthorizer(),
            readOnlyRule = mockk<ReadOnlyPipelineRule>(),
            pipelines = mockk(),
            runner = mockk(),
            results = ownedResults(mockk()),
            resultUrls = { "https://dp.test/api/v1/executions/$it/result" },
            resultConfig = ResultConfig(),
            endpointsProperties = EndpointsProperties(),
            audit = mockk(relaxed = true),
            authoring = AuthoringGuard(enabled = true),
            scope = CoroutineScope(Dispatchers.Default),
            workspaceLiveness = WorkspaceLiveness { true },
        )

    private fun signIn(principal: AuthenticatedPrincipal) {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private fun request(
        method: String,
        uri: String,
    ) = MockHttpServletRequest(method, uri).apply { requestURI = uri }

    private companion object {
        val RUN: UUID = UUID.fromString("7f7675bc-5bfa-4397-9a49-42e0bd0e4cfe")
        val WORKSPACE = WorkspaceContext(UUID.fromString("defa0000-0000-0000-0000-000000000001"), "default", WorkspaceRole.AUTHOR)
        val EMPTY =
            EndpointRequestValidator.Request(
                pathVariables = emptyMap(),
                queryParameters = emptyMap(),
                accept = null,
                resultTtlSecondsHeader = null,
                resultPageRowsHeader = null,
            )
        val REFUSED = PublishedEndpointServeService.Outcome.Refused(404, PipelineErrorCodes.Endpoint.NOT_FOUND, "recorded")
        val KEY =
            AuthenticatedPrincipal(
                userId = UUID.randomUUID(),
                email = "agent@example.com",
                displayName = "Agent",
                authMethod = AuthMethod.API_KEY,
                keyId = "dpk_REQUESTPATH01",
                workspaceName = "default",
                workspace = WORKSPACE,
            )
        val SESSION =
            AuthenticatedPrincipal(
                userId = UUID.randomUUID(),
                email = "a@b.c",
                displayName = "A",
                authMethod = AuthMethod.OIDC,
                workspaceName = "default",
                workspace = WORKSPACE,
            )
    }
}
