package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthFences
import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.collections.shouldBeEmpty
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

    @Test
    fun `only a revocation with something of the client's own to end is charged to it, once`() {
        SystemDelegationWorld().use { delegation ->
            val world = delegation.base
            val charge = CountingCharge()
            val token = world.serviceBearer()
            val stranger = world.memberBearer()
            val delegated = delegation.delegated()
            listOf(stranger, "not-a-token", token.dropLast(4) + "AAAA").forEach {
                world.revokeAsService(it, charge) shouldBe RevokeOutcome.Done
            }
            world.revoke(token, clientId = UUID.randomUUID(), charge = charge) shouldBe RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
            val asBackend = delegation.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke)
            world.revoke(delegated, clientId = null, assertion = asBackend, charge = charge) shouldBe
                RevokeOutcome.Refused(OauthError.UNSUPPORTED_TOKEN_TYPE)
            charge.charged.shouldBeEmpty()

            world.revokeAsService(token, charge) shouldBe RevokeOutcome.Done
            charge.charged shouldBe listOf(world.service)

            charge.decision = Decision.Exhausted(RETRY)
            val receipts = world.owner.queryForList("SELECT * FROM public.oauth_revocations")
            world.revokeAsService(token, charge) shouldBe RevokeOutcome.Done
            world.revokeAsService("not-a-token", charge) shouldBe RevokeOutcome.Done
            charge.charged shouldBe listOf(world.service)
            world.owner.queryForList("SELECT * FROM public.oauth_revocations") shouldBe receipts
        }
    }

    @Test
    fun `a closure still waiting for a write is charged again, and without allowance it does not move`() {
        SystemOauthWorld().use { world ->
            val token = world.mint(world.code())
            val family = requireNotNull(world.owner.queryForObject("SELECT family_id FROM public.oauth_grants", UUID::class.java))
            val fence = OauthFences.codeChild("system", family).fenceTargets("system").single()
            val write =
                world.fixture
                    .admit("before-${UUID.randomUUID()}", extraFences = setOf(fence))
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val pending = RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            world.revoke(token) shouldBe pending
            world.fixture.writer.commit(write.record.decisionId)

            val charge = CountingCharge(Decision.Exhausted(RETRY))
            val before = world.closures()
            world.revoke(token, charge = charge) shouldBe RevokeOutcome.Refused(OauthError.RATE_LIMITED, RETRY)
            world.closures() shouldBe before
            charge.decision = Decision.Allowed
            world.revoke(token, charge = charge) shouldBe pending
            charge.charged shouldBe listOf(world.browser, world.browser)
        }
    }

    @Test
    fun `while the allowance cannot be read nothing ends, the assertion is spent and a fresh one revokes`() {
        SystemOauthWorld().use { world ->
            val token = world.serviceBearer()
            val charge = CountingCharge(Decision.Unavailable("down"))
            val assertion = world.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke)
            val before = world.closures()
            world.revoke(token, world.service, assertion, charge) shouldBe RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            charge.charged shouldBe listOf(world.service)
            charge.decision = Decision.Allowed
            world.revoke(token, world.service, assertion, charge) shouldBe RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
            charge.charged shouldBe listOf(world.service)
            world.closures() shouldBe before
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1

            world.revokeAsService(token, charge) shouldBe RevokeOutcome.Done
            world.count("oauth_grants", "state = 'REVOKED'") shouldBe 1
            charge.charged shouldBe listOf(world.service, world.service)
        }
    }

    /** Everything a revocation writes: its receipts, the families and grants it closes, and the transitions that finish it. */
    private fun SystemOauthWorld.closures() =
        listOf("oauth_revocations", "oauth_families", "oauth_grants", "write_transitions").map { table ->
            owner.queryForList("SELECT to_jsonb(t)::text FROM public.$table t ORDER BY 1", String::class.java)
        }

    private fun SystemOauthWorld.revokeAsService(
        token: String,
        charge: CountingCharge,
    ) = revoke(token, service, assertion(audience = SystemOauthWorld.ENDPOINTS.revoke), charge)

    private fun SystemOauthWorld.mint(code: String): String =
        replicaA.backend
            .token(codeRequest(code), CORRELATION)
            .shouldBeInstanceOf<TokenOutcome.Issued>()
            .accessToken

    private fun SystemOauthWorld.revoke(
        token: String,
        clientId: UUID? = browser,
        assertion: String? = null,
        charge: CountingCharge = CountingCharge(),
    ): RevokeOutcome = replicaB.backend.revoke(RevokeRequest(token, clientId, assertion), charge, CORRELATION)

    private companion object {
        const val CORRELATION = "corr-1239"
        const val RETRY = 21L
    }
}
