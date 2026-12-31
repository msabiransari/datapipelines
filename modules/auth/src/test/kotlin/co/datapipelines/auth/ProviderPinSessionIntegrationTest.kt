package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID

/**
 * #1293 round 5, rows P5 to P7: MFA completion decides a provider challenge against the provider row its pin names, the
 * step-up and the factor replacement copy the pin of the session they replace, and the filter refuses a provider session
 * without a complete pin while a password session is untouched. The workspace switch of P6 is in
 * `WorkspaceSwitchProviderPinTest` (modules/web), where its controller lives.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderPinSessionIntegrationTest {
    private val fx = ProviderPinFixture("provider_pin_session_1293")

    @AfterAll
    fun close() = fx.close()

    @Test
    fun `P5 - completion refuses a moved, disabled or expired provider and a challenge without a pin, and issues nothing`() {
        val cases =
            listOf<Pair<String, (ProviderPinFixture, AuthProviderRow) -> Unit>>(
                "moved to r plus 1" to { f, p -> f.advance(p) },
                "disabled" to { f, p -> f.disable(p) },
                "metadata expired" to { f, p -> f.expire(p) },
            )
        cases.forEach { (name, change) ->
            withClue(name) {
                val p = fx.provider()
                val member = fx.member(p)
                val raw = fx.rawTx(fx.callbackFor(p, member))
                fx.challenge(raw).providerPin shouldBe ProviderPin(p.id, p.revision)
                change(fx, p)

                shouldThrow<SessionInvalidException> { fx.completeChallenge(raw, member.id) }
                fx.loginSuccesses(member.id) shouldBe 0
            }
        }
        withClue("no pin") {
            val p = fx.provider()
            val member = fx.member(p)
            val raw = fx.mfa.beginPrimaryLogin(member, LoginMethod.OIDC, p.registrationId).rawToken
            fx.challenge(raw).providerPin.shouldBeNull()

            shouldThrow<SessionInvalidException> { fx.completeChallenge(raw, member.id) }
            fx.loginSuccesses(member.id) shouldBe 0
        }
    }

    @Test
    fun `P5 control - with the provider unchanged the completion issues a session`() {
        val p = fx.provider()
        val member = fx.member(p)
        val raw = fx.rawTx(fx.callbackFor(p, member))

        fx.completeChallenge(raw, member.id).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
        fx.loginSuccesses(member.id) shouldBe 1
    }

    @Test
    fun `P6 - a step-up of a provider session carries its pin, and of a password session carries none`() {
        val (p, member, principal) = providerSession()
        val step = fx.mfa.beginStepUpChallenge(principal, null).rawToken
        val stepped = fx.completeChallenge(step, member.id, principal).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
        assertPin(stepped.session.jwt, ProviderPin(p.id, p.revision))

        val local = fx.localMember()
        val localPrincipal = fx.present(fx.session(local, LoginMethod.PWD)).principal.shouldNotBeNull()
        val localStep = fx.mfa.beginStepUpChallenge(localPrincipal, null).rawToken
        val localStepped = fx.completeChallenge(localStep, local.id, localPrincipal).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
        assertPin(localStepped.session.jwt, null)
    }

    @Test
    fun `P6 - an MFA replacement of a provider session carries its pin, and of a password session carries none`() {
        val (p, member, principal) = providerSession()
        assertPin(replace(principal, member.id, password = null), ProviderPin(p.id, p.revision))

        val local = fx.localMember()
        val localPrincipal = fx.present(fx.session(local, LoginMethod.PWD)).principal.shouldNotBeNull()
        assertPin(replace(localPrincipal, local.id, password = "current-password"), null)
    }

    @Test
    fun `P7 - a provider session without a complete pin is refused and cleared, a password session is accepted`() {
        val p = fx.provider()
        val member = fx.member(p)
        val refused =
            mapOf(
                "amr oidc, no pin" to fx.session(member, LoginMethod.OIDC),
                "amr oidc, id and no revision" to fx.session(member, LoginMethod.OIDC, providerId = p.id),
            )
        refused.forEach { (name, session) ->
            withClue(name) {
                val presented = fx.present(session)
                presented.principal.shouldBeNull()
                presented.error.shouldBeInstanceOf<SessionInvalidException>().code shouldBe AuthErrorCodes.SESSION_INVALID
                presented.response
                    .getCookie(OidcSuccessHandler.SESSION_COOKIE)
                    .shouldNotBeNull()
                    .maxAge shouldBe 0
            }
        }
        val local = fx.localMember()
        val accepted = fx.present(fx.session(local, LoginMethod.PWD))
        accepted.error.shouldBeNull()
        accepted.principal
            .shouldNotBeNull()
            .providerPin
            .shouldBeNull()
    }

    @Test
    fun `P7 - with every provider disabled and local accounts enabled, a local administrator's password session is accepted`() {
        fx.provider()
        fx.owner.update("UPDATE public.auth_providers SET state = 'DISABLED'")
        val sub = UUID.randomUUID().toString()
        val admin = fx.users.insertHumanFixture("$sub@local.example", "Local Admin", null, "local", sub, isAdmin = true, jdbc = fx.owner)
        fx.users.setPassword(admin.id, "hash-not-read", mustChange = false)
        TestMfaSupport.seedActiveAuthenticator(fx.mfaRepository, MfaSealer(TestMfaSupport.sealer), admin.id)
        val usable = fx.owner.queryForObject("SELECT count(*) FROM public.auth_providers WHERE state = 'ACTIVE'", Int::class.java)
        usable shouldBe 0

        val presented = fx.present(fx.session(admin, LoginMethod.PWD))

        presented.error.shouldBeNull()
        presented.principal.shouldNotBeNull().superAdmin shouldBe true
    }

    private data class ProviderSession(
        val provider: AuthProviderRow,
        val member: User,
        val principal: AuthenticatedPrincipal,
    )

    /** A provider sign-in completed through the real callback and MFA, presented to the filter. */
    private fun providerSession(): ProviderSession {
        val p = fx.provider()
        val member = fx.member(p)
        val raw = fx.rawTx(fx.callbackFor(p, member))
        val session =
            fx
                .completeChallenge(raw, member.id)
                .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
                .session.jwt
        val principal = fx.present(session).principal.shouldNotBeNull()
        principal.providerPin shouldBe ProviderPin(p.id, p.revision)
        return ProviderSession(p, member, principal)
    }

    private fun replace(
        principal: AuthenticatedPrincipal,
        userId: UUID,
        password: String?,
    ): String {
        val started =
            fx.mfa
                .startReplacement(principal, fx.nextCode(userId), password, clientIp = null)
                .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()
        val code = TotpEngine.codeAt(started.display.manualSecret, TotpEngine.stepFor(Instant.now()))
        return fx.mfa
            .verifyReplacement(principal, started.rawTxToken, code, null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
            .session.jwt
    }

    private fun assertPin(
        session: String,
        pin: ProviderPin?,
    ) {
        val claims = fx.claims(session)
        claims[JwtService.PROVIDER_ID_CLAIM] shouldBe pin?.id?.toString()
        (claims[JwtService.PROVIDER_REV_CLAIM] as Number?)?.toLong() shouldBe pin?.revision
    }
}
