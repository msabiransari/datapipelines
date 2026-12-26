package co.datapipelines.integration

import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryApproveCommand
import co.datapipelines.application.registry.EntryWithdrawCommand
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.authorization.ClientResolution
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One hundred operations of an entry resolve, a recheck, an approval and a withdrawal (#1338), one at a time and sixteen
 * at once. One `BENCHMARK_1338` line is printed for each run; what is asserted is how every operation ended, how many
 * statements it took and what it left behind, never a time. A cold or warm withdrawal that the registry refused with a 503
 * because a wait ran out of time is sent again as the same command, since nothing was applied and the repeat is the
 * caller's to make (#1405), and every repeated send and every miss is printed after the line.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryBenchmarkProviderRegistryContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("provider_registry_entry_benchmark_1338") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    private enum class Path(
        val statementsPerRead: Long?,
    ) {
        /** The #1293 budget, entry lookup included. */
        RESOLVE(MAX_SQL_PER_LOOKUP),

        /** The one entry lookup. */
        RECHECK(1L),
        APPROVE(null),
        WITHDRAW(null),
    }

    /** Cold is a fresh pool and no warm-up; warm is the same workload after [WARM_UP] operations; impaired is a closed primary. */
    private enum class Mode { COLD, WARM, DENIED, IMPAIRED }

    /** How one operation ended: whether it was the end its mode is about, how many sends it took, and each answer that was not that end. */
    private class Ended(
        val matched: Boolean,
        val sends: Int,
        val others: List<Answer>,
    )

    /**
     * An answer that was not an operation's end: the answer's class, and for a refusal its status, error code and reason.
     * Never its message, a proof, a key, a principal or a row value (#1405).
     */
    private class Answer(
        val word: String,
        val status: Int? = null,
        val reason: String? = null,
    ) {
        /** A 503 the transition service gives once its own budget ended: nothing was applied, so the same command may go again. */
        val outOfTime: Boolean get() = status == HTTP_UNAVAILABLE && reason in BUDGET_REASONS

        companion object {
            fun of(outcome: RegistryCommandOutcome<*>): Answer {
                val refused = outcome as? RegistryCommandOutcome.Rejected
                val kind = outcome.javaClass.simpleName
                return if (refused == null) {
                    Answer(kind)
                } else {
                    Answer(
                        word = "$kind status=${refused.status} code=${refused.code} reason=${refused.reason}",
                        status = refused.status,
                        reason = refused.reason,
                    )
                }
            }
        }
    }

    /** One operation of a run: its ordinal, when it started and how long it took over all its sends, and how it ended. */
    private class Noted(
        val op: Int,
        val startedNanos: Long,
        val tookNanos: Long,
        val ended: Ended,
    ) {
        /** The sends after the first, each with the answer that made the next one; an operation's last send is not repeated. */
        val repeatedSends: List<Pair<Int, Answer>>
            get() = ended.others.take(ended.sends - 1).mapIndexed { index, answer -> (index + 1) to answer }
    }

    /** What one measured run did: the latency of each operation over all its sends, and how each ended. */
    private class Run(
        val sortedNanos: List<Long>,
        val noted: List<Noted>,
    ) {
        val matched: Int get() = noted.count { it.ended.matched }

        /** The sends beyond each operation's first, summed. */
        val repeated: Int get() = noted.sumOf { it.ended.sends - 1 }
        val misses: List<Noted> get() = noted.filterNot { it.ended.matched }

        fun percentileMs(percent: Int) = "%.2f".format(sortedNanos[(sortedNanos.size - 1) * percent / PERCENT] / NANOS_PER_MS)
    }

    @Test
    fun `every path ends its operations the one way it should, within its statements and effects`() {
        Path.entries.forEach { path ->
            listOf(1, CONCURRENCY).forEach { workers -> Mode.entries.forEach { mode -> measure(path, mode, workers) } }
        }
    }

    /** The answer the repeat rests on, forced (#1405): the registry row is held until the withdrawal's closing transaction times out. */
    @Test
    fun `a withdrawal refused for its wait on the registry row is sent again and applies once (#1405)`() {
        RegistryDeployment.withDeployment(harness) {
            val operations = EntryOperations(this)
            // Prepared before the hold: the provider and the approvals need the registry row the hold takes.
            val operation = operations.of(Path.WITHDRAW, Mode.COLD)
            harness.openReplica(poolSize = ONE_WORKER + POOL_HEADROOM).use {
                val replica = RegistryContractReplica(it, harness.digests, RegistryContractReplica.newKeyBase64())
                val before = operations.effects()
                val run = withRegistryRowHeld { timed(ONE_WORKER, ONE_OPERATION) { operation(replica) } }
                printNotes(Path.WITHDRAW, Mode.COLD, ONE_WORKER, run)
                val left = operations.effects() - before
                withClue(clue(Path.WITHDRAW, Mode.COLD, ONE_WORKER, run)) {
                    run.matched shouldBe ONE_OPERATION
                    val one = run.noted.single().ended
                    one.sends shouldBe TWO_SENDS
                    val refusal = one.others.single()
                    (refusal.status to refusal.reason) shouldBe (HTTP_UNAVAILABLE to TARGET_SCOPE_UNAVAILABLE)
                    left shouldBe Effects(approvalRevisions = 1, receipts = 1, transitions = 1)
                }
            }
        }
    }

    private fun measure(
        path: Path,
        mode: Mode,
        workers: Int,
    ) = RegistryDeployment.withDeployment(harness) {
        val operations = EntryOperations(this)
        // Prepared through another replica, so the measured pool of a cold run has served nothing yet.
        val operation = operations.of(path, mode)
        val base = harness.openReplica(poolSize = workers + 2)
        base.use {
            val replica = RegistryContractReplica(it, harness.digests, RegistryContractReplica.newKeyBase64())
            if (mode == Mode.WARM) repeat(WARM_UP) { operation(replica).matched shouldBe true }
            if (mode == Mode.IMPAIRED) it.close()
            val effects = operations.effects()
            val bytes = operations.bytes()
            it.statements.reset()

            val run = timed(workers) { operation(replica) }

            val read = it.statements.read.get()
            val written = it.statements.written.get()
            val left = operations.effects() - effects
            println(
                "BENCHMARK_1338 path=${path.name.lowercase()} mode=${mode.name.lowercase()} concurrency=$workers ops=$OPERATIONS " +
                    "attempts=${run.sortedNanos.size} matched=${run.matched} statements_read=$read statements_written=$written " +
                    "effects=${left.total} bytes=${operations.bytes() - bytes} " +
                    "median_ms=${run.percentileMs(MEDIAN)} p95_ms=${run.percentileMs(P95)} repeated=${run.repeated}",
            )
            printNotes(path, mode, workers, run)
            withClue(clue(path, mode, workers, run)) {
                (run.sortedNanos.size to run.matched) shouldBe (OPERATIONS to OPERATIONS)
                assertStatements(path, mode, read, written)
                left shouldBe expectedEffects(path, mode)
                if (workers == ONE_WORKER) run.repeated shouldBe 0
            }
        }
    }

    /** After the `BENCHMARK_1338` line: every repeated send and every miss, at most [NOTED_AT_MOST] of each. */
    private fun printNotes(
        path: Path,
        mode: Mode,
        workers: Int,
        run: Run,
    ) {
        val where = "path=${path.name.lowercase()} mode=${mode.name.lowercase()} concurrency=$workers"
        val repeats =
            run.noted.flatMap { noted ->
                noted.repeatedSends.map { (send, answer) ->
                    "$where ${at(noted)} send=$send status=${answer.status} reason=${answer.reason}"
                }
            }
        printAtMost(repeats) { "ENTRY_BENCHMARK_REPEAT $it" }
        printAtMost(run.misses.map { noted -> "$where ${missed(noted)}" }) { "ENTRY_BENCHMARK_MISS $it" }
    }

    /** Prints the first [NOTED_AT_MOST] of [lines], then how many were left out. */
    private fun printAtMost(
        lines: List<String>,
        line: (String) -> String,
    ) {
        lines.take(NOTED_AT_MOST).forEach { println(line(it)) }
        val more = lines.size - NOTED_AT_MOST
        if (more > 0) println("… and $more more")
    }

    /** The run's name for a failure message, then every miss, so that the message itself names them. */
    private fun clue(
        path: Path,
        mode: Mode,
        workers: Int,
        run: Run,
    ): String {
        val name = "$path $mode at $workers"
        val misses = run.misses
        return if (misses.isEmpty()) name else "$name; missed: " + misses.joinToString("; ") { missed(it) }
    }

    private fun at(noted: Noted) = "op=${noted.op} started_ms=${millis(noted.startedNanos)} took_ms=${millis(noted.tookNanos)}"

    private fun millis(nanos: Long) = "%.1f".format(nanos / NANOS_PER_MS)

    private fun answers(noted: Noted) = noted.ended.others.joinToString("; ") { it.word }

    private fun missed(noted: Noted) = "${at(noted)} sends=${noted.ended.sends} answer=${answers(noted)}"

    private fun assertStatements(
        path: Path,
        mode: Mode,
        read: Long,
        written: Long,
    ) {
        if (mode == Mode.IMPAIRED) {
            (read to written) shouldBe (0L to 0L)
            return
        }
        val limit = path.statementsPerRead ?: return
        written shouldBe 0L
        read shouldBeInRange OPERATIONS.toLong()..limit * OPERATIONS
    }

    /** An applied command leaves its receipt and moves one approval: a new row, or the next revision and a transition. */
    private fun expectedEffects(
        path: Path,
        mode: Mode,
    ): Effects {
        val applied = mode == Mode.COLD || mode == Mode.WARM
        val done = OPERATIONS.toLong()
        return when {
            !applied -> Effects()
            path == Path.APPROVE -> Effects(approvals = done, approvalRevisions = done, receipts = done)
            path == Path.WITHDRAW -> Effects(approvalRevisions = done, receipts = done, transitions = done)
            else -> Effects()
        }
    }

    /** Rows and revisions of what an entry action can move; refusals may add audit rows, which grant nothing. */
    private data class Effects(
        val approvals: Long = 0,
        val approvalRevisions: Long = 0,
        val entries: Long = 0,
        val entryRevisions: Long = 0,
        val receipts: Long = 0,
        val transitions: Long = 0,
        val people: Long = 0,
    ) {
        val total get() = approvals + approvalRevisions + entries + entryRevisions + receipts + transitions + people

        operator fun minus(earlier: Effects) =
            Effects(
                approvals - earlier.approvals,
                approvalRevisions - earlier.approvalRevisions,
                entries - earlier.entries,
                entryRevisions - earlier.entryRevisions,
                receipts - earlier.receipts,
                transitions - earlier.transitions,
                people - earlier.people,
            )
    }

    /** One operation of a path in a mode; it answers how the operation ended. */
    private class EntryOperations(
        private val deployment: RegistryDeployment,
    ) {
        private val provider = deployment.createProvider("bench")
        private val lineage = deployment.lineage(provider.id, "bench-entry")
        private val sequence = AtomicInteger()

        /** Its principal still says super admin; the account no longer is one. */
        private val demoted: AuthenticatedPrincipal =
            RegistryContractFixtures.seedSuperAdmin(deployment.harness).also {
                deployment.harness.migrator.update("UPDATE public.users SET is_admin = FALSE WHERE id = ?", it.userId)
            }

        fun of(
            path: Path,
            mode: Mode,
        ): (RegistryContractReplica) -> Ended =
            when (path) {
                Path.RESOLVE -> resolve(mode)
                Path.RECHECK -> recheck(mode)
                Path.APPROVE -> { replica -> approveOnce(mode, replica) }
                Path.WITHDRAW -> withdraw(mode)
            }

        /** One send: [matched] says it was the end its mode is about, and [other] names the answer when it was not. */
        private fun once(
            matched: Boolean,
            other: () -> Answer,
        ): Ended = Ended(matched, sends = ONE_SEND, others = if (matched) emptyList() else listOf(other()))

        /** Denied: a person the client never admitted, which the release before this one denies as well. */
        private fun resolve(mode: Mode): (RegistryContractReplica) -> Ended {
            val stranger = deployment.biz.human(deployment.admin)
            val person = if (mode == Mode.DENIED) stranger else lineage.dependant.principalId
            return { replica ->
                val request = lineage.request
                val answer = replica.clientRegistry.resolve(request.clientId, request.audience, person, lineage.scope, request)
                val matched =
                    when (mode) {
                        Mode.COLD, Mode.WARM -> answer is ClientResolution.Resolved
                        Mode.DENIED -> answer is ClientResolution.Denied
                        Mode.IMPAIRED -> answer is ClientResolution.Unavailable
                    }
                once(matched) { Answer(answer.javaClass.simpleName) }
            }
        }

        private fun recheck(mode: Mode): (RegistryContractReplica) -> Ended {
            if (mode == Mode.DENIED) {
                deployment.r1.systemService
                    .withdrawEntry(deployment.superAdmin, provider.id, lineage.withdrawCommand())
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
            return { replica ->
                val answer = lineage.recheckOn(replica)
                val matched =
                    when (mode) {
                        Mode.COLD, Mode.WARM -> answer == RESOLVED
                        Mode.DENIED -> answer == "entry_approval_withdrawn"
                        Mode.IMPAIRED -> answer.startsWith("unavailable:")
                    }
                once(matched) { Answer(answer) }
            }
        }

        private fun approveOnce(
            mode: Mode,
            replica: RegistryContractReplica,
        ): Ended {
            val outcome = replica.systemService.approveEntry(actor(mode), provider.id, approval())
            return once(ended(mode, outcome)) { Answer.of(outcome) }
        }

        /**
         * Every withdrawal has an approval of its own, made beforehand. Cold and warm send the same command again, under
         * the same idempotency key, while the registry refuses it for time (#1405): nothing was applied, so that is safe.
         */
        private fun withdraw(mode: Mode): (RegistryContractReplica) -> Ended {
            val approved = ConcurrentLinkedQueue(List(OPERATIONS + WARM_UP) { approve() })
            val again = mode == Mode.COLD || mode == Mode.WARM
            return { replica ->
                val one = approved.remove()
                val actor = actor(mode)
                val command =
                    EntryWithdrawCommand(
                        expectedProviderRevision = provider.revision,
                        approvalId = one.approvalId,
                        expectedApprovalRevision = one.approvalRevision,
                        reason = "withdrawn by the benchmark",
                        idempotencyKey = UUID.randomUUID().toString(),
                    )
                val others = mutableListOf<Answer>()
                var matched = false
                var sends = 0
                var sendAgain = true
                while (sendAgain) {
                    val outcome = replica.systemService.withdrawEntry(actor, provider.id, command)
                    val answer = Answer.of(outcome)
                    sends++
                    matched = ended(mode, outcome)
                    if (!matched) others += answer
                    sendAgain = !matched && again && answer.outOfTime && sends < SENDS_AT_MOST
                }
                Ended(matched, sends, others)
            }
        }

        private fun approve(): EntryApprovalView =
            deployment.r1.systemService
                .approveEntry(deployment.superAdmin, provider.id, approval())
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>()
                .value

        private fun approval(): EntryApproveCommand =
            EntryApproveCommand(
                expectedProviderRevision = provider.revision,
                side = "business",
                kind = "browser",
                origin = "https://bench.example",
                redirect = "https://bench.example/cb/${sequence.incrementAndGet()}",
                idempotencyKey = UUID.randomUUID().toString(),
            )

        private fun actor(mode: Mode) = if (mode == Mode.DENIED) demoted else deployment.superAdmin

        private fun ended(
            mode: Mode,
            outcome: RegistryCommandOutcome<*>,
        ): Boolean =
            when (mode) {
                Mode.COLD, Mode.WARM -> outcome is RegistryCommandOutcome.Applied
                Mode.DENIED -> (outcome as? RegistryCommandOutcome.Rejected)?.status == HTTP_FORBIDDEN
                Mode.IMPAIRED -> (outcome as? RegistryCommandOutcome.Rejected)?.status == HTTP_UNAVAILABLE
            }

        fun effects(): Effects =
            Effects(
                approvals = deployment.count("public.auth_entry_approvals"),
                approvalRevisions = number("SELECT coalesce(sum(approval_revision), 0) FROM public.auth_entry_approvals"),
                entries = deployment.count("business_auth.client_entries"),
                entryRevisions = number("SELECT coalesce(sum(entry_revision), 0) FROM business_auth.client_entries"),
                receipts = deployment.count("public.auth_registry_commands"),
                transitions = deployment.count("public.write_transitions"),
                people = deployment.count("public.users") + deployment.count("business_auth.principals"),
            )

        fun bytes(): Long =
            number(
                "SELECT sum(pg_total_relation_size(t::regclass)) FROM unnest(ARRAY['public.auth_entry_approvals', " +
                    "'business_auth.client_entries', 'public.auth_registry_commands', 'public.auth_registry_audit', " +
                    "'public.write_transitions', 'public.write_fences']) t",
            )

        private fun number(sql: String): Long = requireNotNull(deployment.harness.migrator.queryForObject(sql, Long::class.java))
    }

    /** Runs [operation] [count] times on [workers] threads; one operation's latency covers all of its sends. */
    private fun timed(
        workers: Int,
        count: Int = OPERATIONS,
        operation: () -> Ended,
    ): Run {
        val latencies = ConcurrentLinkedQueue<Long>()
        val noted = ConcurrentLinkedQueue<Noted>()
        val left = AtomicInteger(count)
        val ordinal = AtomicInteger()
        val startedAt = System.nanoTime()
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val drain =
                Callable {
                    while (left.getAndDecrement() > 0) {
                        val op = ordinal.incrementAndGet()
                        val started = System.nanoTime()
                        val ended = operation()
                        val took = System.nanoTime() - started
                        latencies += took
                        noted += Noted(op, started - startedAt, took, ended)
                    }
                }
            List(workers) { pool.submit(drain) }.forEach { it.get(RUN_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        return Run(latencies.sorted(), noted.sortedBy { it.op })
    }

    /**
     * Holds the registry row on a connection of the test while [work] runs on another thread, and lets go once the command's
     * next transaction waits for that row (#1405): the first has run out of its own two seconds, and its refusal is answered.
     */
    private fun <T> withRegistryRowHeld(work: () -> T): T =
        harness.runtimeConnection().use { holder ->
            holder.autoCommit = false
            check(queryList(holder, RegistryDeployment.LOCK_SYSTEM_STATE).isNotEmpty()) { "No registry row to hold" }
            val holderPid = queryList(holder, "SELECT pg_backend_pid()").single().toInt()
            val running = CompletableFuture.supplyAsync(work)
            try {
                awaitRecheck(holderPid, running)
            } finally {
                holder.rollback()
            }
            running.get(RUN_SECONDS, TimeUnit.SECONDS)
        }

    /** Waits for the closing transaction, then for a younger one the same holder blocks: the recheck after the refusal. */
    private fun awaitRecheck(
        holderPid: Int,
        running: CompletableFuture<*>,
    ) {
        harness.onOwner { owner ->
            val closing = awaitWaiter(owner, holderPid, running) { true }
            awaitWaiter(owner, holderPid, running) { it.after(closing) }
        }
    }

    /** Polls the owner's view until a transaction waiting for the holder's row satisfies [isTheOne]; answers when it started. */
    private fun awaitWaiter(
        owner: JdbcTemplate,
        holderPid: Int,
        running: CompletableFuture<*>,
        isTheOne: (Timestamp) -> Boolean,
    ): Timestamp {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RECHECK_SECONDS)
        var started: Timestamp? = null
        while (started == null) {
            started = owner.queryForList(WAITING_FOR, holderPid).firstNotNullOfOrNull { it[XACT_START] as? Timestamp }?.takeIf(isTheOne)
            if (started == null) {
                check(!running.isDone) { "The withdrawal ended before the expected wait for the registry row: ${settled(running)}" }
                check(System.nanoTime() < deadline) { "No transaction waited for the registry row as expected within $RECHECK_SECONDS s" }
                Thread.sleep(OBSERVER_PAUSE_MS)
            }
        }
        return started
    }

    /** What an ended operation thread left: its value, or its failure. */
    private fun settled(running: CompletableFuture<*>): String = runCatching { running.join() }.fold({ it.toString() }, { it.toString() })

    private companion object {
        const val MAX_SQL_PER_LOOKUP = 5L
        const val OPERATIONS = 100
        const val CONCURRENCY = 16
        const val WARM_UP = 10
        const val RUN_SECONDS = 180L
        const val NANOS_PER_MS = 1_000_000.0
        const val PERCENT = 100
        const val MEDIAN = 50
        const val P95 = 95
        const val HTTP_FORBIDDEN = 403
        const val HTTP_UNAVAILABLE = 503
        const val ONE_WORKER = 1
        const val ONE_OPERATION = 1
        const val ONE_SEND = 1
        const val TWO_SENDS = 2
        const val POOL_HEADROOM = 2

        /** The most sends one operation gets; a fifth refusal is a miss. */
        const val SENDS_AT_MOST = 5
        const val NOTED_AT_MOST = 20
        const val RECHECK_SECONDS = 20L
        const val OBSERVER_PAUSE_MS = 10L
        const val TARGET_SCOPE_UNAVAILABLE = "target_scope_unavailable"

        /** The two answers the transition service gives once its own budget ended; nothing was applied. */
        val BUDGET_REASONS = setOf(TARGET_SCOPE_UNAVAILABLE, "metadata_unavailable")
        const val XACT_START = "xact_start"
        const val WAITING_FOR =
            "SELECT pid, xact_start FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND ? = ANY (pg_blocking_pids(pid))"
    }
}
