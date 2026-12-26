package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthFences
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/** RFC 7009 for System tokens (#1239 §A.4): own family only, one answer for everything unknown, and retryable while unsettled. */
class SystemRevocationIntegrationTest {
    @Test
    fun `a client ends its own token's family, twice with one receipt, and no sibling`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val token = world.mint(world.code(signIn))
            world.mint(world.code(signIn))
            repeat(2) { world.revoke(token) shouldBe RevokeOutcome.Done }
            world.count("oauth_families", "client_id = '${world.browser}' AND state = 'CLOSED' AND close_cause = 'token_revoked'") shouldBe
                1
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1
            world.count("oauth_revocations", "origin_client_id = '${world.browser}' AND state = 'SETTLED'") shouldBe 1
        }
    }

    @Test
    fun `an unknown, foreign or malformed token answers like a revoked one and closes nothing`() {
        SystemOauthWorld().use { world ->
            val token = world.mint(world.code())
            val other = world.client("serving_browser", "browser", SystemOauthWorld.ORIGIN, listOf(SystemOauthWorld.REDIRECT))
            world.revoke(token, clientId = other) shouldBe RevokeOutcome.Done
            world.revoke("not-a-token") shouldBe RevokeOutcome.Done
            world.revoke(token.dropLast(4) + "AAAA") shouldBe RevokeOutcome.Done
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1

            listOf(null, UUID.randomUUID(), world.service).forEach { client ->
                world.revoke(token, clientId = client) shouldBe RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
            }
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1
        }
    }

    @Test
    fun `a service authenticates for this endpoint and its assertion works once`() {
        SystemOauthWorld().use { world ->
            val token =
                world.replicaA.backend
                    .token(
                        world.serviceRequest(),
                        CORRELATION,
                    ).shouldBeInstanceOf<TokenOutcome.Issued>()
                    .accessToken
            val invalid = RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
            world.revoke(token, clientId = null, assertion = world.assertion()) shouldBe invalid
            val assertion = world.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke)
            world.revoke(token, clientId = world.service, assertion = assertion) shouldBe RevokeOutcome.Done
            world.revoke(token, clientId = world.service, assertion = assertion) shouldBe invalid
            world.count("oauth_grants", "state = 'REVOKED'") shouldBe 1
        }
    }

    @Test
    fun `a revocation with an admitted write answers unavailable until the write settled`() {
        SystemOauthWorld().use { world ->
            val token = world.mint(world.code())
            val family = requireNotNull(world.owner.queryForObject("SELECT family_id FROM public.oauth_grants", UUID::class.java))
            val fence = OauthFences.codeChild("system", family).fenceTargets("system").single()
            val write =
                world.fixture
                    .admit(
                        "before-${UUID.randomUUID()}",
                        extraFences = setOf(fence),
                    ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val pending = RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            world.revoke(token) shouldBe pending
            world.count("oauth_grants", "state = 'REVOKED'") shouldBe 1
            world.revoke(token) shouldBe pending
            world.fixture.writer.commit(write.record.decisionId)
            world.fixture.expediteAll()
            world.fixture.runtime.tick()
            world.revoke(token) shouldBe RevokeOutcome.Done
        }
    }

    @Test
    fun `without a proven open side only a token that needs no closure is answered`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val open = world.mint(world.code(signIn))
            val ended = world.mint(world.code(signIn))
            world.revoke(ended) shouldBe RevokeOutcome.Done
            world.side.verdict = ClientSideVerdict.Closed("held")
            world.revoke(open) shouldBe RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            world.revoke(ended) shouldBe RevokeOutcome.Done
            world.revoke("not-a-token") shouldBe RevokeOutcome.Done
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1
        }
    }

    private fun SystemOauthWorld.mint(code: String): String =
        replicaA.backend
            .token(codeRequest(code), CORRELATION)
            .shouldBeInstanceOf<TokenOutcome.Issued>()
            .accessToken

    private fun SystemOauthWorld.revoke(
        token: String,
        clientId: UUID? = browser,
        assertion: String? = null,
    ): RevokeOutcome = replicaB.backend.revoke(RevokeRequest(token, clientId, assertion), CORRELATION)

    private companion object {
        const val CORRELATION = "corr-1239"
    }
}
