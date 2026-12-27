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
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Whose grant a closure ends, as the fixture made them: never read back from a row the issuer or the closure wrote. */
internal data class LiveHolder(
    val client: UUID,
    /** The user on the System side, the principal on the Business side. */
    val subject: UUID,
)

/** One cause that ends the grant of [bearer], which its caller may repeat at any server. */
internal class LiveCause(
    /** `token_revoke` or `code_replay`. */
    val trigger: String,
    /** The kind of what it ends, as its closure names it. */
    val kind: String,
    val bearer: String,
    val holder: LiveHolder,
    /** The answer once nothing is outstanding. */
    val terminal: (Response) -> Unit,
    val send: (LivePeer) -> Response,
) {
    /** The correlation id of the first request, which the record of the closure carries whoever repeats it. */
    lateinit var correlation: String
        private set

    /** The first request of this cause: what its answer is worth is the caller's, its correlation id is kept here. */
    fun begin(at: LivePeer): Response = send(at).also { correlation = correlationOf(it) }

    override fun toString() = trigger

    companion object {
        fun correlationOf(answer: Response): String = answer.header("DP-Correlation-Id").shouldNotBeNull()
    }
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
 *
 * The audit of these causes is that record itself, no `audit_log` event: the receipt names the client that proved the cause,
 * the subject of the ended grant and the first request's correlation id, its target row the family, and the transition the
 * side's own executor. Every reading of a closure here ([stored]) holds it to exactly one of each, so named.
 */
internal class OauthLiveClosures(
    private val pair: OauthLivePair,
    private val owner: JdbcTemplate,
    private val side: OauthSide,
    private val write: (LivePeer, String) -> WriteAdmissionCommand,
) {
    private val schema = if (side == OauthSide.SYSTEM) "public" else "business_auth"
    private val wire = if (side == OauthSide.SYSTEM) "system" else "business"
    private val subjectColumn = if (side == OauthSide.SYSTEM) "subject_user_id" else "subject_principal_id"
    private val executor = "oauth-closure-$wire"

    /** Who a transition says performed the closure: the side's executor in every place, and no person or session. */
    private val performed =
        mapOf(
            "caller_kind" to "maintenance",
            "caller_id" to executor,
            "client_id" to executor,
            "subject_id" to executor,
            "actor_id" to null,
            "sid" to null,
        )

    /**
     * Runs [proof], the whole life of one cause, and shows what it recorded in all: one receipt of this side and one transition
     * of its executor. None of it is about the grant of [sibling] or the client [stranger], and the other side's receipts,
     * where this installation has them, are the same rows.
     */
    fun recordsOnlyItsOwn(
        sibling: String,
        stranger: UUID,
        proof: () -> Unit,
    ) {
        val receipts = count("$schema.oauth_revocations", "TRUE")
        val transitions = performedBy()
        val others = otherSide()

        proof()

        withClue("the receipts of the $wire side") { count("$schema.oauth_revocations", "TRUE") shouldBe receipts + 1 }
        withClue("the transitions of each caller") {
            performedBy() shouldBe transitions + (executor to (transitions[executor] ?: 0) + 1)
        }
        withClue("receipts naming another client") {
            count("$schema.oauth_revocations", "origin_client_id = ?", stranger) shouldBe 0
        }
        withClue("targets naming the sibling's family") {
            count("$schema.oauth_revocation_targets", "target_id = ?", family(sibling)) shouldBe 0
        }
        withClue("the receipts of the other side") { otherSide() shouldBe others }
    }

    /** The write came first: the closure waits for it, and is over once one server has settled it. */
    fun waitsForTheWrite(cause: LiveCause) {
        val late = write(pair.two, cause.bearer)
        val decision = admitted(pair.one, cause)

        refused(begin(cause, pair.two)) shouldBe UNAVAILABLE_TOKEN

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
        cause.terminal(begin(cause, pair.two))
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
            begin(cause, origin)
        } finally {
            origin.context.close()
        }
        val held = held(cause, decision)

        raced(cause, order).forEach { refused(it) shouldBe UNAVAILABLE_TOKEN }
        stored(cause).unscheduled() shouldBe held.unscheduled()
        settle(cause, held, decision)
        repeated(cause, decision)
    }

    /** The first request of [cause], of which nothing is recorded before it. */
    private fun begin(
        cause: LiveCause,
        at: LivePeer,
    ): Response {
        withClue("recorded before the first request") { recorded(cause) shouldBe recordedEach(0) }
        return cause.begin(at)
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
        val family = family(cause.bearer)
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
                "proof_kind" to "oauth_internal",
                "scope" to wire,
                "namespace" to wire,
                "completed" to false,
            ) + performed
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
                val answer = cause.send(peer)
                cause.terminal(answer)
                LiveCause.correlationOf(answer) shouldNotBe cause.correlation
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

    /**
     * The one closure of [cause], attributed: exactly one receipt, one target and one transition, reached through the ended
     * family, whose receipt names the fixture's own client and subject and the first request, and whose transition names the
     * side's executor.
     */
    private fun stored(cause: LiveCause): StoredClosure {
        withClue("recorded for $cause") { recorded(cause) shouldBe recordedEach(1) }
        val target =
            owner.queryForMap(
                "SELECT revocation_id, transition_id FROM $schema.oauth_revocation_targets WHERE target_id = ?",
                family(cause.bearer),
            )
        val closure = read(target["revocation_id"], target["transition_id"])
        val origin =
            mapOf(
                "trigger_kind" to cause.trigger,
                "origin_kind" to "client",
                "origin_client_id" to cause.holder.client,
                subjectColumn to cause.holder.subject,
                "origin_operator_ref" to null,
                "correlation_id" to cause.correlation,
            )
        withClue("the origin of the receipt") { closure.receipt.filterKeys { it in origin } shouldBe origin }
        withClue("the executor of the transition") { closure.transition.filterKeys { it in performed } shouldBe performed }
        return closure
    }

    private fun read(
        revocation: Any?,
        transition: Any?,
    ): StoredClosure {
        val receipt = owner.queryForMap("SELECT * FROM $schema.oauth_revocations WHERE id = ?", revocation)
        return StoredClosure(
            receipt.mapValues { (_, value) -> if (value is ByteArray) value.toList() else value },
            owner.queryForMap(
                "SELECT transition_id, state, target_ref, authority_id, caller_kind, caller_id, client_id, subject_id, actor_id, sid, " +
                    "proof_kind, scope, namespace, completed_at IS NOT NULL AS completed " +
                    "FROM public.write_transitions WHERE transition_id = ?",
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

    /** How many receipts, targets and transitions there are of [cause], each found by its own columns. */
    private fun recorded(cause: LiveCause): Map<String, Int> {
        val family = family(cause.bearer)
        val holder = cause.holder
        return mapOf(
            "receipts" to
                count(
                    "$schema.oauth_revocations",
                    "trigger_kind = ? AND origin_client_id = ? AND $subjectColumn = ?",
                    cause.trigger,
                    holder.client,
                    holder.subject,
                ),
            "targets" to count("$schema.oauth_revocation_targets", "target_id = ?", family),
            "transitions" to count("public.write_transitions", "target_ref = ?", "oauth:${cause.kind}:$family"),
        )
    }

    private fun recordedEach(times: Int) = mapOf("receipts" to times, "targets" to times, "transitions" to times)

    /** How many transitions each caller has performed. */
    private fun performedBy(): Map<String, Int> =
        owner
            .query("SELECT caller_id, count(*) FROM public.write_transitions GROUP BY caller_id") { row, _ ->
                row.getString(1) to row.getInt(2)
            }.toMap()

    /** Every System receipt, whole, as the Business side must leave them; an installation without Business has no other side. */
    private fun otherSide(): List<String?> =
        if (side == OauthSide.SYSTEM) {
            emptyList()
        } else {
            owner.queryForList("SELECT to_jsonb(r)::text FROM public.oauth_revocations r ORDER BY id", String::class.java)
        }

    private fun count(
        table: String,
        where: String,
        vararg values: Any,
    ): Int = requireNotNull(owner.queryForObject("SELECT count(*) FROM $table WHERE $where", Int::class.java, *values))

    private fun family(bearer: String): String =
        requireNotNull(
            owner.queryForObject(
                "SELECT family_id::text FROM $schema.oauth_grants WHERE id = CAST(? AS uuid)",
                String::class.java,
                OauthLiveClient.claims(bearer)["jti"],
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
