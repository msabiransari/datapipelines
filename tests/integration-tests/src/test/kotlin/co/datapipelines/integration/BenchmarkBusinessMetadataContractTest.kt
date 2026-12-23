package co.datapipelines.integration

import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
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
 * One hundred commands on four paths, one at a time and sixteen at once (#1292 A10). The numbers are recorded, one
 * `BENCHMARK_1292` line for each path; what is asserted is how many commands ended in which way.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BenchmarkBusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_benchmark_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    private enum class Path { COLD, WARM, DENIED, IMPAIRED }

    /** What one measured run did. */
    private class Tally {
        val latenciesNanos = ConcurrentLinkedQueue<Long>()
        val applied = AtomicInteger()
        val conflicts = AtomicInteger()
        val denied = AtomicInteger()
        val impaired = AtomicInteger()
        val other = AtomicInteger()
        val submitted: Int get() = latenciesNanos.size

        fun count(outcome: BusinessAdminOutcome) {
            val rejected = outcome as? BusinessAdminOutcome.Rejected
            when {
                outcome is BusinessAdminOutcome.Applied -> applied
                rejected?.reason == "authorization_revision_mismatch" -> conflicts
                rejected?.error == BusinessError.DENIED -> denied
                rejected?.reason == "definition_authority_unconfigured" -> impaired
                else -> other
            }.incrementAndGet()
        }

        fun percentileMs(percent: Int): Double {
            val sorted = latenciesNanos.sorted()
            return sorted[(sorted.size - 1) * percent / 100] / NANOS_PER_MS
        }
    }

    @Test
    fun `each path ends its commands the one way it should at both concurrencies`() {
        Path.entries.forEach { path ->
            listOf(1, CONCURRENCY).forEach { workers -> measure(path, workers) }
        }
    }

    @Test
    fun `shared login directory paths meet measurement targets at concurrency 1 and 16 (#1337 §11_2)`() {
        DirectoryPath.entries.forEach { path ->
            listOf(1, CONCURRENCY).forEach { workers ->
                // r3 D6: cold is a fresh pool and no warm-up; warm is the same workload after WARM_UP operations.
                DirectoryMode.entries.forEach { mode -> measureDirectory(path, workers, mode) }
            }
        }
    }

    @Test
    fun `tenant assignment grant and resolve paths at concurrency 1 and 16`() {
        val benchmark = TenantAssignmentBenchmark(harness, WARM_UP, COMMANDS, ::timedRuns)
        TenantAssignmentBenchmark.Path.entries.forEach { path ->
            listOf(1, CONCURRENCY).forEach { workers -> benchmark.measure(path, workers) }
        }
    }

    private enum class DirectoryPath { FIRST_PROVISIONING, RETURNING_BOUND, CONFLICTING_RESERVATION, UNAVAILABLE_HOLD }

    private enum class DirectoryMode { COLD, WARM }

    private fun measureDirectory(
        path: DirectoryPath,
        workers: Int,
        mode: DirectoryMode,
    ) {
        harness.reset()
        // Seeded through another replica, so the measured pool of a cold run has served nothing yet.
        harness.openReplica().use { seedDirectory(path, it.systemUserService()) }
        harness.openReplica(poolSize = workers + 2).use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val runOne = directoryOperation(path, replica.systemUserService(), workers)
            if (mode == DirectoryMode.WARM) repeat(WARM_UP) { runOne() }
            val bytesBefore = directoryBytes(biz)
            val effectsBefore = directoryEffects(biz)
            replica.statements.reset()
            val attempts = AtomicInteger()
            val matched = AtomicInteger()
            val sorted =
                timedRuns(workers) {
                    attempts.incrementAndGet()
                    if (runOne()) matched.incrementAndGet()
                }
            println(
                "BENCHMARK_1337 path=${path.name.lowercase()} mode=${mode.name.lowercase()} concurrency=$workers ops=$COMMANDS " +
                    "attempts=${attempts.get()} matched=${matched.get()} " +
                    "statements_read=${replica.statements.read.get()} statements_written=${replica.statements.written.get()} " +
                    "effects=${directoryEffects(biz) - effectsBefore} bytes=${directoryBytes(biz) - bytesBefore} " +
                    "median_ms=${"%.2f".format(percentileMs(sorted, MEDIAN))} p95_ms=${"%.2f".format(percentileMs(sorted, P95))}",
            )
            withClue("BENCHMARK_1337 $path $mode at $workers") {
                attempts.get() shouldBe COMMANDS
                matched.get() shouldBe COMMANDS
            }
        }
    }

    /** Rows the four paths can add: people, login addresses, credentials and directory audit rows. */
    private fun directoryEffects(biz: BusinessContractScenario): Long =
        biz.number(
            "SELECT (SELECT count(*) FROM public.users) + (SELECT count(*) FROM public.auth_identities) + " +
                "(SELECT count(*) FROM public.auth_identity_bindings) + (SELECT count(*) FROM public.auth_directory_audit)",
        )

    private fun seedDirectory(
        path: DirectoryPath,
        users: UserService,
    ) {
        val fixed = benchCredential("bench-fixed-sub")
        when (path) {
            DirectoryPath.FIRST_PROVISIONING -> Unit
            DirectoryPath.UNAVAILABLE_HOLD -> harness.migrator.update(HOLD_DIRECTORY)
            else -> users.claimFederatedLogin(BENCH_EMAIL, "Fixed", null, "idp-example", fixed.subject, fixed)
        }
    }

    /** One operation of [path]; it answers whether the outcome was the one the path is about. */
    private fun directoryOperation(
        path: DirectoryPath,
        users: UserService,
        workers: Int,
    ): () -> Boolean {
        val sequence = AtomicInteger()
        val fixed = benchCredential("bench-fixed-sub")
        return {
            val n = sequence.incrementAndGet()
            val email = "bench-$workers-$n@example.test"
            when (path) {
                DirectoryPath.FIRST_PROVISIONING -> {
                    users.claimFederatedLogin(email, "Bench", null, "idp-example", "sub-$email", benchCredential("sub-$email")).created
                }

                DirectoryPath.RETURNING_BOUND -> {
                    !users.refreshReturningFederated(fixed, "Fixed $n", null).created
                }

                DirectoryPath.CONFLICTING_RESERVATION -> {
                    refusalOf { users.createLocalAccount(BENCH_EMAIL, "Dup") } is DirectoryReservationConflictException
                }

                DirectoryPath.UNAVAILABLE_HOLD -> {
                    refusalOf { users.createLocalAccount(email, "Held") } is DirectoryUnavailableException
                }
            }
        }
    }

    private fun refusalOf(command: () -> Unit): Throwable? = runCatching(command).exceptionOrNull()

    /** Runs [operation] [COMMANDS] times on [workers] threads and answers the sorted latencies in nanoseconds. */
    private fun timedRuns(
        workers: Int,
        operation: () -> Unit,
    ): List<Long> {
        val latencies = ConcurrentLinkedQueue<Long>()
        val left = AtomicInteger(COMMANDS)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val drain =
                Callable {
                    while (left.getAndDecrement() > 0) {
                        val started = System.nanoTime()
                        operation()
                        latencies += System.nanoTime() - started
                    }
                }
            List(workers) { pool.submit(drain) }.forEach { it.get(RUN_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        return latencies.sorted()
    }

    private fun percentileMs(
        sorted: List<Long>,
        percent: Int,
    ) = sorted[(sorted.size - 1) * percent / PERCENT] / NANOS_PER_MS

    private fun benchCredential(subject: String) =
        VerifiedCredentialInput(BENCH_PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, "https://idp.example", subject)

    private fun directoryBytes(biz: BusinessContractScenario): Long =
        biz.number(
            "SELECT sum(pg_total_relation_size(c.oid)) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = 'public' AND c.relname IN (" +
                "'auth_identities','auth_identity_bindings','auth_directory_audit','users')",
        )

    private fun measure(
        path: Path,
        workers: Int,
    ) {
        harness.reset()
        val admin = harness.openReplica().use { BusinessContractScenario(harness, it).administrator() }
        harness.openReplica(poolSize = workers + 2).use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            if (path == Path.WARM) repeat(WARM_UP) { biz.applied(newPerson(), admin) }
            val caller = if (path == Path.DENIED) UUID.randomUUID() else admin
            val command = { if (path == Path.IMPAIRED) newCustomRole() else newPerson() }
            val bytesBefore = storedBytes(biz)
            replica.statements.reset()

            val tally = run(workers) { send(replica, command(), caller) }

            val read = replica.statements.read.get()
            val written = replica.statements.written.get()
            report(path, workers, tally, "statements_read=$read statements_written=$written bytes=${storedBytes(biz) - bytesBefore}")
            assertCounts(path, workers, tally)
        }
    }

    private fun newPerson() = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)

    private fun newCustomRole() = UUID.randomUUID().let { BusinessAdminCommand.CreateCustomRole(it, "custom.${it.toString().take(8)}") }

    /** Reads the revision like a client would and sends once; a lost race is the caller's to repeat. */
    private fun send(
        replica: BusinessContractReplica,
        command: BusinessAdminCommand,
        caller: UUID,
    ): BusinessAdminOutcome {
        val revision = requireNotNull(replica.repositories.installation.findInstallation()).authorizationRevision
        return BusinessContractScenario(harness, replica).send(command, ContractSender(caller, revision = revision))
    }

    /** [COMMANDS] commands end for good; one that met a newer revision is submitted again and counts as a conflict. */
    private fun run(
        workers: Int,
        attempt: () -> BusinessAdminOutcome,
    ): Tally {
        val tally = Tally()
        val left = AtomicInteger(COMMANDS)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val running =
                List(workers) {
                    pool.submit(
                        Callable {
                            while (left.getAndDecrement() > 0) finish(tally, attempt)
                        },
                    )
                }
            running.forEach { it.get(RUN_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        return tally
    }

    private fun finish(
        tally: Tally,
        attempt: () -> BusinessAdminOutcome,
    ) {
        do {
            val started = System.nanoTime()
            val outcome = attempt()
            tally.latenciesNanos += System.nanoTime() - started
            tally.count(outcome)
        } while ((outcome as? BusinessAdminOutcome.Rejected)?.reason == "authorization_revision_mismatch")
    }

    private fun storedBytes(biz: BusinessContractScenario): Long =
        biz.number(
            "SELECT sum(pg_total_relation_size(c.oid)) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                "WHERE n.nspname = 'business_auth' AND c.relkind = 'r'",
        )

    private fun report(
        path: Path,
        workers: Int,
        tally: Tally,
        storage: String,
    ) {
        println(
            "BENCHMARK_1292 path=${path.name.lowercase()} concurrency=$workers submitted=${tally.submitted} " +
                "applied=${tally.applied} conflicts=${tally.conflicts} denied=${tally.denied} impaired=${tally.impaired} " +
                "other=${tally.other} $storage median_ms=${"%.2f".format(tally.percentileMs(50))} " +
                "p95_ms=${"%.2f".format(tally.percentileMs(95))}",
        )
    }

    private fun assertCounts(
        path: Path,
        workers: Int,
        tally: Tally,
    ) {
        withClue("$path at $workers") {
            val ended =
                when (path) {
                    Path.COLD, Path.WARM -> tally.applied
                    Path.DENIED -> tally.denied
                    Path.IMPAIRED -> tally.impaired
                }
            ended.get() shouldBe COMMANDS
            tally.other.get() shouldBe 0
            ended.get() + tally.conflicts.get() shouldBe tally.submitted
            if (workers == 1) tally.conflicts.get() shouldBe 0
        }
    }

    private companion object {
        const val COMMANDS = 100
        const val CONCURRENCY = 16
        const val WARM_UP = 10
        const val RUN_SECONDS = 180L
        const val NANOS_PER_MS = 1_000_000.0
        const val PERCENT = 100
        const val MEDIAN = 50
        const val P95 = 95
        const val BENCH_EMAIL = "bench-fixed@example.test"
        val BENCH_PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val HOLD_DIRECTORY = "UPDATE public.auth_directory_readiness SET phase = 'HELD', hold_reason = 'benchmark_hold'"
    }
}
