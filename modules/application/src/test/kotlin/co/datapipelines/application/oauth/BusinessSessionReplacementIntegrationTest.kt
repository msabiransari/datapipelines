package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessTestBed
import co.datapipelines.application.business.RecordingDataSource
import co.datapipelines.application.business.SampleWrite
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.FenceRead
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.ProtocolSessionRow
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.VerifiedBusinessSession
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.TimeUnit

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
        world
            .read(own, transition)
            .shouldBeInstanceOf<SignInProofVerdict.Verified>()
            .proof.identityLinkId shouldBe person.linkId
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
    fun `a status proof is read by its own client and origin only, and pays for nothing`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val withheld = world.replace(world.withWrite(person), person.subject)
        val proof = withheld.conflict.statusProof.shouldNotBeNull()
        val own = world.binding(withheld.browser)
        val stored = "id = '${rows.proofsOf(withheld.browser).single()}'"
        val before = rig.text("SELECT to_jsonb(p)::text FROM business_auth.oauth_sign_in_proofs p WHERE $stored")
        val verifier = world.replicaB.issuer.proofVerifier
        mapOf(
            "another client" to SignInProofBinding(own.side, UUID.randomUUID(), own.origin, own.browser),
            "another origin" to SignInProofBinding(own.side, own.clientId, MOVED, own.browser),
        ).forEach { (name, binding) ->
            withClue(name) {
                verifier.readStatus(proof, withheld.transition(), binding) shouldBe SignInProofVerdict.Denied("proof_binding_mismatch")
            }
        }
        val transactions = TransactionTemplate(rig.bed.transactionManager)
        SignInProofPurpose.entries
            .associateWith { if (it == SignInProofPurpose.TRANSITION_STATUS) "status_proof_is_read_only" else "proof_not_usable" }
            .forEach { (purpose, reason) ->
                withClue(purpose.wire) {
                    transactions.execute { verifier.consume(proof, purpose, own) } shouldBe SignInProofVerdict.Denied(reason)
                }
            }
        rig.text("SELECT to_jsonb(p)::text FROM business_auth.oauth_sign_in_proofs p WHERE $stored") shouldBe before
        world.read(withheld, withheld.transition()).shouldBeInstanceOf<SignInProofVerdict.Verified>()
    }

    @Test
    fun `an onboarding session is replaced only while the application is registered where it opens`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val person = world.member()
        val (newcomer, unbound) = world.unbound()
        val proofId = rows.proofsOf(newcomer).single()
        val before = listOf(world.row(unbound), rows.proof(proofId))
        val refused = world.opening(person)
        world.duringEligibility { world.registration.origin = MOVED }
        reasonsDuring { world.open(refused, held = unbound.held()) shouldBe BusinessOpenOutcome.Refused } shouldBe
            listOf("registration_moved")
        world.back()
        listOf(world.row(unbound), rows.proof(proofId)) shouldBe before
        rows.proof(proofId).let { listOf(it.state, it.holdsEvidence) } shouldBe listOf("ISSUED", true)
        world.transitionsOf(unbound) shouldBe 0
        world.spent(refused)
        withClue("the same with the registration where it was") {
            world.open(world.opening(person), held = unbound.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
            rows.proof(proofId).let { listOf(it.state, it.holdsEvidence) } shouldBe listOf("CLOSED", false)
            world.verify(unbound).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        }
    }

    @Test
    fun `a registration that is gone when the earlier logout would be recorded leaves that session alone`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.session(person)
        val before = listOf(world.row(first), world.fence(first))
        val refused = world.opening(person)
        world.duringEligibility { world.registration.origin = MOVED }
        reasonsDuring { world.open(refused, held = first.held()) shouldBe BusinessOpenOutcome.Refused } shouldBe listOf(UNRECORDED)
        world.back()
        listOf(world.row(first), world.fence(first)) shouldBe before
        world.transitionsOf(first) shouldBe 0
        world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        world.spent(refused)
        world.open(world.opening(person), held = first.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.transitionsOf(first) shouldBe 1
    }

    @Test
    fun `a registration that is gone after the logout was recorded releases no offer and opens nothing`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        withClue("the logout waits for a write") {
            val first = world.withWrite(person)
            world.afterLogout = { world.registration.origin = MOVED }
            val withheld = world.replace(first, person.subject)
            world.back()
            withheld.offer() shouldBe listOf(null, null)
            rows.proofsOf(withheld.browser) shouldBe emptyList()
            world.signInSessions("state = 'PENDING_TRANSITION'") shouldBe 1
            world.spent(withheld.opening)
            world
                .replace(first, person.subject)
                .offer()
                .filterNotNull()
                .size shouldBe 2
        }
        withClue("the logout finished at once") {
            val first = world.session(person)
            val sessions = world.signInSessions()
            val refused = world.opening(person)
            world.afterLogout = { world.registration.origin = MOVED }
            reasonsDuring { world.open(refused, held = first.held()) shouldBe BusinessOpenOutcome.Refused } shouldBe
                listOf("registration_moved")
            world.back()
            world.signInSessions() shouldBe sessions
            world.transitionsOf(first) shouldBe 1
            world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
            world.spent(refused)
            world.open(world.opening(person), held = first.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        }
    }

    @Test
    fun `a replacement needs one connection and takes its locks in the one order`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.session(person)
        val busy = world.withWrite(person)
        val (opening, blocked) = List(2) { world.opening(person) }
        val statements =
            withOneConnection {
                world.open(opening, held = first.held()).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
                rig.bed.dataSource.record {
                    world.open(blocked, held = busy.held()).shouldBeInstanceOf<BusinessOpenOutcome.Conflict>()
                }
            }
        world.verify(first).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        world.signInSessions("state = 'PENDING_TRANSITION'") shouldBe 1
        val transactions = statements.map { it.sql.replace(Regex("\\s+"), " ") }.splitAt(RecordingDataSource.TRANSACTION_END)
        val recording =
            transactions.indexOfFirst { sql ->
                sql.any {
                    "INSERT INTO write_transitions " in it ||
                        "INSERT INTO public.write_transitions " in it
                }
            }
        withClue("no lock on the installation outlives a transaction before the logout is asked for") {
            transactions.take(recording).flatten().filter { INSTALLATION_LOCK.containsMatchIn(it) } shouldBe emptyList()
        }
        val order =
            listOf(
                Regex("pg_advisory_xact_lock"),
                Regex("write_fences .*FOR UPDATE"),
                Regex("write_admissions .*FOR SHARE"),
                INSTALLATION_LOCK,
            ).map { lock -> transactions[recording].indexOfFirst(lock::containsMatchIn) }
        withClue("command, fences, admissions, installation: $order") {
            order.none { it < 0 } shouldBe true
            order shouldBe order.sorted()
        }
    }

    @Test
    fun `a move that committed before the logout was recorded wins`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.withWrite(person)
        val before = world.fence(first)
        val browser = world.begin()
        val opening = world.opening(person, browser)
        lateinit var opened: BusinessOpenOutcome
        val reasons =
            reasonsDuring {
                RequestLockWatch(rig.bed).line { line ->
                    world.duringEligibility {
                        world.endEntry()
                        line.hold("SELECT 1 FROM business_auth.clients WHERE id = '${world.app.clientId}' FOR UPDATE")
                        line.enter("move") { world.moveRegistration(MOVED) }
                    }
                    val open = line.enter("open") { world.open(opening, held = first.held(), attempt = browser.attempt) }
                    line.seen.map { Triple(it.name, it.table, it.behind) } shouldBe
                        listOf(
                            Triple("move", "business_auth.clients", RequestLockWatch.HOLDER),
                            Triple("open", "business_auth.installation", "move"),
                        )
                    line.release()
                    opened = open.get(WAIT_SECONDS, TimeUnit.SECONDS)
                }
            }
        opened shouldBe BusinessOpenOutcome.Refused
        reasons shouldBe listOf(UNRECORDED)
        rig.text("SELECT browser_origin FROM business_auth.clients WHERE id = ?", world.app.clientId) shouldBe MOVED
        world.transitionsOf(first) shouldBe 0
        world.fence(first) shouldBe before
        rows.proofsOf(browser) shouldBe emptyList()
    }

    @Test
    fun `a logout that was recorded before the move committed stands, and nothing more is given out`() {
        listOf(true, false).forEach { pending ->
            val world = BusinessPeopleWorld(rig)
            val person = world.member()
            val first = if (pending) world.withWrite(person) else world.session(person)
            val browser = world.begin()
            val opening = world.opening(person, browser)
            val sessions = world.signInSessions()
            lateinit var opened: BusinessOpenOutcome
            RequestLockWatch(rig.bed).line { line ->
                world.duringEligibility {
                    world.endEntry()
                    line.hold("LOCK TABLE public.write_transitions IN SHARE MODE")
                }
                val open = line.enter("open") { world.open(opening, held = first.held(), attempt = browser.attempt) }
                val move = line.enter("move") { world.moveRegistration(MOVED) }
                line.seen.map { Triple(it.name, it.table, it.behind) } shouldBe
                    listOf(
                        Triple("open", "write_transitions", RequestLockWatch.HOLDER),
                        Triple("move", "business_auth.installation", "open"),
                    )
                world.afterLogout = { move.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                line.release()
                opened = open.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }
            withClue(if (pending) "pending" else "finished") {
                world.transitionsOf(first) shouldBe 1
                rows.proofsOf(browser) shouldBe emptyList()
                world.signInSessions() shouldBe sessions
                if (pending) {
                    opened.shouldBeInstanceOf<BusinessOpenOutcome.Conflict>().let { listOf(it.statusUrl, it.statusProof) } shouldBe
                        listOf(null, null)
                    world.signInSessions("state = 'PENDING_TRANSITION'") shouldBe 1
                } else {
                    opened shouldBe BusinessOpenOutcome.Refused
                    world.signInSessions("state = 'REVOKED'") shouldBe 1
                }
            }
        }
    }

    @Test
    fun `a session that somebody else is closing withholds the new one as before`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val first = world.withWrite(person)
        world.beforeLogout = { real, command, caller ->
            real.begin(command.copy(retryId = "another-close"), caller).shouldBeInstanceOf<TransitionOutcome.Pending>()
        }
        val withheld = world.replace(first, person.subject)
        world.transitionsOf(first) shouldBe 1
        world.signInSessions("state = 'PENDING_TRANSITION'") shouldBe 1
        world.spent(withheld.opening)
        world.read(withheld, withheld.transition()).shouldBeInstanceOf<SignInProofVerdict.Verified>()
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

    /** Leaves the pool of the replicas exactly one free connection while [block] runs. */
    private fun <T> withOneConnection(block: () -> T): T {
        val held = List(BusinessTestBed.POOL_SIZE - 1) { rig.bed.dataSource.connection }
        return try {
            block()
        } finally {
            held.forEach { it.close() }
        }
    }

    private fun List<String>.splitAt(end: String): List<List<String>> =
        fold(mutableListOf(mutableListOf<String>())) { parts, sql ->
            parts.also { if (sql == end) it += mutableListOf<String>() else it.last() += sql }
        }

    /** Runs [step] once, after the person's choices were read and before the earlier session is looked at. */
    private fun BusinessPeopleWorld.duringEligibility(step: () -> Unit) {
        val answer = eligibility
        eligibility = { request ->
            eligibility = answer
            step()
            answer(request)
        }
    }

    /** The registration is read where it is stored again. */
    private fun BusinessPeopleWorld.back() {
        registration.origin = null
        afterLogout = {}
    }

    /** A session of somebody without a link yet. */
    private fun BusinessPeopleWorld.unbound(): Pair<Browser, BusinessOpenOutcome.Opened> {
        val browser = begin()
        val code = callback(browser, upstream.signsIn(issuer, "newcomer")).shouldBeInstanceOf<AuthorizeOutcome.Code>().code
        val opening = exchange(codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        return browser to open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>().also { it.state shouldBe "UNBOUND" }
    }

    private fun sidOf(opened: BusinessOpenOutcome.Opened): UUID =
        UUID.fromString(
            requireNotNull(
                rig.text(
                    "SELECT sid::text FROM business_auth.sessions WHERE locator_digest = ?",
                    OpaqueSecrets.sessionLocatorDigest(opened.locator),
                ),
            ),
        )

    private fun BusinessPeopleWorld.row(opened: BusinessOpenOutcome.Opened): String? =
        rig.text("SELECT to_jsonb(s)::text FROM business_auth.sessions s WHERE sid = ?", sidOf(opened))

    private fun BusinessPeopleWorld.fence(opened: BusinessOpenOutcome.Opened): FenceRead =
        rig.fence(WriteFenceTargets.session(OauthSide.BUSINESS.namespace, sidOf(opened)))

    private fun BusinessPeopleWorld.transitionsOf(opened: BusinessOpenOutcome.Opened): Long =
        rig.count("public.write_transitions", "target_ref = ?", "session:${sidOf(opened)}")

    /** The opening credential was taken, whatever it led to. */
    private fun BusinessPeopleWorld.spent(opening: String) {
        reasonsDuring { open(opening) shouldBe BusinessOpenOutcome.Refused } shouldBe listOf("opening_not_usable")
    }

    /** One replacing sign-in that the write in flight withheld. */
    private class Withheld(
        val browser: Browser,
        val opening: String,
        val conflict: BusinessOpenOutcome.Conflict,
    ) {
        fun offer(): List<String?> = listOf(conflict.statusUrl, conflict.statusProof)

        fun transition(): UUID = UUID.fromString(conflict.statusUrl.shouldNotBeNull().substringAfterLast('/'))
    }

    /** A session of [person] with one write in flight. */
    private fun BusinessPeopleWorld.withWrite(person: LinkedPerson): BusinessOpenOutcome.Opened =
        session(person).also {
            admit(
                verify(it).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session,
            ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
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

    private companion object {
        const val MOVED = "https://moved.example.test"
        const val UNRECORDED = "registration_ended_before_logout"
        const val WAIT_SECONDS = 15L
        val INSTALLATION_LOCK = Regex("business_auth\\.installation .*FOR (?:SHARE|UPDATE)")
    }
}
