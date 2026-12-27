package co.datapipelines.application.oauth

import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.UpstreamVerdict
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.LinkBegin
import co.datapipelines.authorization.LinkIntentReader
import co.datapipelines.authorization.LinkIntentReading
import co.datapipelines.authorization.LinkProofSubject
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofIssue
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofVerdict
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** A signed-in person proves a second identity by a sign-in of its own, which opens nothing (#1239 §A.3). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LinkBusinessSignInEvidenceIntegrationTest {
    private val rig = RegistryRig()
    private val biz get() = rig.biz
    private val rows = SignInRows(rig)

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `a link sign-in proves the identity its own callback verified, once and with its owner's transaction`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val before = openedSignIns(world)
        val signIn = desk.begun(session)
        val authenticated = Instant.now().minusSeconds(40)
        val answer = world.upstream.signsIn(world.issuer, LinkSignInDesk.SECOND, at = authenticated)
        desk.callback(signIn, answer).shouldBeInstanceOf<AuthorizeOutcome.LinkCompleted>().run { redirectUri to state } shouldBe
            (world.app.redirect to LinkSignInDesk.STATE)
        withClue("a link sign-in opens nothing and has no challenge of its own") {
            openedSignIns(world) shouldBe before
            rows.attempt(signIn.browser).let { listOf(it.state, it.challenge, it.holdsRecord) } shouldBe listOf("CONSUMED", null, true)
        }
        val proofs = world.replicaB.issuer.proofVerifier

        fun completion(replica: BusinessIssuerReplica): String {
            val value =
                desk
                    .issue(signIn, replica)
                    .shouldBeInstanceOf<SignInProofIssue.Issued>()
                    .proof.value
            rows.attempt(signIn.browser).holdsRecord shouldBe true
            val proof = desk.consume(value, signIn, replica).shouldBeInstanceOf<SignInProofVerdict.Verified>().proof
            proof.identity.let { listOf(it.issuer, it.subject, it.authenticatedAt) } shouldBe
                listOf(world.issuer, LinkSignInDesk.SECOND, authenticated.truncatedTo(ChronoUnit.SECONDS))
            proof.link shouldBe LinkProofSubject(signIn.intent.principalId, signIn.intent.intentId, session.sid, session.sessionRevision)
            return value
        }
        desk.rolledBack { completion(world.replicaB) }
        withClue("the rolled-back completion left the record where it was and nothing else") {
            world.count("oauth_sign_in_proofs") shouldBe 0
            rows.attempt(signIn.browser).holdsRecord shouldBe true
        }
        val value = desk.committed { completion(world.replicaA) }
        rows.proof(rows.proofsOf(signIn.browser).single()).let { listOf(it.state, it.holdsEvidence) } shouldBe listOf("CONSUMED", false)
        rows.attempt(signIn.browser).let { listOf(it.holdsRecord, it.keyVersion) } shouldBe listOf(false, null)
        val again = SignInProofIssue.Denied("proof_already_issued")
        desk.committed { desk.issue(signIn) } shouldBe again
        world.intents.spend(signIn.intent.intentId) shouldBe true
        desk.committed { desk.issue(signIn, world.replicaB) } shouldBe again
        desk.committed { desk.consume(value, signIn) } shouldBe SignInProofVerdict.Denied("proof_not_usable")
        world.count("oauth_sign_in_proofs") shouldBe 1
        shouldThrow<IllegalStateException> { desk.issue(signIn) }
        shouldThrow<IllegalStateException> {
            proofs.consume(value, SignInProofPurpose.IDENTITY_LINK, desk.binding(signIn.browser))
        }
    }

    @Test
    fun `a link proof is one purpose, client, origin and browser`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val signIn = desk.completed(desk.session(world.member()))
        val stranger = world.begin()
        val issuer = world.replicaA.issuer.proofIssuer
        val intent = signIn.intent.intentId
        val own = desk.binding(signIn.browser)
        val elsewhere =
            listOf(
                desk.binding(Browser("u".repeat(LOCATOR), "")) to "attempt_unknown",
                SignInProofBinding(RegistrySide.BUSINESS, UUID.randomUUID(), own.origin, own.browser) to "attempt_binding_mismatch",
                SignInProofBinding(RegistrySide.BUSINESS, own.clientId, EVIL, own.browser) to "attempt_binding_mismatch",
                SignInProofBinding(RegistrySide.SYSTEM, own.clientId, own.origin, own.browser) to "attempt_binding_mismatch",
                desk.binding(stranger) to "attempt_purpose_mismatch",
            )
        elsewhere.forEach { (binding, reason) ->
            withClue(reason) {
                desk.committed { issuer.issue(signIn.session, intent, binding) } shouldBe SignInProofIssue.Denied(reason)
            }
        }
        world.count("oauth_sign_in_proofs") shouldBe 0
        val proof = desk.issued(signIn)
        val proofs = world.replicaB.issuer.proofVerifier
        val refused =
            listOf(
                Triple(SignInProofPurpose.MANAGED_ONBOARDING, own, "proof_not_usable"),
                Triple(SignInProofPurpose.TRANSITION_STATUS, own, "status_proof_is_read_only"),
                Triple(SignInProofPurpose.IDENTITY_LINK, desk.binding(stranger), "proof_binding_mismatch"),
            ) +
                elsewhere.subList(1, FOREIGN).map { Triple(SignInProofPurpose.IDENTITY_LINK, it.first, "proof_binding_mismatch") }
        refused.forEach { (purpose, binding, reason) ->
            withClue("$purpose $binding") {
                desk.committed { proofs.consume(proof, purpose, binding) } shouldBe SignInProofVerdict.Denied(reason)
            }
        }
        desk.committed { desk.consume(proof, signIn) }.shouldBeInstanceOf<SignInProofVerdict.Verified>()
        desk.committed { desk.consume(proof, signIn) } shouldBe SignInProofVerdict.Denied("proof_not_usable")
    }

    @Test
    fun `an ordinary sign-in is never a link sign-in`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val person = world.member()
        val session = desk.session(person)
        val browser = world.begin()
        val code = world.code(person, browser = browser)
        desk.committed { desk.issue(LinkSignIn(session, desk.intend(session), browser)) } shouldBe
            SignInProofIssue.Denied("attempt_purpose_mismatch")
        world.count("oauth_sign_in_proofs") shouldBe 0
        world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>()
    }

    @Test
    fun `a link sign-in begins only at the client, return and provider of its intent`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val contacted = world.upstream.starts.get()
        val attempts = world.count("oauth_attempts")
        val mismatched =
            listOf(
                desk.intend(session) { copy(principalId = UUID.randomUUID()) },
                desk.intend(session) { copy(sessionId = UUID.randomUUID()) },
                desk.intend(session) { copy(sessionRevision = sessionRevision + 1) },
                desk.intend(session) { copy(clientId = UUID.randomUUID()) },
                desk.intend(session) { copy(origin = EVIL) },
            )
        mismatched.forEach { desk.begin(session, it.intentId) shouldBe LinkBegin.Denied("link_intent_mismatch") }
        val live = desk.intend(session)
        desk.begin(session, live.intentId, redirect = "$EVIL/cb") shouldBe LinkBegin.Denied("redirect_not_registered")
        desk.begin(session.copy(origin = null), live.intentId) shouldBe LinkBegin.Denied("link_intent_mismatch")
        desk
            .begin(session, desk.intend(session) { copy(providerId = UUID.randomUUID()) }.intentId)
            .shouldBeInstanceOf<LinkBegin.Denied>()
        val ended = desk.intend(session, expiresAt = Instant.now().minusMillis(1))
        desk.begin(session, ended.intentId) shouldBe LinkBegin.Denied("link_intent_denied")
        world.count("oauth_attempts") shouldBe attempts
        world.upstream.starts.get() shouldBe contacted
        shouldThrow<IllegalStateException> { desk.committed { desk.begin(session, live.intentId) } }
        desk.begun(session, live)
    }

    @Test
    fun `a link sign-in needs the very session it was asked for, still the person's own and active`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val person = world.member()
        val session = desk.session(person)
        val second = desk.session(person)
        val acting = session.copy(state = BusinessSessionState.ACTING, actorPrincipalId = UUID.randomUUID())
        val intent = desk.intend(session).intentId
        desk.begin(second, intent) shouldBe LinkBegin.Denied("link_intent_mismatch")
        desk.begin(acting, intent) shouldBe LinkBegin.Denied("session_not_linkable")
        val signIn = desk.completed(session)
        desk.committed { desk.issue(signIn, session = second) } shouldBe SignInProofIssue.Denied("link_subject_mismatch")
        desk.committed { desk.issue(signIn, session = acting) } shouldBe SignInProofIssue.Denied("session_not_linkable")
        MOVED.forEach { (what, change) ->
            withClue(what) {
                val (update, reason) = change
                val own = desk.session(person)
                val waiting = desk.begun(own)
                val ready = desk.completed(own)
                val primary = JdbcTemplate(rig.bed.dataSource)
                desk.rolledBack {
                    val value =
                        desk
                            .issue(ready)
                            .shouldBeInstanceOf<SignInProofIssue.Issued>()
                            .proof.value
                    primary.update(update, own.sid) shouldBe 1
                    desk.consume(value, ready) shouldBe SignInProofVerdict.Denied(reason)
                }
                rig.bed.migrator.update(update, own.sid) shouldBe 1
                desk.begin(own, desk.intend(own).intentId) shouldBe LinkBegin.Denied(reason)
                val exchanged = world.upstream.exchanges.get()
                desk.callback(waiting) shouldBe atReturn(world, OauthError.ACCESS_DENIED)
                world.upstream.exchanges.get() shouldBe exchanged
                rows.attempt(waiting.browser).state shouldBe "REFUSED"
                desk.committed { desk.issue(ready) } shouldBe SignInProofIssue.Denied(reason)
            }
        }
        world.count("oauth_sign_in_proofs") shouldBe 0
    }

    @Test
    fun `without the intent of its owner no link sign-in starts, completes or is spent`() {
        val closed = BusinessPeopleWorld(rig, linkIntents = LinkIntentReader.NONE)
        LinkSignInDesk(closed).let { desk ->
            val session = desk.session(closed.member())
            val before = listOf(closed.count("oauth_attempts"), closed.upstream.starts.get())
            desk.begin(session, desk.intend(session).intentId) shouldBe LinkBegin.Denied("link_intent_denied")
            listOf(closed.count("oauth_attempts"), closed.upstream.starts.get()) shouldBe before
        }
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        withClue("a reader that answers for another intent answers for none") {
            val asked = desk.intend(session)
            world.intents.answer =
                { reading -> (reading as LinkIntentReading.Live).run { copy(intent.copy(intentId = UUID.randomUUID())) } }
            desk.begin(session, asked.intentId) shouldBe LinkBegin.Denied("link_intent_denied")
            world.intents.answer = { it }
        }
        val unproven = desk.completed(session)
        world.intents.spend(unproven.intent.intentId)
        desk.committed { desk.issue(unproven) } shouldBe SignInProofIssue.Denied("link_intent_denied")
        world.count("oauth_sign_in_proofs") shouldBe 0
        rows.attempt(unproven.browser).holdsRecord shouldBe true
        val proven = desk.completed(session)
        val value = desk.issued(proven)
        world.intents.spend(proven.intent.intentId)
        desk.committed { desk.consume(value, proven) } shouldBe SignInProofVerdict.Denied("link_intent_denied")
        rows.proof(rows.proofsOf(proven.browser).single()).state shouldBe "ISSUED"
    }

    @Test
    fun `an intent nobody can read now decides nothing, and the same step works when it can`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val intent = desk.intend(session)
        val reason = "link_intent_unavailable"

        fun <T> outage(step: () -> T): T {
            world.intents.answer = { LinkIntentReading.Unavailable("owner_unreachable") }
            return step().also { world.intents.answer = { it } }
        }
        val before = listOf(world.count("oauth_attempts"), world.upstream.starts.get())
        outage { desk.begin(session, intent.intentId) } shouldBe LinkBegin.Unavailable(reason)
        listOf(world.count("oauth_attempts"), world.upstream.starts.get()) shouldBe before
        val signIn = desk.begun(session, intent)
        val answer = world.upstream.signsIn(world.issuer, LinkSignInDesk.SECOND)
        val exchanged = world.upstream.exchanges.get()
        outage { desk.callback(signIn, answer) } shouldBe atReturn(world, OauthError.TEMPORARILY_UNAVAILABLE)
        listOf(world.upstream.exchanges.get(), rows.attempt(signIn.browser).state) shouldBe listOf(exchanged, "PENDING")
        desk.callback(signIn, answer).shouldBeInstanceOf<AuthorizeOutcome.LinkCompleted>()
        outage { desk.committed { desk.issue(signIn) } } shouldBe SignInProofIssue.Unavailable(reason)
        world.count("oauth_sign_in_proofs") shouldBe 0
        val value = desk.issued(signIn)
        outage { desk.committed { desk.consume(value, signIn) } } shouldBe SignInProofVerdict.Unavailable(reason)
        desk.committed { desk.consume(value, signIn) }.shouldBeInstanceOf<SignInProofVerdict.Verified>()
    }

    @Test
    fun `a sign-in whose answer was used but not recorded is over, and a new intent completes`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        world.upstream.onceOnly = true
        val session = desk.session(world.member())
        val lost = desk.begun(session)
        val answer = world.upstream.signsIn(world.issuer, LinkSignInDesk.SECOND)
        val asked = AtomicInteger()
        world.intents.answer = { if (asked.incrementAndGet() == 1) it else LinkIntentReading.Unavailable("owner_unreachable") }
        desk.callback(lost, answer) shouldBe atReturn(world, OauthError.TEMPORARILY_UNAVAILABLE)
        asked.get() shouldBe 2
        world.intents.answer = { it }
        rows.attempt(lost.browser).let { listOf(it.state, it.holdsRecord) } shouldBe listOf("PENDING", false)
        listOf(world.replicaA, world.replicaB).forEach { replica ->
            desk.committed { desk.issue(lost, replica) } shouldBe SignInProofIssue.Denied("attempt_not_completed")
        }
        desk.callback(lost, answer) shouldBe atReturn(world, OauthError.ACCESS_DENIED)
        rows.attempt(lost.browser).state shouldBe "REFUSED"
        desk.committed { desk.issue(lost) } shouldBe SignInProofIssue.Denied("attempt_not_completed")
        desk.begin(session, lost.intent.intentId) shouldBe LinkBegin.Denied("link_intent_in_use")
        val anew = desk.completed(session)
        desk.committed { desk.complete(anew) }.shouldBeInstanceOf<SignInProofVerdict.Verified>()
        withClue("a link check that denies after the exchange ends the attempt without a record") {
            val refused = desk.begun(session)
            asked.set(0)
            world.intents.answer = { if (asked.incrementAndGet() == 1) it else LinkIntentReading.Denied("spent") }
            desk.callback(refused) shouldBe atReturn(world, OauthError.ACCESS_DENIED)
            rows.attempt(refused.browser).let { listOf(it.state, it.holdsRecord) } shouldBe listOf("REFUSED", false)
        }
    }

    @Test
    fun `an intent starts one sign-in and pays one completion, on whichever replica`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val session = desk.session(world.member())
        val replicas = listOf("replica-a" to world.replicaA, "replica-b" to world.replicaB)
        listOf(replicas, replicas.reversed()).forEach { order ->
            val signIn = desk.completed(session)
            desk.begin(session, signIn.intent.intentId, order.last().second) shouldBe LinkBegin.Denied("link_intent_in_use")
            val race =
                RequestLockWatch(rig.bed).queued(
                    "SELECT 1 FROM business_auth.installation FOR UPDATE",
                    order.map { (name, replica) -> name to { desk.committed { desk.complete(signIn, replica) } } },
                )
            race.seen.map { it.name } shouldBe order.map { it.first }
            race.seen
                .map { it.pid }
                .toSet()
                .size shouldBe 2
            race.results.count { it is SignInProofVerdict.Verified } shouldBe 1
            race.results.count { it is SignInProofVerdict.Denied } shouldBe 1
            rows.proof(rows.proofsOf(signIn.browser).single()).state shouldBe "CONSUMED"
            withClue("the owner of the intent saw one completion") { world.intents.spend(signIn.intent.intentId) shouldBe false }
        }
    }

    @Test
    fun `a link sign-in opens nothing with its cookie`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val signIn = desk.completed(desk.session(world.member()))
        val before = openedSignIns(world)
        val opaque = "o".repeat(LOCATOR)
        val reasons =
            reasonsDuring {
                world.open("dpa_open_$opaque", attempt = signIn.browser.attempt) shouldBe BusinessOpenOutcome.Refused
                world.exchange(world.codeRequest("dpa_code_$opaque")) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
            }
        reasons shouldBe listOf("opening_unknown", "code_unknown")
        openedSignIns(world) shouldBe before
        rows.attempt(signIn.browser).holdsRecord shouldBe true
    }

    @Test
    fun `a sign-in that was refused proves nothing`() {
        val world = BusinessPeopleWorld(rig)
        val desk = LinkSignInDesk(world)
        val signIn = desk.begun(desk.session(world.member()))
        desk.committed { desk.issue(signIn) } shouldBe SignInProofIssue.Denied("attempt_not_completed")
        desk.callback(signIn, world.upstream.answers(UpstreamVerdict.Refused("token_nonce_mismatch"))) shouldBe
            atReturn(world, OauthError.ACCESS_DENIED)
        rows.attempt(signIn.browser).state shouldBe "REFUSED"
        desk.committed { desk.issue(signIn) } shouldBe SignInProofIssue.Denied("attempt_not_completed")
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
                val desk = LinkSignInDesk(world)
                val person = world.member()
                val code = world.code(person)
                val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
                val session = desk.verified(world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>())
                val signIn = desk.completed(session)
                val unproven = desk.completed(session)
                val proof = desk.issued(signIn)
                world.end(person, code)
                desk.committed { desk.consume(proof, signIn) }.shouldBeInstanceOf<SignInProofVerdict.Denied>()
                rows.proof(rows.proofsOf(signIn.browser).single()).state shouldBe "ISSUED"
                desk.committed { desk.issue(unproven) }.shouldBeInstanceOf<SignInProofIssue.Denied>()
                rows.proofsOf(unproven.browser) shouldBe emptyList()
            }
        }
    }

    private companion object {
        const val PENDING = "UPDATE business_auth.sessions SET state = 'PENDING_TRANSITION' WHERE entry_id IS NOT NULL"
        const val EVIL = "https://evil.example.test"

        /** The length of an opaque value and of a challenge. */
        const val LOCATOR = 43

        /** The bindings of another client, origin and side. */
        const val FOREIGN = 4

        /** What moves under a link sign-in on primary, and why it stops. */
        val MOVED =
            mapOf(
                "revision" to ("session_revision = session_revision + 1" to "session_mismatch"),
                "choosing" to ("state = 'CHOOSING', selected_assignment_id = NULL" to "session_not_linkable"),
                "no access" to ("state = 'NO_ACCESS', selected_assignment_id = NULL" to "session_not_linkable"),
            ).mapValues { (_, change) -> "UPDATE business_auth.sessions SET ${change.first} WHERE sid = ?" to change.second }
    }
}
