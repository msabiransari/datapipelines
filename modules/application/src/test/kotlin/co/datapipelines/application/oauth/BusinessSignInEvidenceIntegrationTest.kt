package co.datapipelines.application.oauth

import co.datapipelines.application.registry.ClientUpdateCmd
import co.datapipelines.application.registry.EntryWorld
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
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.SignInProofIssue
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.VerifiedBusinessSession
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
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Sealed sign-in evidence, the proofs over it, and the browser caller of protected routes (#1239 §A.2). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSignInEvidenceIntegrationTest {
    private val rig = RegistryRig()
    private val transactions = TransactionTemplate(rig.bed.transactionManager)
    private val rows = SignInRows(rig)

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
    fun `a verified address reaches the owner of the proof and nobody else`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val address = "somebody@example.test"
        listOf(address, null).forEach { told ->
            val answers = mutableListOf<Any>()
            val logged =
                loggedDuring {
                    val newcomer = world.newcomer(Reached.SESSION, answer = { signsIn(world.issuer, "newcomer", email = told) })
                    val spent =
                        desk.committed {
                            world.replicaA.issuer.proofVerifier
                                .consumeEvidence(requireNotNull(newcomer.session))
                        }
                    val signIn = desk.completed(session, code = world.upstream.signsIn(world.issuer, LinkSignInDesk.SECOND, email = told))
                    val linked = desk.committed { desk.complete(signIn) }
                    listOf(spent, linked).map { it.shouldBeInstanceOf<SignInProofVerdict.Verified>().proof.identity }.let { identities ->
                        identities.map { it.verifiedEmail } shouldBe listOf(told, told)
                        identities.map { it.subject } shouldBe listOf("newcomer", LinkSignInDesk.SECOND)
                    }
                    answers += listOf(newcomer.opened, spent, linked)
                }
            (logged + answers.map { it.toString() }).forEach { it shouldNotContain address }
        }
    }

    // ---- the end of evidence -----------------------------------------------------------------------------------------

    @Test
    fun `evidence of a newcomer ends with the earliest thing it rests on`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val stale = world.begin()
        val refused =
            reasonsDuring {
                world.callback(stale, world.newcomerAt(now.minusSeconds(301))) shouldBe
                    atReturn(world, OauthError.ACCESS_DENIED, BusinessPeopleWorld.STATE)
            }
        refused shouldBe listOf("evidence_expired")
        listOf(world.count("oauth_sign_in_proofs"), world.count("oauth_codes")) shouldBe listOf(0, 0)

        fun endOf(
            answer: String,
            before: (Browser) -> Unit = {},
        ): Pair<Browser, Instant> {
            val browser = world.begin().also(before)
            world.callback(browser, answer).shouldBeInstanceOf<AuthorizeOutcome.Code>()
            return browser to rows.proof(rows.proofsOf(browser).single()).expiresAt
        }
        endOf(world.newcomerAt(now.minusSeconds(240))).second shouldBe now.minusSeconds(240).plusSeconds(300)
        endOf(world.newcomerAt(now, end = now.plusSeconds(120))).second shouldBe now.plusSeconds(120)
        val (browser, end) = endOf(world.newcomerAt(now)) { rows.endAttemptIn(it, 90) }
        end shouldBe rows.attempt(browser).expiresAt
    }

    @Test
    fun `evidence whose stored end passed is refused at every entry that opens it`() {
        everyEntryRefuses { rows.passStoredEnds(it.browser, it.proofId) }
    }

    @Test
    fun `evidence whose sealed end passed is refused at every entry, whatever its row says`() {
        everyEntryRefuses { newcomer -> rows.reseal(newcomer.proofId) { it.copy(authenticatedAt = Instant.now().minusSeconds(301)) } }
        everyEntryRefuses { newcomer -> rows.reseal(newcomer.proofId) { it.copy(assertionExpiresAt = Instant.now()) } }
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val (other, sibling) = List(2) { desk.completed(session) }
        val (stale, fresh) = listOf(other, sibling).map(desk::issued)
        val proofId = rows.proofsOf(other.browser).single()
        rows.reseal(proofId) { it.copy(authenticatedAt = Instant.now().minusSeconds(301)) }
        val before = rows.proof(proofId)
        desk.committed { desk.consume(stale, other) } shouldBe SignInProofVerdict.Denied("proof_not_usable")
        rows.proof(proofId) shouldBe before
        desk.committed { desk.consume(fresh, sibling) }.shouldBeInstanceOf<SignInProofVerdict.Verified>()
    }

    private fun everyEntryRefuses(end: (Newcomer) -> Unit) {
        Reached.entries.forEach { reached ->
            withClue(reached) {
                val world = BusinessPeopleWorld(rig, onboarding = true)
                val sibling = world.newcomer(reached)
                val other = world.newcomer(reached)
                rows.proof(other.proofId).state shouldBe "ISSUED"
                world.unspent(reached) shouldBe 2
                end(other)
                val evidence = rows.proof(other.proofId)
                val before = openedSignIns(world)
                world.enter(other) shouldBe if (reached == Reached.SESSION) "proof_not_usable" else "evidence_not_usable"
                rows.proof(other.proofId) shouldBe evidence
                openedSignIns(world) shouldBe before
                withClue("a refused open spends its grant, a refused exchange leaves its code") {
                    world.unspent(reached) shouldBe if (reached == Reached.OPENING) 1 else 2
                }
                world.enter(sibling) shouldBe null
            }
        }
    }

    @Test
    fun `a link proof ends no later than the authentication, the token and the intent`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)

        fun endOf(
            intentEnds: Instant,
            at: Instant,
            tokenEnds: Instant,
        ): Instant {
            val code = world.upstream.signsIn(world.issuer, LinkSignInDesk.SECOND, at = at, end = tokenEnds)
            val signIn = desk.completed(session, desk.intend(session, expiresAt = intentEnds), code)
            val issued = desk.committed { desk.issue(signIn) }.shouldBeInstanceOf<SignInProofIssue.Issued>().proof
            return issued.expiresAt.also { rows.proof(issued.proofId).expiresAt shouldBe it }
        }
        val late = now.plusSeconds(600)
        endOf(late, at = now.minusSeconds(200), tokenEnds = late) shouldBe now.plusSeconds(100)
        endOf(late, at = now, tokenEnds = now.plusSeconds(150)) shouldBe now.plusSeconds(150)
        endOf(now.plusSeconds(80), at = now, tokenEnds = late) shouldBe now.plusSeconds(80)
        val old = desk.completed(session, code = world.upstream.signsIn(world.issuer, LinkSignInDesk.SECOND, at = now.minusSeconds(301)))
        desk.committed { desk.issue(old) } shouldBe SignInProofIssue.Denied("evidence_expired")
        rows.attempt(old.browser).holdsRecord shouldBe true
    }

    @Test
    fun `a linked person who authenticated long ago signs in as before`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val old = world.upstream.signsIn(world.issuer, person.subject, at = Instant.now().minusSeconds(7200), end = Instant.now())
        val browser = world.begin()
        val code = world.callback(browser, old).shouldBeInstanceOf<AuthorizeOutcome.Code>().code
        val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        world
            .verify(
                world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>(),
            ).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        withClue("its record stays on the attempt until something is proven with it") {
            rows.attempt(browser).holdsRecord shouldBe true
        }
    }

    // ---- one sealed copy ---------------------------------------------------------------------------------------------

    @Test
    fun `what a callback verified is sealed in one place and gone when it was used`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val desk = LinkSignInDesk(world)
        val newcomer = world.newcomer(Reached.SESSION)
        copies(newcomer) shouldBe listOf(false, true, "ISSUED")
        world.enter(newcomer) shouldBe null
        copies(newcomer) shouldBe listOf(false, false, "CONSUMED")
        rows.attempt(newcomer.browser).keyVersion shouldBe null
        val signIn = desk.completed(desk.session(world.member()))
        rows.attempt(signIn.browser).holdsRecord shouldBe true
        desk.rolledBack { desk.complete(signIn).shouldBeInstanceOf<SignInProofVerdict.Verified>() }
        withClue("a rolled-back completion gives the record back") { rows.attempt(signIn.browser).holdsRecord shouldBe true }
        world.intents.write(signIn.intent)
        desk.committed { desk.complete(signIn) }.shouldBeInstanceOf<SignInProofVerdict.Verified>()
        rows.attempt(signIn.browser).holdsRecord shouldBe false
        rows.proof(rows.proofsOf(signIn.browser).single()).holdsEvidence shouldBe false
    }

    @Test
    fun `a newcomer's session that another sign-in replaces takes its unspent evidence with it`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val newcomer = world.newcomer(Reached.SESSION)
        val held = requireNotNull(newcomer.opened).let { mapOf(it.clientId to it.locator) }
        world.open(world.opening(world.member()), held = held).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        copies(newcomer) shouldBe CLOSED
    }

    @Test
    fun `a client that is disabled takes the unspent evidence of its own sessions with it`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val other = world.entries.pair("other").let { SignInApp(it.client.id, it.origin, it.redirect) }
        val newcomer = world.newcomer(Reached.SESSION)
        val beside = world.newcomer(Reached.SESSION, at = other)
        world.entries.updateClient(world.app.clientId) { ClientUpdateCmd(expectedRevision = it, state = "DISABLED") }
        copies(newcomer) shouldBe CLOSED
        withClue("another client's newcomer goes on") { world.enter(beside) shouldBe null }
    }

    @Test
    fun `a restore ends every session with its unspent evidence and touches no other evidence`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val newcomer = world.newcomer(Reached.SESSION)
        val unopened = world.newcomer(Reached.CODE)
        val used = world.newcomer(Reached.SESSION).also { world.enter(it) shouldBe null }
        val before = rows.proof(used.proofId)
        world.biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "drill"), world.entries.admin)
        copies(newcomer) shouldBe CLOSED
        copies(unopened) shouldBe listOf(false, true, "ISSUED")
        rows.proof(used.proofId) shouldBe before
    }

    /** Whether the attempt and the proof hold what the callback verified, and the proof's state, while the attempt's end is ahead. */
    private fun copies(newcomer: Newcomer): List<Any> {
        val attempt = rows.attempt(newcomer.browser)
        attempt.expiresAt.isAfter(Instant.now()) shouldBe true
        return rows.proof(newcomer.proofId).let { listOf(attempt.holdsRecord, it.holdsEvidence, it.state) }
    }

    @Test
    fun `the stored rows refuse every other shape by name`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val desk = LinkSignInDesk(world)
        val ordinary = rows.attempt(world.begin()).id
        val signIn = desk.begun(desk.session(world.member()))
        val link = rows.attempt(signIn.browser).id
        val newcomer = world.newcomer(Reached.CODE)
        val proof = newcomer.proofId
        val consumed = rows.attempt(newcomer.browser).id
        val intent = mapOf("link_intent_id" to UUID.randomUUID().toString())
        val challenge = "c".repeat(LOCATOR)
        val instant = Instant.now().toString()
        val attempts =
            listOf(
                Triple(ordinary, mapOf("code_challenge" to null), "challenge"),
                Triple(ordinary, mapOf("code_challenge" to "short"), "challenge"),
                Triple(link, intent + ("code_challenge" to challenge), "challenge"),
                Triple(link, mapOf("link_intent_id" to null), "link"),
                Triple(link, intent + ("link_principal_id" to null), "link"),
                Triple(link, intent + ("link_session_id" to null), "link"),
                Triple(link, intent + ("link_session_revision" to null), "link"),
                Triple(ordinary, intent, "link"),
                Triple(ordinary, mapOf("purpose" to "other"), "challenge"),
                Triple(ordinary, mapOf("verified_sealed" to "\\x01", "verified_key_version" to 1), "verified"),
                Triple(consumed, mapOf("verified_sealed" to "\\x01"), "verified"),
                Triple(consumed, mapOf("verified_key_version" to 1), "verified"),
            )
        attempts.forEach { (id, changes, check) ->
            withClue("$check $changes") { rows.refusedCopy("oauth_attempts", id, changes) shouldBe "chk_business_oauth_attempts_$check" }
        }
        val evidence = "chk_business_oauth_sign_in_proofs_evidence"
        rows.refusedCopy("oauth_sign_in_proofs", proof, mapOf("evidence_sealed" to null)) shouldBe evidence
        listOf("CONSUMED", "CLOSED").forEach {
            rows.refusedCopy("oauth_sign_in_proofs", proof, mapOf("state" to it, "consumed_at" to instant)) shouldBe evidence
        }
        withClue("the same copies are taken when their shape is whole") {
            rows.refusedCopy("oauth_attempts", ordinary, mapOf("code_challenge" to challenge)) shouldBe null
            rows.refusedCopy("oauth_attempts", link, intent) shouldBe null
            rows.refusedCopy("oauth_attempts", consumed, mapOf("verified_sealed" to "\\x01", "verified_key_version" to 1)) shouldBe null
            rows.refusedCopy("oauth_sign_in_proofs", proof, emptyMap()) shouldBe null
        }
    }

    // ---- newcomers ---------------------------------------------------------------------------------------------------

    /** How far an unlinked person's sign-in came. Each is the input of the next entry that opens their evidence. */
    private enum class Reached { CODE, OPENING, SESSION }

    private class Newcomer(
        val reached: Reached,
        val browser: Browser,
        val proofId: UUID,
        val at: SignInApp,
        /** The unredeemed code, or the live opening grant. */
        val credential: String,
        val opened: BusinessOpenOutcome.Opened?,
        val session: VerifiedBusinessSession?,
    )

    private fun BusinessPeopleWorld.newcomerAt(
        authenticated: Instant,
        end: Instant = Instant.now().plusSeconds(3600),
    ): String = upstream.signsIn(issuer, "newcomer", at = authenticated, end = end)

    private fun BusinessPeopleWorld.newcomer(
        reached: Reached,
        at: SignInApp = app,
        answer: ScriptedUpstream.() -> String = { signsIn(issuer, "newcomer-${UUID.randomUUID()}") },
    ): Newcomer {
        val browser = begin(at)
        val code = callback(browser, upstream.answer()).shouldBeInstanceOf<AuthorizeOutcome.Code>().code
        val opening =
            if (reached == Reached.CODE) null else exchange(codeRequest(code, at)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        val opened =
            opening?.takeIf { reached == Reached.SESSION }?.let {
                open(it, origin = requireNotNull(at.origin)).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
            }
        val session = opened?.let { verify(it, origin = at.origin).shouldBeInstanceOf<BrowserSessionVerdict.Restricted>().session }
        return Newcomer(reached, browser, rows.proofsOf(browser).single(), at, opening ?: code, opened, session)
    }

    /** Takes [newcomer] through the next entry; null when it let them in, otherwise the reason it did not. */
    private fun BusinessPeopleWorld.enter(newcomer: Newcomer): String? {
        if (newcomer.reached == Reached.SESSION) {
            val session = requireNotNull(newcomer.session)
            val verdict = transactions.execute { replicaB.issuer.proofVerifier.consumeEvidence(session) }
            return (verdict as? SignInProofVerdict.Denied)?.reason.also {
                if (it ==
                    null
                ) {
                    verdict.shouldBeInstanceOf<SignInProofVerdict.Verified>()
                }
            }
        }
        var entered = false
        val reasons =
            reasonsDuring {
                entered =
                    if (newcomer.reached == Reached.CODE) {
                        exchange(codeRequest(newcomer.credential, newcomer.at)) is TokenOutcome.Issued
                    } else {
                        open(newcomer.credential, origin = requireNotNull(newcomer.at.origin)) is BusinessOpenOutcome.Opened
                    }
            }
        return if (entered) null else reasons.single()
    }

    /** The unspent inputs of the entry [reached] leads to. */
    private fun BusinessPeopleWorld.unspent(reached: Reached): Long =
        when (reached) {
            Reached.CODE -> count("oauth_codes", "consumed_at IS NULL")
            Reached.OPENING -> count("opening_grants", "consumed_at IS NULL")
            Reached.SESSION -> signInSessions("state = 'UNBOUND'")
        }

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

    private fun evidence(): String =
        rig.bed.migrator
            .queryForList("SELECT to_jsonb(p) - 'evidence_sealed' FROM business_auth.oauth_sign_in_proofs p", String::class.java)
            .joinToString()

    private companion object {
        /** What an ended session leaves of its newcomer. */
        val CLOSED = listOf(false, false, "CLOSED")

        /** The length of an opaque value and of a challenge. */
        const val LOCATOR = 43
    }
}
