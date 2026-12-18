package co.datapipelines.web.authapi

import co.datapipelines.application.registry.AuthRegistryFacade
import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.ServiceCreateCmd
import co.datapipelines.application.registry.ServiceProfileView
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.auth.business.BusinessServiceMappingRow
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import java.util.UUID

/**
 * A service key pin's body carries no `approved_origins` (#1293 round 5, K2; R5-D5): the origins DP fetches a key set
 * from are operator configuration, so a request naming them is a field the strict parser does not know and answers `400`
 * before the service is called.
 */
class ServiceKeyPinBodyWebTest {
    private val service = mockk<BusinessAuthRegistryService>()
    private val guard = SameOriginGuard(AuthProperties(baseUrl = "https://dp.example.com"), ClientAddressResolver(emptyList()))
    private val mapper = ObjectMapper()
    private val controller = object : AbstractBusinessAuthRegistryController(service, guard, mapper) {}
    private val caller =
        BusinessBrowserPrincipal(
            subjectPrincipalId = UUID.randomUUID(),
            clientId = UUID.randomUUID(),
            audience = "https://api.example/business",
            sessionId = UUID.randomUUID(),
            scopeKind = "business",
            tenantId = null,
            contextRevision = 1L,
            sessionRevision = 1L,
            pageContextDigestHex = "a".repeat(DIGEST_HEX),
            correlationId = UUID.randomUUID(),
            grantedPermissions = AuthRegistryFacade.ALL_ADMIN_PERMISSION_CODES,
        )
    private val request =
        MockHttpServletRequest("POST", "/api/business/v1/admin/auth/services").apply {
            scheme = "https"
            serverName = "dp.example.com"
            serverPort = HTTPS_PORT
            addHeader("Origin", "https://dp.example.com")
            setAttribute(BusinessRequestAuthorizer.BUSINESS_PRINCIPAL_ATTR, caller)
        }

    @Test
    fun `K2 - a managed_jwks pin body with approved_origins answers 400 and the service is never called`() {
        val sent = slot<ServiceCreateCmd>()
        val id = UUID.randomUUID()
        val view = ServiceProfileView(BusinessServiceMappingRow(id, id, "svc", true, "ACTIVE", id, 1L), emptyList())
        every { service.createService(caller, capture(sent)) } returns
            RegistryCommandOutcome.Applied(view, RegistryCommandOutcome.HTTP_CREATED)

        controller.createService(body(id, ""","approved_origins":["https://keys.example.test"]"""), null, request).statusCode shouldBe
            HttpStatus.BAD_REQUEST
        verify(exactly = 0) { service.createService(any(), any()) }

        controller.createService(body(id, ""), null, request).statusCode shouldBe HttpStatus.CREATED
        sent.captured.initialKey?.managedJwksUri shouldBe "https://keys.example.test/jwks"
    }

    private fun body(
        id: UUID,
        extra: String,
    ) = mapper.readTree(
        """
        {"client_id":"$id","service_principal_id":"$id","initial_key":{"kid":"mk-1","key_source":"managed_jwks",
         "managed_jwks_uri":"https://keys.example.test/jwks","owner_principal_id":"$id",
         "valid_from":"2026-01-01T00:00:00Z","valid_until":"2027-01-01T00:00:00Z"$extra}}
        """.trimIndent(),
    )

    private companion object {
        const val DIGEST_HEX = 64
        const val HTTPS_PORT = 443
    }
}
