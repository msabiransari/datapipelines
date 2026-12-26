package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessBrowserCallerOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofIssue
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofTarget
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.VerifiedUpstreamIdentity
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/** Sealed sign-in evidence, the proofs over it, and the browser caller of protected routes (#1239 §A.2). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSignInEvidenceIntegrationTest {
    private val rig = RegistryRig()
    private val transactions = TransactionTemplate(rig.bed.transactionManager)

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `with onboarding registered an unlinked identity gets a session that carries only its evidence`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val browser = world.begin()
        val answer = world.upstream.signsIn(world.issuer, "newcomer")
        val code = world.callback(browser, answer).shouldBeInstanceOf<AuthorizeOutcome.Code>().code
        val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        val opened = world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        opened.state shouldBe "UNBOUND"
        val session = world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Restricted>().session
        session.subjectPrincipalId shouldBe null
        world.replicaA.issuer.resourceGrants
            .issue(session) shouldBe ResourceGrantOutcome.Restricted(BusinessSessionState.UNBOUND)
        world.count("identity_links") shouldBe 0
        withClue("the identity is stored only sealed") { evidence() shouldNotContain "newcomer" }
        val proofs = world.replicaB.issuer.proofVerifier
        shouldThrow<IllegalStateException> { proofs.consumeEvidence(session) }
        withClue("work that rolls back leaves the evidence") {
            transactions.execute {
                proofs.consumeEvidence(session).shouldBeInstanceOf<SignInProofVerdict.Verified>()
                it.setRollbackOnly()
            }
        }
        val spent = transactions.execute { proofs.consumeEvidence(session) }.shouldNotBeNull()
        spent
            .shouldBeInstanceOf<SignInProofVerdict.Verified>()
            .proof.identity.subject shouldBe "newcomer"
        withClue("the evidence pays once, and its session ends with it") {
            transactions.execute { proofs.consumeEvidence(session) }.shouldBeInstanceOf<SignInProofVerdict.Denied>()
            world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        }
    }

    @Test
    fun `a replayed code of somebody without a link yet ends their onboarding session`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val answer = world.upstream.signsIn(world.issuer, "newcomer")
        val code = world.callback(world.begin(), answer).shouldBeInstanceOf<AuthorizeOutcome.Code>().code
        val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        val opened = world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.verify(opened) shouldBe BrowserSessionVerdict.Denied("session_family_ended")
        world.count("oauth_families", "close_cause = 'code_replayed'") shouldBe 1
    }

    @Test
    fun `with onboarding registered a known person without an assignment has a session without authority`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val person = world.linked()
        val opened = world.session(person)
        opened.state shouldBe "NO_ACCESS"
        val session = world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Restricted>().session
        session.subjectPrincipalId shouldBe person.principalId
        session.selection shouldBe null
        transactions
            .execute {
                world.replicaA.issuer.proofVerifier
                    .consumeEvidence(session)
            }.shouldBeInstanceOf<SignInProofVerdict.Denied>()
    }

    @Test
    fun `a link proof is one purpose, client, origin and browser, and is spent once`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val session = world.verify(world.session(person)).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        val browser = world.begin()
        world.code(person, browser = browser)
        val attempt = requireNotNull(attemptOf(world))
        val own = world.binding(browser)
        val identity = VerifiedUpstreamIdentity(world.issuer, "second-identity", Instant.now())
        val subject = LinkProofSubject(person.principalId, UUID.randomUUID(), session.sid, session.sessionRevision)
        val issuer = world.replicaA.issuer.proofIssuer
        val stale = SignInProofTarget.IdentityLink(subject.copy(sessionRevision = 2))
        issuer.issue(attempt, own, identity, stale) shouldBe SignInProofIssue.Denied("session_mismatch")
        issuer.issue(attempt, world.binding(world.begin()), identity, SignInProofTarget.IdentityLink(subject)) shouldBe
            SignInProofIssue.Denied("attempt_binding_mismatch")
        val old = identity.copy(authenticatedAt = Instant.now().minusSeconds(301))
        issuer.issue(attempt, own, old, SignInProofTarget.IdentityLink(subject)) shouldBe SignInProofIssue.Denied("evidence_expired")
        val issued =
            issuer
                .issue(
                    attempt,
                    own,
                    identity,
                    SignInProofTarget.IdentityLink(subject),
                ).shouldBeInstanceOf<SignInProofIssue.Issued>()
        val proof = issued.proof.value
        val proofs = world.replicaB.issuer.proofVerifier
        val refused =
            listOf(
                SignInProofPurpose.MANAGED_ONBOARDING to own,
                SignInProofPurpose.TRANSITION_STATUS to own,
                SignInProofPurpose.IDENTITY_LINK to world.binding(world.begin()),
                SignInProofPurpose.IDENTITY_LINK to
                    SignInProofBinding(RegistrySide.BUSINESS, UUID.randomUUID(), own.origin, own.browser),
                SignInProofPurpose.IDENTITY_LINK to
                    SignInProofBinding(RegistrySide.BUSINESS, own.clientId, "https://evil.example.test", own.browser),
                SignInProofPurpose.IDENTITY_LINK to SignInProofBinding(RegistrySide.SYSTEM, own.clientId, own.origin, own.browser),
            )
        refused.forEach { (purpose, binding) ->
            withClue("$purpose $binding") {
                transactions.execute { proofs.consume(proof, purpose, binding) }.shouldBeInstanceOf<SignInProofVerdict.Denied>()
            }
        }
        val spent = transactions.execute { proofs.consume(proof, SignInProofPurpose.IDENTITY_LINK, own) }
        spent.shouldBeInstanceOf<SignInProofVerdict.Verified>().proof.let {
            it.link shouldBe subject
            it.identity.subject shouldBe "second-identity"
        }
        transactions
            .execute {
                proofs.consume(
                    proof,
                    SignInProofPurpose.IDENTITY_LINK,
                    own,
                )
            }.shouldBeInstanceOf<SignInProofVerdict.Denied>()
    }

    @Test
    fun `a sign-in that was refused proves nothing`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val session = world.verify(world.session(person)).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        val browser = world.begin()
        world.callback(browser, world.upstream.signsIn(world.issuer, "nobody")).shouldBeInstanceOf<AuthorizeOutcome.Return>()
        world.count("oauth_attempts", "state = 'REFUSED'") shouldBe 1
        val subject = LinkProofSubject(person.principalId, UUID.randomUUID(), session.sid, session.sessionRevision)
        world.linkProof(browser, subject) shouldBe SignInProofIssue.Denied("attempt_not_completed")
    }

    @Test
    fun `a link proof ends with the session, the link or the entry it was issued under`() {
        val ended =
            listOf<Pair<String, BusinessPeopleWorld.(LinkedPerson, String) -> Unit>>(
                "a replayed code" to { _, code -> exchange(codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Refused>() },
                "a session on its way out" to { _, _ -> rig.bed.migrator.update(PENDING) shouldBe 1 },
                "the person's link" to { person, _ ->
                    biz.applied(BusinessAdminCommand.RevokeIdentityLink(person.linkId, 2L, "ended"), entries.admin)
                },
                "the entry" to { _, _ ->
                    rig.business
                        .updateProviderBinding(
                            entries.operator,
                            pair.binding.id,
                            ProviderBindingUpdateCmd(pair.binding.revision, state = "DISABLED"),
                        ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                },
            )
        ended.forEach { (what, end) ->
            withClue(what) {
                val world = BusinessPeopleWorld(rig)
                val person = world.member()
                val code = world.code(person)
                val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
                val opened = world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
                val session = world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
                val browser = world.begin()
                world.code(person, browser = browser)
                val subject = LinkProofSubject(person.principalId, UUID.randomUUID(), session.sid, session.sessionRevision)
                val proof =
                    world
                        .linkProof(browser, subject)
                        .shouldBeInstanceOf<SignInProofIssue.Issued>()
                        .proof.value
                world.end(person, code)
                val proofs = world.replicaB.issuer.proofVerifier
                transactions
                    .execute { proofs.consume(proof, SignInProofPurpose.IDENTITY_LINK, world.binding(browser)) }
                    .shouldBeInstanceOf<SignInProofVerdict.Denied>()
                world.count("oauth_sign_in_proofs", "consumed_at IS NULL") shouldBe 1
                world.linkProof(browser, subject).shouldBeInstanceOf<SignInProofIssue.Denied>()
            }
        }
    }

    private fun BusinessPeopleWorld.linkProof(
        browser: Browser,
        subject: LinkProofSubject,
    ): SignInProofIssue =
        replicaA.issuer.proofIssuer.issue(
            requireNotNull(attemptOf(this)),
            binding(browser),
            VerifiedUpstreamIdentity(issuer, "second-identity", Instant.now()),
            SignInProofTarget.IdentityLink(subject),
        )

    @Test
    fun `a protected route takes its browser from the session cookie, and a change also needs the bearer`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val opened = world.session(person)
        val port = world.replicaA.issuer.browserCallers
        val cookie = "theme=dark; ${cookieOf(opened.clientId)}=${opened.locator}"
        val bearer = "Bearer ${opened.sessionBearer}"

        fun resolve(
            authorization: String?,
            cookies: String?,
            method: String = "GET",
        ) = port.resolve(authorization, cookies, opened.pageProof, "/api/business/v1/items", method)

        val caller = resolve(null, cookie).shouldBeInstanceOf<BusinessBrowserCallerOutcome.Verified>().caller
        caller.subjectPrincipalId shouldBe person.principalId
        caller.audience shouldBe EntryWorld.AUDIENCE
        resolve(bearer, cookie, "POST").shouldBeInstanceOf<BusinessBrowserCallerOutcome.Verified>().caller.sessionId shouldBe
            caller.sessionId
        resolve(null, null) shouldBe BusinessBrowserCallerOutcome.Absent
        resolve("Bearer another-kind", cookie) shouldBe BusinessBrowserCallerOutcome.Absent
        resolve(null, cookie, "POST") shouldBe unauthenticated("session_bearer_required")
        resolve(bearer, null) shouldBe unauthenticated("session_unknown")
        resolve("Bearer dpa_session_${"x".repeat(43)}", cookie) shouldBe unauthenticated("session_bearer_unknown")
        val second = "${cookieOf(UUID.randomUUID())}=${"y".repeat(43)}"
        resolve(null, "$cookie; $second") shouldBe unauthenticated("session_cookie_ambiguous")
        resolve(bearer, "$cookie; $second").shouldBeInstanceOf<BusinessBrowserCallerOutcome.Verified>()
    }

    private fun cookieOf(clientId: UUID): String = "__Host-dpa-$clientId"

    private fun unauthenticated(reason: String) = BusinessBrowserCallerOutcome.Rejected(BusinessError.UNAUTHENTICATED, reason)

    private fun BusinessPeopleWorld.binding(browser: Browser) =
        SignInProofBinding(RegistrySide.BUSINESS, app.clientId, requireNotNull(app.origin), browser.attempt)

    private fun attemptOf(world: BusinessPeopleWorld): UUID? =
        rig.bed.migrator.queryForObject(
            "SELECT id FROM business_auth.oauth_attempts WHERE client_id = ? ORDER BY created_at DESC LIMIT 1",
            UUID::class.java,
            world.app.clientId,
        )

    private fun evidence(): String =
        rig.bed.migrator
            .queryForList("SELECT to_jsonb(p) - 'evidence_sealed' FROM business_auth.oauth_sign_in_proofs p", String::class.java)
            .joinToString()

    private companion object {
        const val PENDING = "UPDATE business_auth.sessions SET state = 'PENDING_TRANSITION' WHERE entry_id IS NOT NULL"
    }
}
