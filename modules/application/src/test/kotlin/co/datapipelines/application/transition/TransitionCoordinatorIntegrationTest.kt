package co.datapipelines.application.transition

import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldHaveLength
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The transition service over real PostgreSQL metadata (#1286 §A.1, §A.3) with controlled adapters for the writer,
 * eligibility, target and issuance. Everything persisted is read back from the tables.
 */
class TransitionCoordinatorIntegrationTest {
    @BeforeEach
    fun clean() {
        TransitionFixture.truncateAll()
    }

    @Test
    fun `one persisted decision blocks completion while its writer is unreachable, and recovery then completes it once`() {
        TransitionFixture().use { f ->
            val admitted = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.writer.modes[TransitionFixture.DATASOURCE] = WriterMode.UNAVAILABLE
            val context = f.browser()
            val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            pending.httpStatus shouldBe 202
            pending.retryAfterSeconds shouldBe 5
            pending.expectedRevision shouldBe 1
            pending.statusUrl shouldBe "/api/business/v1/transitions/${pending.transitionId}"
            val issued = pending.proof.shouldNotBeNull()
            issued.kind shouldBe TransitionProofKind.BROWSER
            issued.secret() shouldHaveLength 43
            f.count("write_transition_decisions", "decision_id = '${admitted.decisionId}'") shouldBe 1
            f.fence(TransitionFixture.sessionFence())["closed"] shouldBe true
            // The closed fence refuses a new admission at once; an unrelated grant on another session still admits.
            f.admit("w-blocked").shouldBeInstanceOf<WriteAdmissionOutcome.Denied>().reason shouldBe "fence_closed"
            val other = UUID.randomUUID()
            f.admit("w-unrelated", sid = other, grantId = "grant-2").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            repeat(1) { f.runtime.tick().deferred shouldBe 1 }
            f.transitions
                .status(
                    pending.transitionId,
                    f.proof(issued, context),
                ).shouldBeInstanceOf<TransitionOutcome.Pending>()
                .proof
                .shouldBeNull()
            // No early credentials: completion while pending answers pending and authorizes nothing.
            f.transitions.complete(pending.transitionId, f.proof(issued, context)).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.issuance.grants shouldHaveSize 0
            f.count("write_transitions", "state = 'pending'") shouldBe 1

            f.writer.modes.remove(TransitionFixture.DATASOURCE)
            val receipt = f.writer.commit(admitted.decisionId)
            f.expediteAll()
            val tick = f.runtime.tick()
            tick.committed shouldBe 1
            tick.transitionsCompleted shouldBe 1
            f.store.findAdmission(admitted.decisionId)?.receiptRef shouldBe receipt
            f.count("write_recovery_work", "decision_id = '${admitted.decisionId}'") shouldBe 0
            verifyCompletedSwitch(f, pending.transitionId, f.proof(issued, context))
        }
    }

    private fun verifyCompletedSwitch(
        f: TransitionFixture,
        transitionId: UUID,
        proof: TransitionProof,
    ) {
        val completed = f.transitions.status(transitionId, proof).shouldBeInstanceOf<TransitionOutcome.Completed>()
        completed.activeRevision shouldBe 2
        completed.credentialExchange shouldBe false
        f.issuance.grants shouldHaveSize 0
        val sessionFence = f.fence(TransitionFixture.sessionFence())
        sessionFence["closed"] shouldBe false
        sessionFence["epoch"] shouldBe 2L
        sessionFence["transition_id"].shouldBeNull()

        f.authority.sessionRevisions[TransitionFixture.SID] = 2
        val fresh = f.admit("w-new", contextRevision = 2).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
        fresh.fenceEpochs[f.digests.fenceKey(TransitionFixture.sessionFence())] shouldBe 2L
        f.admit("w-old", contextRevision = 1).shouldBeInstanceOf<WriteAdmissionOutcome.Conflict>().code shouldBe
            "application.context_changed"

        val exchanged = f.transitions.complete(transitionId, proof).shouldBeInstanceOf<TransitionOutcome.Completed>()
        exchanged.credentialExchange shouldBe true
        exchanged.issuance.shouldNotBeNull().activeRevision shouldBe 2
        f.transitions
            .complete(transitionId, proof)
            .shouldBeInstanceOf<TransitionOutcome.Rejected>()
            .error shouldBe
            TransitionError.CONFLICT
        f.issuance.grants shouldHaveSize 1
    }

    @Test
    fun `transient eligibility outage at exchange returns 503 without consuming the one-time exchange`() {
        TransitionFixture().use { f ->
            val context = f.browser()
            val done = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Completed>()
            val proof = f.proof(done.proof!!, context)
            f.eligibility.gatherUnavailable = true
            f.transitions.complete(done.transitionId, proof).shouldBeInstanceOf<TransitionOutcome.Rejected>().let {
                it.error shouldBe TransitionError.UNAVAILABLE
                it.httpStatus shouldBe 503
            }
            f.issuance.grants shouldHaveSize 0
            f.count("write_transitions", "exchanged_at IS NOT NULL") shouldBe 0
            f.eligibility.gatherUnavailable = false
            f.transitions
                .complete(done.transitionId, proof)
                .shouldBeInstanceOf<TransitionOutcome.Completed>()
                .credentialExchange shouldBe
                true
            f.issuance.grants shouldHaveSize 1
        }
    }

    @Test
    fun `an empty set completes synchronously after revalidation, a same choice is a no-op and a stale revision refuses`() {
        TransitionFixture().use { f ->
            val context = f.browser()
            f.transitions.begin(f.switchCommand(target = "tenant-1"), context) shouldBe TransitionOutcome.Unchanged(1)
            f.transitions
                .begin(
                    f.switchCommand(retryId = "stale", expected = 2),
                    context,
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.CONTEXT_CHANGED
            f.count("write_transitions") shouldBe 0
            f.count("write_fences") shouldBe 0

            val done = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Completed>()
            done.activeRevision shouldBe 2
            done.proof.shouldNotBeNull()
            f.eligibility.gathers.get() shouldBe 1
            f.eligibility.rechecks.get() shouldBe 1
            f.applier.applied shouldBe listOf(done.transitionId)
            f.count("write_transitions", "state = 'completed' AND active_revision = 2 AND exchanged_at IS NULL") shouldBe 1
            f.fence(TransitionFixture.sessionFence())["closed"] shouldBe false
        }
    }

    @Test
    fun `an identical retry returns recorded progress without a new proof, and a changed command or binding conflicts`() {
        TransitionFixture().use { f ->
            f.admit("w-1")
            val context = f.browser()
            val first = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            first.proof.shouldNotBeNull()
            val retry = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            retry.transitionId shouldBe first.transitionId
            retry.proof.shouldBeNull()
            f.count("write_transitions") shouldBe 1
            f.transitions
                .begin(
                    f.switchCommand(target = "tenant-3"),
                    context,
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .reason shouldBe
                TransitionCoordinator.REASON_DIGEST_MISMATCH
            val rebound =
                f.browser(
                    proof =
                        co.datapipelines.authorization.Digest32
                            .of(ByteArray(32) { 0x11 }),
                )
            f.transitions
                .begin(f.switchCommand(), rebound)
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .reason shouldBe
                TransitionCoordinator.REASON_BINDING_MISMATCH
            // Another command on the closed session is a competing close.
            f.transitions
                .begin(
                    f.sessionCommand(TransitionAction.LOGOUT, "logout-1"),
                    context,
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .let {
                    it.error shouldBe TransitionError.CONFLICT
                    it.reason shouldBe TransitionCoordinator.REASON_COMPETING_CLOSE
                }
            // After completion the identical retry still reports progress, even though the revision moved on.
            f.writer.commit(f.lastDecision("w-1"))
            f.expediteAll()
            f.runtime.tick().transitionsCompleted shouldBe 1
            f.transitions
                .begin(f.switchCommand(), context)
                .shouldBeInstanceOf<TransitionOutcome.Completed>()
                .proof
                .shouldBeNull()
        }
    }

    @Test
    fun `a revocation joining a pending reduction's closed binding fails it, so the binding never reopens`() {
        TransitionFixture().use { f ->
            val binding = TransitionFixture.binding(revision = 3)
            val bindingFence = binding.fenceTarget(TransitionFixture.NAMESPACE)
            val decision = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.applier.reopenByAction[TransitionAction.ACCESS_REDUCTION] = setOf(bindingFence)
            val reduction =
                TransitionCommand(
                    TransitionAction.ACCESS_REDUCTION,
                    "reduce-1",
                    ClosureScope.Reduction(setOf(binding)),
                    1,
                    "graph:7",
                    TransitionPins(
                        "graph:6",
                        1,
                        targetRevision = 7,
                        grantPins = listOf("grant-1"),
                        policyPins = listOf("p1"),
                        approvalId = "ap-1",
                    ),
                )
            val admin = f.admin()
            val pending = f.transitions.begin(reduction, admin).shouldBeInstanceOf<TransitionOutcome.Pending>()
            pending.proof.shouldNotBeNull().kind shouldBe TransitionProofKind.ADMIN
            // The binding authority and the reduction name one and the same fence.
            val authority =
                ClosureScope.Authority.binding(
                    TransitionFixture.NAMESPACE,
                    "grant-1",
                    TransitionFixture.OPERATION,
                    TransitionFixture.RESOURCE,
                )
            val revocation = f.invalidation("revoke-1", authority)
            val joined = f.transitions.begin(revocation, admin).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.count("write_transition_decisions", "decision_id = '${decision.decisionId}'") shouldBe 2

            f.writer.commit(decision.decisionId)
            f.expediteAll()
            val tick = f.runtime.tick()
            tick.transitionsFailed shouldBe 1
            tick.transitionsCompleted shouldBe 1
            f.count("write_transitions", "transition_id = '${pending.transitionId}' AND state = 'failed' AND active_revision = 1") shouldBe
                1
            f.count("write_transitions", "transition_id = '${joined.transitionId}' AND state = 'completed'") shouldBe 1
            f.fence(bindingFence)["closed"] shouldBe true
            f.admit("w-after").shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        }
    }

    @Test
    fun `logout and acting end terminate with 204 and fresh sign-in, and acting start provisions a distinct acting session`() {
        TransitionFixture().use { f ->
            val context = f.browser()
            val logout = f.transitions.begin(f.sessionCommand(TransitionAction.LOGOUT, "logout-1"), context)
            logout.shouldBeInstanceOf<TransitionOutcome.Terminated>().httpStatus shouldBe 204
            f.fence(TransitionFixture.sessionFence())["closed"] shouldBe true
            f.admit("after-logout").shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()

            val actingSid = UUID.randomUUID()
            val operatorSid = UUID.randomUUID()
            val acting = FenceTarget(TransitionFixture.NAMESPACE, FenceDimension.SESSION, listOf(actingSid.toString()))
            f.applier.provision.set(setOf(acting))
            val operator = f.browser(sid = operatorSid, subjectId = "operator-1")
            val start =
                TransitionCommand(
                    TransitionAction.ACTING_START,
                    "act-1",
                    ClosureScope.Session(operatorSid),
                    1,
                    "principal:user-9",
                    TransitionPins(
                        "operator-1",
                        1,
                        targetId = "user-9",
                        targetRevision = 1,
                        grantPins = listOf("impersonate"),
                        delegationId = "d-1",
                        expiresAt = TransitionFixture.databaseNow().plusSeconds(600),
                    ),
                )
            val started = f.transitions.begin(start, operator).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.fence(FenceTarget(TransitionFixture.NAMESPACE, FenceDimension.SESSION, listOf(operatorSid.toString())))["closed"] shouldBe
                true
            f.fence(acting)["closed"] shouldBe false
            f.fence(acting)["epoch"] shouldBe 1L
            // The replaced operator session refuses new writes; the acting session admits at its own fence.
            f
                .admit(
                    "replaced",
                    sid = operatorSid,
                    subjectId = "operator-1",
                    grantId = "grant-op",
                ).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            f.transitions
                .complete(
                    started.transitionId,
                    f.proof(started.proof!!, operator),
                ).shouldBeInstanceOf<TransitionOutcome.Completed>()
                .credentialExchange shouldBe true

            f.applier.provision.set(emptySet())
            val actor = f.browser(sid = actingSid, subjectId = "user-9", actorId = "operator-1")
            f.transitions
                .begin(f.sessionCommand(TransitionAction.ACTING_END, "end-1", sid = actingSid), actor)
                .shouldBeInstanceOf<TransitionOutcome.Terminated>()
            f.fence(acting)["closed"] shouldBe true
            // Termination never exchanges, and an acting session cannot start another acting session.
            f.transitions
                .begin(start.copy(retryId = "nested", closure = ClosureScope.Session(actingSid)), actor)
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.NOT_ALLOWED
        }
    }

    @Test
    fun `proofs bind client, actor, session, purpose and expiry, and an admin receipt never exchanges`() {
        TransitionFixture(limits = WriteRecoveryLimits(proofTtl = Duration.ofMillis(SHORT_PROOF_MS))).use { f ->
            f.admit("w-1")
            val context = f.browser()
            val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            val secret = pending.proof!!.secret()
            val id = pending.transitionId
            mismatchedProofs(f, secret, context).forEach { proof ->
                f.transitions
                    .status(id, proof)
                    .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                    .error shouldBe TransitionError.NOT_FOUND
            }
            f.transitions
                .status(
                    UUID.randomUUID(),
                    f.browserProof(secret, context),
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.NOT_FOUND

            val reduction =
                TransitionCommand(
                    TransitionAction.GRANT_REMOVAL,
                    "remove-1",
                    ClosureScope.Authority(TransitionFixture.NAMESPACE, AuthorityKind.GRANT, "grant-9"),
                    1,
                    "grant:grant-9",
                    TransitionPins("grant-9", 1, grantPins = listOf("grant-9")),
                )
            val admin = f.admin()
            val removed = f.transitions.begin(reduction, admin).shouldBeInstanceOf<TransitionOutcome.Completed>()
            removed.proof.shouldBeNull()
            f.transitions
                .begin(reduction, admin)
                .shouldBeInstanceOf<TransitionOutcome.Completed>()
                .transitionId shouldBe
                removed.transitionId

            // The proof's own lifetime passes on the primary's clock; no process clock is involved.
            TransitionFixture.awaitDatabasePast(pending.proof!!.expiresAt)
            f.transitions
                .status(id, f.browserProof(secret, context))
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.INVALID_TOKEN
            f.transitions
                .complete(id, f.browserProof(secret, context))
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.INVALID_TOKEN
        }
    }

    private fun mismatchedProofs(
        f: TransitionFixture,
        secret: String,
        context: co.datapipelines.authorization.VerifiedTransitionContext,
    ): List<TransitionProof> =
        listOf(
            f.browserProof(secret, f.browser(client = "other-client")),
            f.browserProof(secret, f.browser(sid = UUID.randomUUID())),
            f.browserProof(secret, f.browser(subjectId = "user-1", actorId = "actor-x")),
            TransitionProof(TransitionProofKind.ADMIN, secret, f.presenter(context)),
            f.browserProof("x$secret".take(43), context),
            TransitionProof(
                TransitionProofKind.BROWSER,
                secret,
                f.presenter(
                    context,
                    co.datapipelines.authorization.Digest32
                        .of(ByteArray(32)),
                ),
            ),
        )

    @Test
    fun `an admin launch receipt reads status but cannot redeem a browser exchange, and services hold no implicit authority`() {
        TransitionFixture().use { f ->
            f.admit("w-1")
            val admin = f.admin()
            val removal =
                TransitionCommand(
                    TransitionAction.GRANT_REMOVAL,
                    "remove-1",
                    ClosureScope.Authority(TransitionFixture.NAMESPACE, AuthorityKind.GRANT, "grant-1"),
                    1,
                    "grant:grant-1",
                    TransitionPins("grant-1", 1, grantPins = listOf("grant-1")),
                )
            val pending = f.transitions.begin(removal, admin).shouldBeInstanceOf<TransitionOutcome.Pending>()
            val receipt = f.proof(pending.proof!!, admin)
            f.transitions.status(pending.transitionId, receipt).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.transitions
                .complete(pending.transitionId, receipt)
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.NOT_ALLOWED
            val service =
                co.datapipelines.authorization.VerifiedTransitionContext(
                    co.datapipelines.authorization.TransitionAudience.BUSINESS,
                    WriteCallerKind.SERVICE,
                    "svc-1",
                    TransitionFixture.CLIENT,
                    "svc-1",
                    null,
                    null,
                    TransitionFixture.NAMESPACE,
                    co.datapipelines.authorization.WriteScopeKind.BUSINESS,
                    null,
                    null,
                    "business",
                    1,
                    TransitionFixture.ORIGINAL_PROOF,
                )
            f.transitions
                .begin(removal.copy(retryId = "svc"), service)
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.NOT_ALLOWED
            // A browser cannot close another device's session, and a System audience must use the System namespace.
            f.transitions
                .begin(f.sessionCommand(TransitionAction.LOGOUT, "foreign", sid = UUID.randomUUID()), f.browser())
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.NOT_ALLOWED
            f.transitions
                .begin(
                    f.sessionCommand(TransitionAction.LOGOUT, "sys"),
                    f.browser().copy(audience = co.datapipelines.authorization.TransitionAudience.SYSTEM),
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.NOT_ALLOWED
            f.transitions
                .begin(f.switchCommand().copy(pins = TransitionPins("tenant-1", 1)), f.browser())
                .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe TransitionError.INVALID_INPUT
        }
    }

    @Test
    fun `a failed final check leaves every fence closed and the revision unchanged, and uncertainty stays pending`() {
        TransitionFixture().use { f ->
            f.admit("w-1")
            val context = f.browser()
            val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.writer.commit(f.lastDecision("w-1"))
            f.expediteAll()
            f.eligibility.gatherUnavailable = true
            f.runtime.tick().transitionsWaiting shouldBe 1
            f.eligibility.gatherUnavailable = false
            f.eligibility.gatherThrows = true
            f.runtime.tick().transitionsWaiting shouldBe 1
            f.eligibility.gatherThrows = false
            f.applier.mode = "unavailable"
            f.runtime.tick().transitionsWaiting shouldBe 1
            f.eligibility.recheckUnavailable = true
            f.runtime.tick().transitionsWaiting shouldBe 1
            f.count("write_transitions", "state = 'pending'") shouldBe 1

            f.eligibility.recheckUnavailable = false
            f.applier.mode = "applied"
            // The evidence read before the transaction still says eligible; only the final in-transaction check sees the change.
            f.eligibility.recheckChanged = true
            f.runtime.tick().transitionsFailed shouldBe 1
            f.count("write_transitions", "state = 'failed' AND active_revision = 1 AND completed_at IS NOT NULL") shouldBe 1
            f.fence(TransitionFixture.sessionFence())["closed"] shouldBe true
            f.transitions
                .status(
                    pending.transitionId,
                    f.proof(pending.proof!!, context),
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.CONTEXT_CHANGED
            f.transitions.complete(pending.transitionId, f.proof(pending.proof!!, context)).shouldBeInstanceOf<TransitionOutcome.Rejected>()
            f.issuance.grants shouldHaveSize 0
        }
    }

    @Test
    fun `sixteen concurrent completes exchange exactly once`() {
        TransitionFixture().use { f ->
            val context = f.browser()
            val done = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Completed>()
            val proof = f.proof(done.proof!!, context)
            val pool = Executors.newFixedThreadPool(CLIENTS)
            val start = CountDownLatch(1)
            val results =
                (1..CLIENTS).map {
                    pool.submit<TransitionOutcome> {
                        start.await()
                        f.transitions.complete(done.transitionId, proof)
                    }
                }
            start.countDown()
            val outcomes = results.map { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            outcomes.count { it is TransitionOutcome.Completed && it.credentialExchange } shouldBe 1
            outcomes.count { it is TransitionOutcome.Rejected && it.error == TransitionError.CONFLICT } shouldBe CLIENTS - 1
            f.issuance.grants shouldHaveSize 1
            f.count("write_transitions", "exchanged_at IS NOT NULL") shouldBe 1
        }
    }

    @Test
    fun `a principal invalidation closes subject, actor and delegation fences on every device and keeps other principals admitted`() {
        TransitionFixture().use { f ->
            f.admit("w-1")
            f.admit("w-2", sid = UUID.randomUUID())
            f.admit("w-3", sid = UUID.randomUUID(), subjectId = "user-2", grantId = "grant-2")
            val invalidation =
                TransitionCommand(
                    TransitionAction.AUTHORITY_INVALIDATION,
                    "disable-1",
                    ClosureScope.Authority(TransitionFixture.NAMESPACE, AuthorityKind.PRINCIPAL, "user-1"),
                    1,
                    "principal:user-1",
                    TransitionPins("user-1", 1, targetId = "user-1"),
                )
            val pending = f.transitions.begin(invalidation, f.admin()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.count("write_transition_decisions", "transition_id = '${pending.transitionId}'") shouldBe 2
            f.count("write_transition_fences", "transition_id = '${pending.transitionId}'") shouldBe 3
            f.admit("w-4", sid = UUID.randomUUID()).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            f
                .admit(
                    "w-5",
                    sid = UUID.randomUUID(),
                    subjectId = "user-2",
                    grantId = "grant-2",
                ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    @Test
    fun `a reduction reopens surviving bindings at their advanced epoch and keeps retired ones closed`() {
        TransitionFixture().use { f ->
            val surviving = TransitionFixture.binding()
            val retired = TransitionFixture.binding(operationId = "op-gone")
            val keep = surviving.fenceTarget(TransitionFixture.NAMESPACE)
            val gone = retired.fenceTarget(TransitionFixture.NAMESPACE)
            f.applier.reopenByAction[TransitionAction.ACCESS_REDUCTION] = setOf(keep)
            val command =
                TransitionCommand(
                    TransitionAction.ACCESS_REDUCTION,
                    "reduce-2",
                    ClosureScope.Reduction(setOf(surviving, retired)),
                    1,
                    "graph:8",
                    TransitionPins(
                        "graph:7",
                        1,
                        targetRevision = 8,
                        grantPins = listOf("grant-1"),
                        operationPins = listOf("op-gone"),
                        approvalId = "ap-2",
                    ),
                )
            f.transitions.begin(command, f.admin()).shouldBeInstanceOf<TransitionOutcome.Completed>()
            f.fence(keep).let {
                it["closed"] shouldBe false
                it["epoch"] shouldBe 2L
            }
            f.fence(gone)["closed"] shouldBe true
            f
                .admit("w-keep")
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                .record
                .fenceEpochs[f.digests.fenceKey(keep)] shouldBe 2L
            f.admit("w-gone", extraFences = setOf(gone)).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        }
    }

    @Test
    fun `a relationship that expires at midnight without an event fails the pending switch at finalization`() {
        TransitionFixture().use { f ->
            f.admit("w-1")
            val context = f.browser()
            val pending = f.transitions.begin(f.switchCommand(), context).shouldBeInstanceOf<TransitionOutcome.Pending>()
            f.writer.commit(f.lastDecision("w-1"))
            f.expediteAll()
            // Nothing announces the midnight: the relationship still reads as eligible, until an instant that passes.
            val midnight = TransitionFixture.databaseNow().plusMillis(SHORT_PROOF_MS)
            f.eligibility.validUntil = midnight
            TransitionFixture.awaitDatabasePast(midnight)
            f.runtime.tick().transitionsFailed shouldBe 1
            f.eligibility.rechecks.get() shouldBe 0
            f.transitions
                .complete(
                    pending.transitionId,
                    f.proof(pending.proof!!, context),
                ).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                .error shouldBe
                TransitionError.CONTEXT_CHANGED
            f.fence(TransitionFixture.sessionFence())["closed"] shouldBe true
            f.issuance.grants shouldHaveSize 0
        }
    }

    @Test
    fun `a proof never exchanges once its session was logged out, switched again or its acting session ended`() {
        SessionExchangeScenarios.afterLogout()
        SessionExchangeScenarios.afterSecondSwitch()
        SessionExchangeScenarios.afterActingEnd()
    }

    @Test
    fun `an acting start provisions exactly one new session in its own namespace or fails`() {
        SessionExchangeScenarios.actingStartNeedsOneNewSession()
    }

    @Test
    fun `an administrator closes authorities only in their own namespace, and the closed authority is persisted`() {
        AuthorityIsolationScenarios.refusals()
        AuthorityIsolationScenarios.permittedAndPersisted()
        TargetScopeScenarios.tenantScopeIsolation()
        TargetScopeScenarios.workspaceScopeIsolation()
        TargetScopeScenarios.twoPhaseResolutionAndDriftRollback()
        TargetScopeScenarios.authorizedDriftRollsBack()
    }

    @Test
    fun `a principal invalidation closes writes where it is only subject, caller, delegator or actor`() {
        AuthorityIsolationScenarios.principalInEveryRole()
        AuthorityIsolationScenarios.sharedUpstreamProvider()
    }

    @Test
    fun `a fresh reduction takes over a failed one's fence, and never a revoked or contested one`() {
        ReductionTakeoverScenarios.freshReductionTakesOver()
        ReductionTakeoverScenarios.completedRevocationIsNeverTakenOver()
        ReductionTakeoverScenarios.joinedRevocationKeepsTheFenceClosed()
        ReductionTakeoverScenarios.pendingReductionIsCompeting()
    }

    @Test
    fun `the worker's adapters share its one transaction and take nothing from the request pool`() {
        WorkerTransactionScenarios.nothingSurvivesARefusal()
        WorkerTransactionScenarios.everythingCommitsTogether()
    }

    @Test
    fun `a throwing adapter keeps the issued proof at begin and consumes nothing at complete`() {
        AdapterFailureScenarios.beginKeepsTheProof()
        AdapterFailureScenarios.completeConsumesNothing()
    }

    @Test
    fun `pins, evidence and proofs are judged by the primary's clock inside the final transactions`() {
        PrimaryClockScenarios.expiredPinFails()
        PrimaryClockScenarios.staleEvidenceDefers()
        PrimaryClockScenarios.proofExpiresBeforeTheExchange()
        PrimaryClockScenarios.exchangeRechecksPinsAndEvidence()
    }

    @Test
    fun `exchange, finalization and a later close serialize in one lock order without a deadlock`() {
        LockOrderScenarios.completeRacingAFinalizer()
        LockOrderScenarios.closeWaitsForTheExchange()
        LockOrderScenarios.exchangeWaitsForTheClose()
    }

    private companion object {
        const val CLIENTS = 16
        const val SHORT_PROOF_MS = 400L
    }
}
