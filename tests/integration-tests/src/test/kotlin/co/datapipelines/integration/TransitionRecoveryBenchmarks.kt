package co.datapipelines.integration

import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Measured workloads for [WriteRecoveryContractTest] (#1286 §Gates "Controlled adapters"). One request is one access
 * transition begun on its own session, which holds one admitted, unsettled write: every request closes a fence,
 * records one decision and waits for recovery. 100 requests per workload, spread over 1 or 16 concurrent clients
 * (#1285's convention); "cold" is a fresh instance, "warm" the same instance after one identical workload; "impaired"
 * runs its first tick against an unreachable writer. The baseline is the same-choice no-op begin.
 */
internal class TransitionRecoveryBenchmarks(
    harness: TransitionRecoveryHarness,
) {
    private val harness: TransitionRecoveryHarness = harness

    data class Result(
        val label: String,
        val requests: Int,
        val clients: Int,
        val medianMs: Double,
        val p95Ms: Double,
        val throughputPerSecond: Double,
        val ticks: Int,
        val writerAttempts: Int,
        val deferred: Int,
        val maxClaimedPerTick: Int,
        val maxConcurrent: Int,
        val maxBacklogAgeMs: Long,
        val maxOverrunMs: Long,
        val durableBytes: Long,
        val transitionRowBytes: Double,
        val duplicateExchanges: Int,
        val lostTransitions: Int,
    )

    fun runAll(): List<Result> {
        val results =
            listOf(
                baseline(),
                run("1-client-cold", clients = 1, warm = false, impaired = false),
                run("1-client-warm", clients = 1, warm = true, impaired = false),
                run("16-client-cold", clients = CLIENTS, warm = false, impaired = false),
                run("16-client-warm", clients = CLIENTS, warm = true, impaired = false),
                run("16-client-impaired", clients = CLIENTS, warm = false, impaired = true),
            )
        val text = results.joinToString("\n") { it.toString() }
        println("1286 write recovery measurements:\n$text")
        File("build").mkdirs()
        File("build/write-recovery-benchmarks.txt").writeText(text + "\n")
        return results
    }

    private fun baseline(): Result {
        harness.reset()
        return harness.instance().use { instance ->
            val context = harness.browser()
            val started = System.nanoTime()
            val latencies =
                (1..REQUESTS).map {
                    timed { instance.transitions.begin(harness.switch("noop-$it").copy(targetRef = "tenant-1"), context) }.second
                }
            summarize("baseline-same-choice", 1, latencies, started, Drain())
        }
    }

    private fun run(
        label: String,
        clients: Int,
        warm: Boolean,
        impaired: Boolean,
    ): Result {
        harness.reset()
        val first = if (impaired) harness.instance(writerControls = unreachable()) else harness.instance()
        return first.use { instance ->
            if (warm) {
                workload(instance, clients, "warmup")
                drain(instance)
                harness.reset()
            }
            val started = System.nanoTime()
            val latencies = workload(instance, clients, label)
            val drained =
                if (impaired) {
                    val impairedTick = instance.runtime.tick()
                    harness.instance().use { healthy -> drain(healthy).plus(impairedTick) }
                } else {
                    drain(instance)
                }
            summarize(label, clients, latencies, started, drained)
        }
    }

    /** Seeds one session per request, admits one write on it, then times the transition begins over [clients] threads. */
    private fun workload(
        instance: TransitionInstance,
        clients: Int,
        label: String,
    ): List<Double> {
        val sessions = (1..REQUESTS).map { UUID.randomUUID() }
        sessions.forEachIndexed { i, sid ->
            val grant = "grant-$label-$i"
            val fences = harness.base.defaultFences(sessionId = sid, grantId = grant)
            harness.base.seedLiveGrant(grantId = grant, subjectId = "user-1", sessionId = sid, fenceTargets = fences)
            instance.spring.store.provisionFences(fences.map(harness.base.digests::fenceKey))
            instance.spring.store
                .admit(harness.base.buildCommand(retryKey = "$label-$i", grantId = grant, sessionId = sid, fenceTargets = fences))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
        val pool = Executors.newFixedThreadPool(clients)
        val start = CountDownLatch(1)
        try {
            val futures =
                sessions.mapIndexed { i, sid ->
                    pool.submit(
                        Callable {
                            start.await()
                            timed { instance.transitions.begin(harness.switch("$label-switch-$i", sid), harness.browser(sid)) }
                        },
                    )
                }
            start.countDown()
            return futures.map { future ->
                val (outcome, ms) = future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                outcome.shouldBeInstanceOf<TransitionOutcome.Pending>()
                ms
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun drain(instance: TransitionInstance): Drain {
        var drain = Drain()
        repeat(MAX_TICKS) {
            if (harness.metadataCount("write_transitions", "state = 'pending'") == 0L) return drain
            harness.expediteAll()
            drain = drain.plus(instance.runtime.tick())
        }
        return drain
    }

    private fun summarize(
        label: String,
        clients: Int,
        latencies: List<Double>,
        startedNanos: Long,
        drain: Drain,
    ): Result {
        val elapsedSeconds = (System.nanoTime() - startedNanos) / NANOS_PER_SECOND
        val sorted = latencies.sorted()
        return Result(
            label = label,
            requests = latencies.size,
            clients = clients,
            medianMs = sorted[sorted.size / 2],
            p95Ms = sorted[(sorted.size * P95).toInt().coerceAtMost(sorted.size - 1)],
            throughputPerSecond = latencies.size / elapsedSeconds,
            ticks = drain.ticks,
            writerAttempts = drain.writerCalls,
            deferred = drain.deferred,
            maxClaimedPerTick = drain.maxClaimed,
            maxConcurrent = drain.maxConcurrent,
            maxBacklogAgeMs = drain.maxBacklog,
            maxOverrunMs = drain.maxOverrun,
            durableBytes = durableBytes(),
            transitionRowBytes = rowBytes(),
            duplicateExchanges =
                harness.issuance.grants
                    .groupBy { it.transitionId }
                    .count { it.value.size > 1 },
            lostTransitions =
                if (label.startsWith(
                        "baseline",
                    )
                ) {
                    0
                } else {
                    harness.metadataCount("write_transitions", "state = 'pending'").toInt()
                },
        )
    }

    private fun durableBytes(): Long =
        harness.base.metadataAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt
                    .executeQuery(
                        "SELECT sum(pg_total_relation_size(t::regclass)) FROM unnest(" +
                            "ARRAY['write_transitions', 'write_transition_fences', 'write_transition_decisions', " +
                            "'write_recovery_work', 'write_restore_holds', 'write_hold_permits']) t",
                    ).use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
            }
        }

    private fun rowBytes(): Double =
        harness.base.metadataAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT coalesce(avg(pg_column_size(t.*)), 0) FROM write_transitions t").use { rs ->
                    rs.next()
                    rs.getDouble(1)
                }
            }
        }

    private fun unreachable() = WriterFixtureControls().apply { physicalJdbcUrl = "jdbc:postgresql://127.0.0.1:9/unreachable" }

    private fun <T> timed(block: () -> T): Pair<T, Double> {
        val started = System.nanoTime()
        val value = block()
        return value to (System.nanoTime() - started) / NANOS_PER_MILLI
    }

    /** What the drain's ticks did, summed. */
    data class Drain(
        val ticks: Int = 0,
        val writerCalls: Int = 0,
        val deferred: Int = 0,
        val maxClaimed: Int = 0,
        val maxConcurrent: Int = 0,
        val maxBacklog: Long = 0,
        val maxOverrun: Long = 0,
    ) {
        fun plus(report: co.datapipelines.application.transition.WriteRecoveryTickReport) =
            Drain(
                ticks = ticks + 1,
                writerCalls = writerCalls + report.writerCalls,
                deferred = deferred + report.deferred,
                maxClaimed = maxOf(maxClaimed, report.claimed),
                maxConcurrent = maxOf(maxConcurrent, report.maxConcurrent),
                maxBacklog = maxOf(maxBacklog, report.oldestPendingAgeMs ?: 0L, report.oldestTransitionAgeMs ?: 0L),
                maxOverrun = maxOf(maxOverrun, report.overrunMs),
            )
    }

    private companion object {
        const val REQUESTS = 100
        const val CLIENTS = 16
        const val MAX_TICKS = 60
        const val TIMEOUT_SECONDS = 60L
        const val P95 = 0.95
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val NANOS_PER_MILLI = 1_000_000.0
    }
}
