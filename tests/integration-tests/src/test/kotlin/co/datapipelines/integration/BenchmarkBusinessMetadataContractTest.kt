package co.datapipelines.integration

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
    }
}
