package co.datapipelines.integration

import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE_TOKEN
import co.datapipelines.integration.OauthAnswers.refused
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One cause that ends the grant of [bearer], which its caller may repeat at any server. */
internal class LiveCause(
    /** `token_revoke` or `code_replay`. */
    val trigger: String,
    /** The kind of what it ends, as its closure names it. */
    val kind: String,
    val bearer: String,
    /** The answer once nothing is outstanding. */
    val terminal: (Response) -> Unit,
    val send: (LivePeer) -> Response,
) {
    override fun toString() = trigger
}

/** Everything primary holds of one closure: its receipt, its transition, the fences it closed and the writes it waits for. */
internal data class StoredClosure(
    val receipt: Map<String, Any?>,
    val transition: Map<String, Any?>,
    val fences: List<Map<String, Any?>>,
    val decisions: List<UUID>,
) {
    val transitionId get() = transition["transition_id"] as UUID
    val identity get() = receipt["id"] to transitionId
}

/**
 * One closure per cause at the HTTP callers of one side (#1239 §A.4): a write admitted under a live grant holds the closure of
 * that grant open, and every repetition of the cause, at whichever server, meets the same receipt and the same transition.
 */
internal class OauthLiveClosures(
    private val pair: OauthLivePair,
    private val owner: JdbcTemplate,
    private val side: OauthSide,
    private val write: (LivePeer, String) -> WriteAdmissionCommand,
) {
    private val schema = if (side == OauthSide.SYSTEM) "public" else "business_auth"
    private val wire = if (side == OauthSide.SYSTEM) "system" else "business"

    /** The write came first: the closure waits for it, and is over once one server has settled it. */
    fun waitsForTheWrite(cause: LiveCause) {
        val late = write(pair.two, cause.bearer)
        val decision = admitted(pair.one, cause)

        refused(cause.send(pair.two)) shouldBe UNAVAILABLE_TOKEN

        val held = held(cause, decision)
        nobodyElseMaySeeIt(held)
        withClue("nothing is admitted under a grant whose closure has begun") {
            OauthLiveWrites.admit(pair.one, late).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            stored(cause) shouldBe held
        }
        settle(cause, held, decision)
        repeated(cause, decision)
    }

    /** The closure came first: it is over at once, and a write that arrives now is not admitted. */
    fun refusesALateWrite(cause: LiveCause) {
        val late = write(pair.one, cause.bearer)
        cause.terminal(cause.send(pair.two))
        val closed = stored(cause)
        settled(closed)
        OauthLiveWrites.admit(pair.one, late).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        closed.decisions shouldBe emptyList()
        repeated(cause, decision = null)
    }

    /** The server that began the closure is gone and its answer lost; the others finish the same one, in [order]. */
    fun survivesItsOrigin(
        cause: LiveCause,
        order: List<LivePeer>,
    ) {
        val decision = admitted(pair.one, cause)
        val origin = pair.boot("server-three")
        try {
            cause.send(origin)
        } finally {
            origin.context.close()
        }
        val held = held(cause, decision)

        raced(cause, order).forEach { refused(it) shouldBe UNAVAILABLE_TOKEN }
        stored(cause).unscheduled() shouldBe held.unscheduled()
        settle(cause, held, decision)
        repeated(cause, decision)
    }

    private fun admitted(
        at: LivePeer,
        cause: LiveCause,
    ): UUID =
        OauthLiveWrites
            .admit(at, write(at, cause.bearer))
            .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            .record.decisionId

    private fun held(
        cause: LiveCause,
        decision: UUID,
    ): StoredClosure {
        val held = stored(cause)
        val family = family(cause)
        held.receipt["state"] shouldBe "PENDING"
        held.decisions shouldBe listOf(decision)
        held.fences.shouldNotBeEmpty()
        held.fences.forEach {
            it["closed"] shouldBe true
            it["transition_id"] shouldBe held.transitionId
            (it["epoch"] as Long) shouldBeGreaterThanOrEqual 2L
        }
        held.transition.filterKeys { it != "transition_id" } shouldBe
            mapOf(
                "state" to "pending",
                "target_ref" to "oauth:${cause.kind}:$family",
                "authority_id" to (if (cause.kind == "service") "oauth-service:" else "oauth-family:") + family,
                "caller_kind" to "maintenance",
                "caller_id" to "oauth-closure-$wire",
                "proof_kind" to "oauth_internal",
                "scope" to wire,
                "namespace" to wire,
                "completed" to false,
            )
        pair.script.writer.calls(decision) shouldBe 0
        return held
    }

    /** The public routes of a transition answer for this one as for one that does not exist, at both servers. */
    private fun nobodyElseMaySeeIt(held: StoredClosure) {
        pair.both.forEach { peer ->
            val transitions = peer.runtime.recovery.transitions
            TransitionProofKind.entries.forEach { kind ->
                val presenter = ProofPresenter("client", "caller", "subject", null, null, Digest32.of(ByteArray(DIGEST_BYTES)))
                val proof = TransitionProof(kind, "A".repeat(SECRET_CHARS), presenter)
                listOf(transitions.status(held.transitionId, proof), transitions.complete(held.transitionId, proof)).forEach {
                    it.shouldBeInstanceOf<TransitionOutcome.Rejected>().error shouldBe TransitionError.NOT_FOUND
                }
            }
        }
        held.receipt["state"] shouldBe "PENDING"
    }

    /** The write settles at the first server; its closure worker then finishes the receipt when that is due again. */
    private fun settle(
        cause: LiveCause,
        held: StoredClosure,
        decision: UUID,
    ) {
        pair.one.recover()
        pair.script.writer.calls(decision) shouldBe 1
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DUE_SECONDS)
        while (stored(cause).receipt["state"] != "SETTLED") {
            check(System.nanoTime() < deadline) { "the receipt was not settled within $DUE_SECONDS s" }
            pair.one.maintain(side)
            Thread.sleep(POLL_MILLIS)
        }
        val over = stored(cause)
        settled(over)
        over.identity shouldBe held.identity
        over.decisions shouldBe listOf(decision)
    }

    private fun settled(closure: StoredClosure) {
        closure.receipt["state"] shouldBe "SETTLED"
        closure.transition["completed"] shouldBe true
    }

    private fun repeated(
        cause: LiveCause,
        decision: UUID?,
    ) {
        val before = stored(cause)
        val audit = audit()
        (pair.both + pair.both.reversed()).forEach { peer ->
            withClue("again at ${peer.name}") {
                cause.terminal(cause.send(peer))
                stored(cause) shouldBe before
            }
        }
        audit() shouldBe audit
        if (decision != null) pair.script.writer.calls(decision) shouldBe 1
    }

    /** Both repetitions queue for the closure's one command, which this holds until each was seen waiting for it. */
    private fun raced(
        cause: LiveCause,
        order: List<LivePeer>,
    ): List<Response> {
        val command =
            "SELECT pg_advisory_xact_lock($COMMAND_LOCKS, ('x' || encode(substring(command_id FROM 1 FOR 4), 'hex'))::bit(32)::int) " +
                "FROM public.write_transitions WHERE transition_id = '${stored(cause).transitionId}'"
        val met = pair.locks.queued(command, order.map { peer -> PeerRequest(peer.name) { cause.send(peer) } })
        met.peers shouldBe order.map { it.name }
        return met.results
    }

    /** The one closure of [cause]: a second receipt for its grant, or a second target of it, fails here. */
    private fun stored(cause: LiveCause): StoredClosure {
        val target =
            owner.queryForMap(
                "SELECT revocation_id, transition_id FROM $schema.oauth_revocation_targets WHERE target_id = ?",
                family(cause),
            )
        val receipt = owner.queryForMap("SELECT * FROM $schema.oauth_revocations WHERE id = ?", target["revocation_id"])
        receipt["trigger_kind"] shouldBe cause.trigger
        val transition = target["transition_id"]
        return StoredClosure(
            receipt.mapValues { (_, value) -> if (value is ByteArray) value.toList() else value },
            owner.queryForMap(
                "SELECT transition_id, state, target_ref, authority_id, caller_kind, caller_id, proof_kind, scope, namespace, " +
                    "completed_at IS NOT NULL AS completed FROM public.write_transitions WHERE transition_id = ?",
                transition,
            ),
            owner
                .queryForList(
                    "SELECT encode(f.fence_key, 'hex') AS fence, f.epoch, f.closed, f.transition_id " +
                        "FROM public.write_transition_fences t " +
                        "JOIN public.write_fences f ON f.fence_key = t.fence_key WHERE t.transition_id = ? ORDER BY 1",
                    transition,
                ),
            owner.query(
                "SELECT decision_id FROM public.write_transition_decisions WHERE transition_id = ? ORDER BY 1",
                { row, _ -> row.getObject(1, UUID::class.java) },
                transition,
            ),
        )
    }

    /** What an attempt to finish a closure that cannot finish yet leaves as it was. */
    private fun StoredClosure.unscheduled() = copy(receipt = receipt - setOf("attempts", "next_attempt_at", "lease_id", "lease_until"))

    private fun family(cause: LiveCause): String =
        requireNotNull(
            owner.queryForObject(
                "SELECT family_id::text FROM $schema.oauth_grants WHERE id = CAST(? AS uuid)",
                String::class.java,
                OauthLiveClient.claims(cause.bearer)["jti"],
            ),
        )

    private fun audit(): Long = requireNotNull(owner.queryForObject("SELECT count(*) FROM public.audit_log", Long::class.java))

    private companion object {
        /** The lock space in which the transition store serializes the commands of one closure. */
        const val COMMAND_LOCKS = 1286
        const val SECRET_CHARS = 43
        const val DIGEST_BYTES = 32
        const val DUE_SECONDS = 40L
        const val POLL_MILLIS = 250L
    }
}
