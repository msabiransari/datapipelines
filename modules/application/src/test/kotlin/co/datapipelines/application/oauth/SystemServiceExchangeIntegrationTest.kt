package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.UUID

/** `client_credentials` with `private_key_jwt` over the shipped schema and two replicas (#1239 §A.2). */
class SystemServiceExchangeIntegrationTest {
    @Test
    fun `a registered service proves its key and is its own subject`() {
        SystemOauthWorld().use { world ->
            val issued = world.token().shouldBeInstanceOf<TokenOutcome.Issued>()
            val claims = SignedJWT.parse(issued.accessToken).jwtClaimsSet
            claims.subject shouldBe world.serviceUser.toString()
            claims.getStringClaim("principal_type") shouldBe "service"
            claims.getStringClaim("workspace_id") shouldBe world.workspace.toString()
            world.count("oauth_grants", "client_kid = 'service-key-1' AND ceremony_id IS NULL AND principal_type = 'service'") shouldBe 1
            world.count("oauth_families", "kind = 'service' AND client_id = '${world.service}'") shouldBe 1
        }
    }

    @Test
    fun `a System admission mints the system scope without a workspace or role`() {
        SystemOauthWorld().use { world ->
            val current = world.admissionOf(world.service)
            world.access.admissions.remove(current.id)
            world.admit(world.service, world.serviceUser, null, current.actions)
            val issued = world.token(world.serviceRequest(scope = "system")).shouldBeInstanceOf<TokenOutcome.Issued>()
            issued.scope shouldBe "system"
            val claims = SignedJWT.parse(issued.accessToken).jwtClaimsSet
            (claims.getClaim("workspace_id") == null && claims.getClaim("role") == null) shouldBe true
            world.token(world.serviceRequest(scope = "workspace")) shouldBe refused(OauthError.INVALID_SCOPE)
        }
    }

    @Test
    fun `no assertion but the exact registered one authenticates`() {
        SystemOauthWorld().use { world ->
            val key = SystemOauthWorld.STRANGER_KEY
            val assertions =
                listOf(
                    world.assertion(audience = SystemOauthWorld.ENDPOINTS.issuer),
                    world.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke),
                    world.assertion(kid = "service-key-2"),
                    world.assertion(key = key),
                    world.assertion(key = key, header = { it.jwk(key.toPublicJWK()) }),
                    world.assertion(header = { it.jwkURL(URI("https://evil.example.test/jwks")) }),
                    world.assertion(header = { it.x509CertURL(URI("https://evil.example.test/x5u")) }),
                    world.assertion(seconds = 301),
                    world.assertion(seconds = -1),
                    world.assertion(clientId = world.browser),
                    world.assertion(clientId = UUID.randomUUID()),
                    "not-a-jwt",
                )
            assertions.forEach { world.token(world.serviceRequest(assertion = it)) shouldBe refused(OauthError.INVALID_CLIENT) }
            world.token(world.serviceRequest(clientId = world.browser)) shouldBe refused(OauthError.INVALID_CLIENT)
            world.count("oauth_grants") shouldBe 0
            world.count("oauth_assertion_ids", "client_id = '${world.service}'") shouldBe 0
        }
    }

    @Test
    fun `an assertion works once across replicas, a refusal spends it and an outage does not`() {
        SystemOauthWorld().use { world ->
            val used = world.assertion()
            world.token(world.serviceRequest(assertion = used)).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.replicaA.backend.token(world.serviceRequest(assertion = used), CORRELATION) shouldBe refused(OauthError.INVALID_CLIENT)

            val denied = world.assertion()
            world.token(world.serviceRequest(assertion = denied, workspaceId = world.otherWorkspace)) shouldBe
                refused(OauthError.UNAUTHORIZED_CLIENT)
            world.token(world.serviceRequest(assertion = denied)) shouldBe refused(OauthError.INVALID_CLIENT)

            val waiting = world.assertion()
            world.access.unavailable = true
            world.token(world.serviceRequest(assertion = waiting)) shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
            world.access.unavailable = false
            world.token(world.serviceRequest(assertion = waiting)).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.count("oauth_grants") shouldBe 2
            world.count("oauth_assertion_ids", "client_id = '${world.service}'") shouldBe 3
        }
    }

    @Test
    fun `a retired key, a disabled service or another resource mints nothing`() {
        SystemOauthWorld().use { world ->
            world.token(world.serviceRequest(resource = "https://dp.example.test/api/business/v1/")) shouldBe
                refused(OauthError.INVALID_TARGET)
            world.owner.update("UPDATE public.oauth_system_services SET state = 'DISABLED' WHERE client_id = ?", world.service)
            world.token() shouldBe refused(OauthError.INVALID_CLIENT)
            world.owner.update("UPDATE public.oauth_system_services SET state = 'ACTIVE' WHERE client_id = ?", world.service)
            world.access.onMint = {
                world.owner.update(
                    "UPDATE public.oauth_system_service_keys SET state = 'RETIRED', retired_at = now(), revision = 2 WHERE client_id = ?",
                    world.service,
                )
            }
            world.token() shouldBe refused(OauthError.INVALID_CLIENT)
            world.token() shouldBe refused(OauthError.INVALID_CLIENT)
            world.count("oauth_grants") shouldBe 0
        }
    }

    @Test
    fun `inactive issuance answers unavailable after authenticating and spends nothing`() {
        SystemOauthWorld(active = false).use { world ->
            world.token() shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
            world.token(world.serviceRequest(assertion = "bad")) shouldBe refused(OauthError.INVALID_CLIENT)
            world.count("oauth_assertion_ids", "client_id = '${world.service}'") shouldBe 0
            world.count("oauth_signing_keys") shouldBe 0
        }
    }

    @Test
    fun `only a client that proved itself pays from its own allowance`() {
        SystemOauthWorld().use { world ->
            fun payer(
                clientId: UUID?,
                assertion: String?,
                endpoint: ClientEndpoint = ClientEndpoint.TOKEN,
            ) = world.replicaA.backend.clientBudget(clientId, assertion, endpoint)

            payer(world.browser, null) shouldBe ClientBudget.Registered(world.browser, SystemOauthWorld.ORIGIN)
            payer(world.service, null) shouldBe ClientBudget.Unknown
            payer(UUID.randomUUID(), null) shouldBe ClientBudget.Unknown
            payer(null, world.assertion()) shouldBe ClientBudget.Registered(world.service, null)
            payer(world.service, world.assertion(), ClientEndpoint.REVOKE) shouldBe ClientBudget.Unknown
            payer(world.service, world.assertion(key = SystemOauthWorld.STRANGER_KEY)) shouldBe ClientBudget.Unknown
        }
    }

    private fun SystemOauthWorld.token(
        request: co.datapipelines.auth.oauth.TokenRequest.ClientCredentials = serviceRequest(),
    ): TokenOutcome = replicaB.backend.token(request, CORRELATION)

    private fun refused(error: OauthError) = TokenOutcome.Refused(error)

    private companion object {
        const val CORRELATION = "corr-1239"
    }
}
