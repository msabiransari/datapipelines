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
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One hundred operations of an entry resolve, a recheck, an approval and a withdrawal (#1338), one at a time and sixteen
 * at once. One `BENCHMARK_1338` line is printed for each run; what is asserted is how every operation ended, how many
 * statements it took and what it left behind, never a time.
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

    private class Run(
        val sortedNanos: List<Long>,
        val matched: Int,
    ) {
        fun percentileMs(percent: Int) = "%.2f".format(sortedNanos[(sortedNanos.size - 1) * percent / PERCENT] / NANOS_PER_MS)
    }

    @Test
    fun `every path ends its operations the one way it should, within its statements and effects`() {
        Path.entries.forEach { path ->
            listOf(1, CONCURRENCY).forEach { workers -> Mode.entries.forEach { mode -> measure(path, mode, workers) } }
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
            if (mode == Mode.WARM) repeat(WARM_UP) { operation(replica) shouldBe true }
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
                    "median_ms=${run.percentileMs(MEDIAN)} p95_ms=${run.percentileMs(P95)}",
            )
            withClue("$path $mode at $workers") {
                (run.sortedNanos.size to run.matched) shouldBe (OPERATIONS to OPERATIONS)
                assertStatements(path, mode, read, written)
                left shouldBe expectedEffects(path, mode)
            }
        }
    }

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

    /** One operation of a path in a mode; it answers whether the outcome was the one the mode is about. */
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
        ): (RegistryContractReplica) -> Boolean =
            when (path) {
                Path.RESOLVE -> resolve(mode)
                Path.RECHECK -> recheck(mode)
                Path.APPROVE -> { replica -> ended(mode, replica.systemService.approveEntry(actor(mode), provider.id, approval())) }
                Path.WITHDRAW -> withdraw(mode)
            }

        /** Denied: a person the client never admitted, which the release before this one denies as well. */
        private fun resolve(mode: Mode): (RegistryContractReplica) -> Boolean {
            val stranger = deployment.biz.human(deployment.admin)
            val person = if (mode == Mode.DENIED) stranger else lineage.dependant.principalId
            return { replica ->
                val request = lineage.request
                val answer = replica.clientRegistry.resolve(request.clientId, request.audience, person, lineage.scope, request)
                when (mode) {
                    Mode.COLD, Mode.WARM -> answer is ClientResolution.Resolved
                    Mode.DENIED -> answer is ClientResolution.Denied
                    Mode.IMPAIRED -> answer is ClientResolution.Unavailable
                }
            }
        }

        private fun recheck(mode: Mode): (RegistryContractReplica) -> Boolean {
            if (mode == Mode.DENIED) {
                deployment.r1.systemService
                    .withdrawEntry(deployment.superAdmin, provider.id, lineage.withdrawCommand())
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            }
            return { replica ->
                val answer = lineage.recheckOn(replica)
                when (mode) {
                    Mode.COLD, Mode.WARM -> answer == RESOLVED
                    Mode.DENIED -> answer == "entry_approval_withdrawn"
                    Mode.IMPAIRED -> answer.startsWith("unavailable:")
                }
            }
        }

        /** Every withdrawal has an approval of its own, made beforehand. */
        private fun withdraw(mode: Mode): (RegistryContractReplica) -> Boolean {
            val approved = ConcurrentLinkedQueue(List(OPERATIONS + WARM_UP) { approve() })
            return { replica ->
                val one = approved.remove()
                val command =
                    EntryWithdrawCommand(
                        expectedProviderRevision = provider.revision,
                        approvalId = one.approvalId,
                        expectedApprovalRevision = one.approvalRevision,
                        reason = "withdrawn by the benchmark",
                        idempotencyKey = UUID.randomUUID().toString(),
                    )
                ended(mode, replica.systemService.withdrawEntry(actor(mode), provider.id, command))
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

    /** Runs [operation] [OPERATIONS] times on [workers] threads. */
    private fun timed(
        workers: Int,
        operation: () -> Boolean,
    ): Run {
        val latencies = ConcurrentLinkedQueue<Long>()
        val matched = AtomicInteger()
        val left = AtomicInteger(OPERATIONS)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val drain =
                Callable {
                    while (left.getAndDecrement() > 0) {
                        val started = System.nanoTime()
                        if (operation()) matched.incrementAndGet()
                        latencies += System.nanoTime() - started
                    }
                }
            List(workers) { pool.submit(drain) }.forEach { it.get(RUN_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        return Run(latencies.sorted(), matched.get())
    }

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
    }
}
