package co.datapipelines.application.oauth

import co.datapipelines.application.business.SampleWrite
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.ProtocolSessionRow
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.VerifiedBusinessSession
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** A browser that already holds a session never gets a second one beside it (#1239 §A.2, step 3). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSessionReplacementIntegrationTest {
    private val rig = RegistryRig()
    private val rows = SignInRows(rig)

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `an earlier session with nothing outstanding ends before the new one opens`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.session(person)
        val second = world.open(world.opening(person), held = first.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        world.verify(second).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        world.signInSessions("state = 'REVOKED'") shouldBe 1
        withClue("another person's sign-in in this browser replaces it too, and never continues it") {
            val other = world.member()
            val third = world.open(world.opening(other), held = second.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
            third.selected?.principalId shouldBe other.principalId
            world.verify(second).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        }
        withClue("a cookie of another client, or one nobody knows, replaces nothing") {
            val live = world.session(person)
            world.open(world.opening(person), held = mapOf(UUID.randomUUID() to live.locator, world.app.clientId to "u".repeat(43)))
            world.verify(live).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        }
    }

    @Test
    fun `a write still in flight withholds the new session, and only its own browser may watch it settle`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.session(person)
        val session = world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        world.admit(session).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val browser = world.begin()
        val opening = world.opening(person, browser)
        val conflict =
            world
                .open(
                    opening,
                    held = first.held(),
                    attempt = browser.attempt,
                ).shouldBeInstanceOf<BusinessOpenOutcome.Conflict>()
        withClue("the opening credential is spent and nothing opened") {
            world.open(opening) shouldBe BusinessOpenOutcome.Refused
            world.signInSessions() shouldBe 1
            world.signInSessions("state = 'PENDING_TRANSITION'") shouldBe 1
        }
        world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Restricted>()
        val transition = UUID.fromString(conflict.statusUrl.shouldNotBeNull().substringAfterLast('/'))
        val proof = conflict.statusProof.shouldNotBeNull()
        val proofs = world.replicaA.issuer.proofVerifier
        val own = world.binding(browser)
        repeat(2) {
            val read = proofs.readStatus(proof, transition, own).shouldBeInstanceOf<SignInProofVerdict.Verified>().proof
            read.purpose shouldBe SignInProofPurpose.TRANSITION_STATUS
            read.principalId shouldBe person.principalId
        }
        proofs.readStatus(proof, UUID.randomUUID(), own) shouldBe SignInProofVerdict.Denied("another_transition")
        proofs.readStatus(proof, transition, world.binding(world.begin())) shouldBe SignInProofVerdict.Denied("proof_binding_mismatch")
        withClue("the same end is asked for again, never a second one") {
            val again = world.open(world.opening(person), held = first.held()).shouldBeInstanceOf<BusinessOpenOutcome.Conflict>()
            again.statusUrl shouldBe null
            again.statusProof shouldBe null
            rig.count("public.write_transitions", "action = '${TransitionAction.LOGOUT.wire}'") shouldBe 1
        }
        withClue("somebody else in this browser learns nothing of it") {
            val theirs = world.begin()
            val other = world.opening(world.member(), theirs)
            val refused =
                world
                    .open(
                        other,
                        held = first.held(),
                        attempt = theirs.attempt,
                    ).shouldBeInstanceOf<BusinessOpenOutcome.Conflict>()
            refused.statusUrl shouldBe null
        }
        world.settleWrites()
        world.open(world.opening(person), held = first.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
    }

    @Test
    fun `a watched end is offered only to its own sign-in, through its own link and while that is recent`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.withWrite(person)
        val second = world.link(person.principalId, "second-link")
        val authenticated = Instant.now().minusSeconds(100).truncatedTo(ChronoUnit.SECONDS)
        val own = world.replace(first, person.subject, authenticated)
        val proofId = rows.proofsOf(own.browser).single()
        withClue("the offer ends with the authentication it rests on, and took the record of its sign-in") {
            rows.proof(proofId).let { listOf(it.state, it.holdsEvidence, it.expiresAt) } shouldBe
                listOf("ISSUED", true, authenticated.plusSeconds(300))
            rows.attempt(own.browser).holdsRecord shouldBe false
        }
        val transition = own.transition()
        world.read(own, transition).shouldBeInstanceOf<SignInProofVerdict.Verified>().proof.identityLinkId shouldBe person.linkId
        world.read(own, UUID.randomUUID()) shouldBe SignInProofVerdict.Denied("another_transition")

        fun withheldWithoutAnOffer(
            subject: String,
            at: Instant,
        ) {
            val proofs = world.count("oauth_sign_in_proofs")
            val sessions = world.signInSessions()
            val withheld = world.replace(first, subject, at)
            listOf(withheld.conflict.statusUrl, withheld.conflict.statusProof) shouldBe listOf(null, null)
            reasonsDuring { world.open(withheld.opening) shouldBe BusinessOpenOutcome.Refused } shouldBe listOf("opening_not_usable")
            listOf(world.count("oauth_sign_in_proofs"), world.signInSessions()) shouldBe listOf(proofs, sessions)
            rows.attempt(withheld.browser).holdsRecord shouldBe true
        }
        withClue("the person authenticated too long ago") { withheldWithoutAnOffer(person.subject, Instant.now().minusSeconds(301)) }
        withClue("another live link of the same person") {
            second shouldNotBe person.linkId
            withheldWithoutAnOffer("second-link", Instant.now())
        }
        world.signInSessions("state = 'PENDING_TRANSITION'") shouldBe 1
        withClue("an offer whose sealed identity grew old is over, whatever its row says") {
            val stale = world.replace(first, person.subject)
            rows.reseal(rows.proofsOf(stale.browser).single()) { it.copy(authenticatedAt = Instant.now().minusSeconds(301)) }
            world.read(stale, transition) shouldBe SignInProofVerdict.Denied("proof_not_usable")
        }
        withClue("the end settled between its record and the offer") {
            world.afterLogout = world::settleWrites
            withheldWithoutAnOffer(person.subject, Instant.now())
            world.afterLogout = {}
        }
        withClue("an offer made while the end was open is readable after it settled") {
            rig.count("public.write_transitions", "action = '${TransitionAction.LOGOUT.wire}' AND state = 'pending'") shouldBe 0
            world.read(own, transition).shouldBeInstanceOf<SignInProofVerdict.Verified>()
            rows.proof(proofId).state shouldBe "ISSUED"
        }
    }

    @Test
    fun `a session acted through belongs to the one who acts`() {
        val subject = UUID.randomUUID()
        val actor = UUID.randomUUID()
        val link = UUID.randomUUID()
        val own = sessionRow(subject, actor = null, link)
        val acting = sessionRow(subject, actor, link)
        own.isInitiatedBy(subject, link) shouldBe true
        own.isInitiatedBy(actor, link) shouldBe false
        acting.isInitiatedBy(actor, link) shouldBe true
        acting.isInitiatedBy(subject, link) shouldBe false
        acting.isInitiatedBy(actor, UUID.randomUUID()) shouldBe false
        sessionRow(subject, actor = null, link = null).isInitiatedBy(subject, link) shouldBe false
    }

    private fun sessionRow(
        subject: UUID,
        actor: UUID?,
        link: UUID?,
    ) = ProtocolSessionRow(
        sid = UUID.randomUUID(),
        clientId = UUID.randomUUID(),
        state = if (actor == null) "ACTIVE" else "ACTING",
        subjectPrincipalId = subject,
        actorPrincipalId = actor,
        selectedAssignmentId = UUID.randomUUID(),
        origin = null,
        entryId = UUID.randomUUID(),
        identityLinkId = link,
        evidenceProofId = null,
        pinsJson = "{}",
        sessionRevision = 1,
        contextRevision = 1,
        restoreEpoch = 1,
        createdAt = Instant.EPOCH,
        expiresAt = Instant.EPOCH,
    )

    /** One replacing sign-in that the write in flight withheld. */
    private class Withheld(
        val browser: Browser,
        val opening: String,
        val conflict: BusinessOpenOutcome.Conflict,
    ) {
        fun transition(): UUID = UUID.fromString(conflict.statusUrl.shouldNotBeNull().substringAfterLast('/'))
    }

    /** A session of [person] with one write in flight. */
    private fun BusinessPeopleWorld.withWrite(person: LinkedPerson): BusinessOpenOutcome.Opened =
        session(person).also {
            admit(verify(it).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }

    /** Signs [subject] in, authenticated [at] that time, over the browser's session [earlier]. */
    private fun BusinessPeopleWorld.replace(
        earlier: BusinessOpenOutcome.Opened,
        subject: String,
        at: Instant = Instant.now(),
    ): Withheld {
        val browser = begin()
        val code = callback(browser, upstream.signsIn(issuer, subject, at = at)).shouldBeInstanceOf<AuthorizeOutcome.Code>().code
        val opening = exchange(codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        val withheld = open(opening, held = earlier.held(), attempt = browser.attempt)
        return Withheld(browser, opening, withheld.shouldBeInstanceOf<BusinessOpenOutcome.Conflict>())
    }

    private fun BusinessPeopleWorld.read(
        withheld: Withheld,
        transition: UUID,
    ): SignInProofVerdict =
        replicaA.issuer.proofVerifier.readStatus(withheld.conflict.statusProof.shouldNotBeNull(), transition, binding(withheld.browser))

    private fun BusinessOpenOutcome.Opened.held(): Map<UUID, String> = mapOf(clientId to locator)

    private fun BusinessPeopleWorld.binding(browser: Browser) =
        SignInProofBinding(RegistrySide.BUSINESS, app.clientId, requireNotNull(app.origin), browser.attempt)

    private fun BusinessPeopleWorld.admit(session: VerifiedBusinessSession): WriteAdmissionOutcome {
        val selected = requireNotNull(session.selection)
        val write =
            SampleWrite(
                subject = selected.principalId,
                clientId = session.clientId,
                assignmentId = selected.assignmentId,
                roleId = selected.roleId,
                sid = session.sid,
                audience = EntryWorld.AUDIENCE,
            )
        return rig.bed.admit(write.command(rig.bed, biz.now()))
    }
}
