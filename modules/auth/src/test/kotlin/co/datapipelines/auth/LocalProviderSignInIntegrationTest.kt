package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletResponse
import java.util.UUID

/**
 * #1417, rows R5 and R9: a provider sign-in where management MFA is not required, through the real handler, completion and
 * request filter on PostgreSQL, and the issuer's refusal where it is required.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalProviderSignInIntegrationTest {
    private val fx = ProviderPinFixture("local_provider_sign_in", mode = ManagementMfaMode.NOT_REQUIRED)
    private val required = ProviderPinFixture("local_provider_required")

    @AfterAll
    fun close() {
        fx.close()
        required.close()
    }

    @Test
    fun `a provider sign-in is complete at the callback, with its provider and binding pins and no MFA claims`() {
        val p = fx.provider()
        val member = fx.member(p)

        val answer = fx.callbackFor(p, member)

        answer.redirectedUrl shouldBe "/dashboard"
        answer.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        val claims = fx.claims(sessionOf(answer))
        claims[JwtService.MFA_AT_CLAIM].shouldBeNull()
        claims[JwtService.MFA_EPOCH_CLAIM].shouldBeNull()
        claims[JwtService.PROVIDER_ID_CLAIM] shouldBe p.id.toString()
        (claims[JwtService.PROVIDER_REV_CLAIM] as Number).toLong() shouldBe p.revision
        val principal = fx.present(sessionOf(answer)).principal.shouldNotBeNull()
        principal.bindingPin.shouldNotBeNull()
        principal.mfaEpoch.shouldBeNull()
        fx.challengesOf(member.email) shouldBe 0
        verifiedDetails(member) shouldBe listOf("false")
    }

    @Test
    fun `control - the same callback where MFA is required opens a challenge and issues no session`() {
        val p = required.provider()
        val member = required.member(p)

        val answer = required.callbackFor(p, member)

        answer.redirectedUrl shouldBe "/auth/mfa/challenge"
        answer.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.value.orEmpty() shouldBe ""
        required.challenge(required.rawTx(answer)).memberId shouldBe member.id
        required.loginSuccesses(member.id) shouldBe 0
    }

    @Test
    fun `a disabled or moved provider refuses the callback at the provider gate`() {
        val changes = mapOf<String, (AuthProviderRow) -> Unit>("disabled" to { fx.disable(it) }, "moved" to { fx.advance(it) })
        changes.forEach { (label, change) ->
            withClue(label) {
                val p = fx.provider()
                val member = fx.member(p)
                change(p)

                refusedWithoutSession(fx.callbackFor(p, member), member)
                fx.oidcErrors(p.registrationId, "provider_unavailable") shouldBe 1
            }
        }
    }

    /**
     * The completion judges everything again after the workspace is resolved. The provider's revision is judged by
     * [ProviderSignInGate], the binding by [MfaLoginCompletion]'s live identity check.
     */
    @Test
    fun `a change between the callback and the completion issues no session`() {
        val changes =
            mapOf<String, (AuthProviderRow, User) -> Unit>(
                "provider disabled" to { p, _ -> fx.disable(p) },
                "provider moved" to { p, _ -> fx.advance(p) },
                "binding reset" to { _, member -> fx.userService.resetIdentity(member.id, UUID.randomUUID()) shouldBe true },
                "account deactivated" to { _, member -> fx.deactivateAccountOf(member) },
                "directory identity disabled" to { _, member -> fx.disableDirectoryIdentity(member) },
            )
        changes.forEach { (label, change) ->
            withClue(label) {
                val p = fx.provider()
                val member = fx.member(p)
                every { fx.workspaces.workspaceForLogin(match { it.id == member.id }, any(), any()) } answers {
                    change(p, member)
                    null
                }

                refusedWithoutSession(fx.callbackFor(p, member), member)
                fx.oidcErrors(p.registrationId, "sign_in_no_longer_valid") shouldBe 1
            }
        }
    }

    @Test
    fun `the request filter ends a live session when its binding is reset or its provider moves`() {
        val changes =
            mapOf<String, (AuthProviderRow, User) -> Unit>(
                "binding reset" to { _, member -> fx.userService.resetIdentity(member.id, UUID.randomUUID()) shouldBe true },
                "provider moved" to { p, _ -> fx.advance(p) },
                "provider disabled" to { p, _ -> fx.disable(p) },
            )
        changes.forEach { (label, change) ->
            withClue(label) {
                val p = fx.provider()
                val member = fx.member(p)
                val session = sessionOf(fx.callbackFor(p, member))
                fx.present(session).principal.shouldNotBeNull()

                change(p, member)

                val refused = fx.present(session)
                refused.principal.shouldBeNull()
                refused.error.shouldBeInstanceOf<SessionInvalidException>()
            }
        }
    }

    /** R9: the last line of defence. Even a caller that reaches the issuer without a code gets no session. */
    @Test
    fun `where MFA is required the issuer refuses a sign-in without a verified factor epoch`() {
        val member = required.localMember()
        required.mfa.primaryOnlyLogin(member, LoginMethod.PWD, "local", attemptLocator = null).shouldBeNull()
        val challenge = required.challenge(required.mfa.beginPrimaryLogin(member, LoginMethod.PWD, "local").rawToken)
        val before = required.completionFields(member.id)

        shouldThrow<MfaRequiredException> {
            required.mfa.completePrimaryOnly(MfaService.PrimaryOnlyLogin(member, challenge, revocationEpoch = 1), null, null)
        }

        required.loginSuccesses(member.id) shouldBe 0
        required.completionFields(member.id) shouldBe before
    }

    private fun refusedWithoutSession(
        answer: MockHttpServletResponse,
        member: User,
    ) {
        answer.redirectedUrl shouldBe ProviderPinFixture.REFUSED
        answer.getCookie(OidcSuccessHandler.SESSION_COOKIE)?.value.orEmpty() shouldBe ""
        fx.loginSuccesses(member.id) shouldBe 0
    }

    private fun sessionOf(answer: MockHttpServletResponse): String =
        answer.getCookie(OidcSuccessHandler.SESSION_COOKIE).shouldNotBeNull().value

    private fun verifiedDetails(member: User): List<String?> =
        fx.owner.queryForList(
            "SELECT details_json->>'authenticator_verified' FROM public.audit_log WHERE event = 'auth.login.success' AND user_id = ?",
            String::class.java,
            member.id,
        )
}

internal fun ProviderPinFixture.deactivateAccountOf(member: User) {
    owner.update("UPDATE public.users SET is_active = FALSE WHERE id = ?", member.id) shouldBe 1
}

internal fun ProviderPinFixture.disableDirectoryIdentity(member: User) {
    owner.update("UPDATE public.auth_identities SET state = 'DISABLED' WHERE local_account_id = ?", member.id) shouldBe 1
}
