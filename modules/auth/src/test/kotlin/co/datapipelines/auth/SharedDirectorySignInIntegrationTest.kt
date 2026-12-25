package co.datapipelines.auth

import co.datapipelines.auth.ProviderPinFixture.Companion.REFUSED
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletResponse
import java.util.UUID

/**
 * #1337 R6.1 and A13 at the provider callback, over real PostgreSQL: a known credential decides before the address is
 * read, a first claim needs the provider's own verification, and the credential pin ends sessions and open challenges.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedDirectorySignInIntegrationTest {
    private val fx = ProviderPinFixture("shared_directory_sign_in_1337")
    private val actor = UUID.randomUUID()

    @AfterAll
    fun close() = fx.close()

    private fun signIn(
        provider: AuthProviderRow,
        email: String,
        subject: String,
        emailVerified: Any? = true,
    ): MockHttpServletResponse =
        fx.callback(
            provider.registrationId,
            email,
            provider.id.toString(),
            provider.revision.toString(),
            subject,
            emailVerified = emailVerified,
        )

    @Test
    fun `a known credential signs in under its stored address whatever the provider now sends`() {
        val p = fx.provider()
        val member = fx.member(p)
        val moved = "moved-${UUID.randomUUID()}@pin.example"

        listOf(true, false, null).forEach { verified ->
            withClue("email_verified=$verified") {
                val response = signIn(p, moved, member.providerSubject, emailVerified = verified)

                fx.challenge(fx.rawTx(response)).memberId shouldBe member.id
                fx.usersWithEmail(member.email) shouldBe 1
                fx.usersWithEmail(moved) shouldBe 0
            }
        }
    }

    @Test
    fun `a first claim needs a boolean true, for a new address and for a reset account, whatever the trust knob says`() {
        val p = fx.provider()
        fx.owner.update("UPDATE public.auth_providers SET trust_email_without_verified_claim = TRUE WHERE id = ?", p.id)
        val reset = fx.member(p)
        fx.userService.resetIdentity(reset.id, actor)
        val fresh = "fresh-${UUID.randomUUID()}@pin.example"

        listOf(null, false, "true", 1).forEach { shape ->
            withClue("email_verified=$shape") {
                signIn(p, fresh, UUID.randomUUID().toString(), emailVerified = shape).redirectedUrl shouldBe REFUSED
                signIn(p, reset.email, UUID.randomUUID().toString(), emailVerified = shape).redirectedUrl shouldBe REFUSED
            }
        }
        fx.usersWithEmail(fresh) shouldBe 0
        fx.owner.queryForObject("SELECT provider FROM public.users WHERE id = ?", String::class.java, reset.id) shouldBe "bootstrap"

        // Control: the same two claims with the provider's own verification succeed, and the reset account keeps its id.
        fx.rawTx(signIn(p, fresh, UUID.randomUUID().toString()))
        fx.challenge(fx.rawTx(signIn(p, reset.email, UUID.randomUUID().toString()))).memberId shouldBe reset.id
    }

    @Test
    fun `the credential a reset ended never signs in again`() {
        val p = fx.provider()
        val member = fx.member(p)
        fx.userService.resetIdentity(member.id, actor)

        signIn(p, member.email, member.providerSubject).redirectedUrl shouldBe REFUSED

        fx.oidcErrors(p.registrationId, "identity_binding_inactive") shouldBe 1
    }

    /**
     * #1337 r11 D7: every ownership collision is one public answer. Each class below redirects to the same URL with the same
     * response, writes no user, binding, identity or challenge, and leaves one `auth.login.identity_mismatch` row whose
     * `reason` names the class and whose details carry no subject.
     */
    @Test
    fun `every ownership refusal at the callback is the same answer and only the audit row names its class`() {
        val p = fx.provider()
        val bound = fx.member(p)
        val local = fx.localMember()
        val business = "business-${UUID.randomUUID()}@pin.example"
        fx.owner.update(
            "INSERT INTO public.auth_identities (id, normalized_email, side, local_account_id, state, ever_active, generation) " +
                "VALUES (?, ?, 'business', ?, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'))",
            UUID.randomUUID(),
            business,
            UUID.randomUUID(),
        )
        // Two registrations of one OAuth2 service share its namespace (D1): a subject bound through the first is refused
        // through the second. (A reviewed OIDC alias is the same method as its issuer and is not this class.)
        val first = fx.provider()
        val twin = fx.provider()
        val service = "pin-service-${UUID.randomUUID()}"
        fx.owner.update(
            "UPDATE public.auth_provider_namespaces SET namespace_kind = 'oauth2_provider', namespace_value = ? " +
                "WHERE provider_id IN (?, ?)",
            service,
            first.id,
            twin.id,
        )
        val serviceSubject = UUID.randomUUID().toString()
        val serviceEmail = "$serviceSubject@pin.example"
        fx.claim(first, serviceEmail, serviceSubject, "Service Member", NamespaceKind.OAUTH2_PROVIDER, service)
        val attempts =
            linkedMapOf(
                OidcSuccessHandler.LOCAL_ONLY_ACCOUNT to { signIn(p, local.email, UUID.randomUUID().toString()) },
                OidcSuccessHandler.LINKED_TO_ANOTHER_CREDENTIAL to { signIn(p, bound.email, UUID.randomUUID().toString()) },
                "login_email_unavailable" to { signIn(p, business, UUID.randomUUID().toString()) },
                OidcSuccessHandler.CROSS_REGISTRATION to { signIn(twin, serviceEmail, serviceSubject) },
            )
        val before = directoryState()
        val answers =
            attempts.map { (reason, attempt) ->
                withClue(reason) {
                    val audits = mismatchAudits()
                    val response = attempt()
                    response.redirectedUrl shouldBe "/login?error=identity_mismatch"
                    response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
                    mismatchAudits() shouldBe audits + reason
                    directoryState() shouldBe before
                    listOf(response.status, response.redirectedUrl, response.headerNames.sorted(), response.cookies.map { it.name })
                }
            }
        answers.distinct().size shouldBe 1
        fx.owner
            .queryForList(
                "SELECT details_json::text FROM public.audit_log WHERE event = 'auth.login.identity_mismatch'",
                String::class.java,
            ).forEach { details ->
                details shouldNotContain bound.providerSubject
                details shouldNotContain serviceSubject
                details shouldNotContain business
            }
        fx.challengesOf(bound.email) shouldBe 0
    }

    private fun mismatchAudits(): List<String> =
        fx.owner
            .queryForList(
                "SELECT details_json->>'reason' FROM public.audit_log WHERE event = 'auth.login.identity_mismatch' ORDER BY id",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    /** Every row a sign-in could write: people, directory keys and credentials, and MFA challenges. */
    private fun directoryState(): List<String> =
        fx.owner
            .queryForList(
                "SELECT 'u:' || id || ':' || coalesce(provider, '') || ':' || coalesce(provider_subject, '') FROM public.users " +
                    "UNION ALL SELECT 'i:' || to_jsonb(i)::text FROM public.auth_identities i " +
                    "UNION ALL SELECT 'b:' || to_jsonb(b)::text FROM public.auth_identity_bindings b " +
                    "UNION ALL SELECT 'c:' || id FROM public.member_mfa_challenges ORDER BY 1",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    @Test
    fun `a deactivated account is told it is inactive and gets no challenge`() {
        val p = fx.provider()
        val member = fx.member(p)
        fx.userService.deactivate(member.id, actor)

        val response = signIn(p, member.email, member.providerSubject)

        response.redirectedUrl shouldBe "/login?error=inactive"
        response.getCookie(MfaTokens.TRANSACTION_COOKIE).shouldBeNull()
        fx.challengesOf(member.email) shouldBe 0
    }

    @Test
    fun `a reset or a disable between the callback and the code ends the sign-in`() {
        val endings =
            mapOf<String, (UUID) -> Unit>(
                "reset" to { fx.userService.resetIdentity(it, actor) },
                "disable and enable" to {
                    fx.userService.deactivate(it, actor)
                    fx.userService.activate(it, actor)
                },
            )
        endings.forEach { (name, end) ->
            withClue(name) {
                val p = fx.provider()
                val member = fx.member(p)
                val raw = fx.rawTx(fx.callbackFor(p, member))
                end(member.id)

                (runCatching { fx.completeChallenge(raw, member.id) }.getOrNull() is MfaService.VerifyResult.Verified) shouldBe false
                fx.loginSuccesses(member.id) shouldBe 0
            }
        }
    }

    @Test
    fun `a session carries its credential through step-up and ends with that credential`() {
        val p = fx.provider()
        val member = fx.member(p)
        val opened = verified(fx.rawTx(fx.callbackFor(p, member)), member.id, null)
        val principal = fx.present(opened).principal.shouldNotBeNull()
        val pin = principal.bindingPin.shouldNotBeNull()
        val stepped = verified(fx.mfa.beginStepUpChallenge(principal, null).rawToken, member.id, principal)
        fx
            .present(stepped)
            .principal
            .shouldNotBeNull()
            .bindingPin shouldBe pin

        fx.userService.resetIdentity(member.id, actor)

        listOf(opened, stepped).forEach { session ->
            val presented = fx.present(session)
            presented.principal.shouldBeNull()
            presented.error.shouldBeInstanceOf<SessionInvalidException>()
        }
    }

    @Test
    fun `a provider session that names no credential is refused`() {
        val p = fx.provider()
        val member = fx.member(p)

        val presented = fx.present(fx.session(member, LoginMethod.OIDC, providerId = p.id, providerRevision = p.revision))

        presented.principal.shouldBeNull()
        presented.error.shouldBeInstanceOf<SessionInvalidException>()
    }

    private fun verified(
        rawTx: String,
        memberId: UUID,
        principal: AuthenticatedPrincipal?,
    ): String =
        fx
            .completeChallenge(rawTx, memberId, principal)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
            .session.jwt
}
