package co.datapipelines.application.oauth

import co.datapipelines.application.business.SampleWrite
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.BusinessOpenOutcome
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
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** A browser that already holds a session never gets a second one beside it (#1239 §A.2, step 3). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSessionReplacementIntegrationTest {
    private val rig = RegistryRig()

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

    /** Lets the recovery worker settle the waiting write and finish the transition behind it. */
    private fun BusinessPeopleWorld.settleWrites() {
        rig.bed.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
        rig.bed.recovery.runtime
            .tick()
    }
}
