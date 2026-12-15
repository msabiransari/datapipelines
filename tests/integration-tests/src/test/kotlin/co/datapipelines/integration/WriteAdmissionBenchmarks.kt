package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Single-client, 16-client, and impaired-recovery benchmark runner for [WriteAdmissionContractTest]. */
internal class WriteAdmissionBenchmarks(
    contractHarness: WriteAdmissionContractHarness,
) {
    private val harness = contractHarness

    data class BenchmarkStats(
        val label: String,
        val requests: Int,
        val leases: Int,
        val receipts: Long,
        val effects: Long,
        val storageBytes: Long,
        val throughput: Double,
        val medianMs: Double,
        val p95Ms: Double,
        val deadlineOverruns: Int,
        val duplicateEffects: Int,
    )

    fun runWorkload(
        label: String,
        clients: Int,
        ops: Int,
    ): BenchmarkStats {
        harness.resetAllState()
        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        return harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer ->
                executeConcurrentOps(spring, writer, label, clients, ops)
            }
        }
    }

    fun runImpairedRecoveryWorkload(): BenchmarkStats {
        harness.resetAllState()
        val fences = harness.defaultFences()
        harness.seedLiveGrant(
            grantId = "grant-1",
            subjectId = "user-1",
            sessionId = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            fenceTargets = fences,
        )
        return harness.createApplicationContext().use { spring ->
            spring.store.provisionFences(fences.map(harness.digests::fenceKey))
            harness.createWriterFixture(spring).use { writer -> executeImpairedRecovery(spring, writer) }
        }
    }

    private fun executeConcurrentOps(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
        label: String,
        clients: Int,
        ops: Int,
    ): BenchmarkStats {
        val latenciesMs = DoubleArray(ops)
        val overruns = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(clients)
        val startAll = System.nanoTime()
        try {
            val futures =
                (0 until ops).map { idx ->
                    pool.submit {
                        val t0 = System.nanoTime()
                        val deadline = Instant.now().plusSeconds(30)
                        val cmd = harness.buildCommand(retryKey = "$label-op-$idx", payloadValue = "val-$idx", deadline = deadline)
                        val adm =
                            spring.store
                                .admit(cmd)
                                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        writer
                            .executeBlocking(adm) { conn, rec -> harness.applySettingsChange(conn, rec, "bench_$idx", "val-$idx") }
                            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
                        if (Instant.now().isAfter(deadline)) overruns.incrementAndGet()
                        latenciesMs[idx] = (System.nanoTime() - t0) / 1_000_000.0
                    }
                }
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
        return buildStats(label, ops, startAll, latenciesMs, overruns.get())
    }

    private fun executeImpairedRecovery(
        spring: WriteAdmissionContractHarness.SpringHarness,
        writer: SettledWriteTestFixture,
    ): BenchmarkStats {
        val ops = 20
        val latencies = DoubleArray(ops)
        val start = System.nanoTime()
        val admitted =
            (0 until ops).map { idx ->
                spring.store
                    .admit(harness.buildCommand(retryKey = "impaired-$idx", payloadValue = "v-$idx"))
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            }
        harness.writerAdminConnection().use { c ->
            c.createStatement().use { it.execute("GRANT SELECT ON dp_settlement.receipts TO dp_settlement_runtime") }
        }
        for (rec in admitted) {
            writer
                .executeBlocking(rec) { conn, r -> harness.applySettingsChange(conn, r, "imp_${r.decisionId}", "no") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
        }
        harness.countWriterTable("app_settings") shouldBe 0L
        harness.reinstallCleanWriterSettlement()
        harness.reactivate(writer)
        admitted.forEachIndexed { idx, rec ->
            val t0 = System.nanoTime()
            writer
                .executeBlocking(rec) { conn, r -> harness.applySettingsChange(conn, r, "imp_$idx", "yes") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            latencies[idx] = (System.nanoTime() - t0) / 1_000_000.0
        }
        return buildStats("impaired-recovery", ops, start, latencies, 0)
    }

    private fun buildStats(
        label: String,
        ops: Int,
        startAllNanos: Long,
        latenciesMs: DoubleArray,
        overruns: Int,
    ): BenchmarkStats {
        val elapsedSec = (System.nanoTime() - startAllNanos) / 1_000_000_000.0
        val sorted = latenciesMs.sorted()
        val receipts = harness.countWriterTable("dp_settlement.receipts", "outcome = 'committed'")
        val effects = harness.countWriterTable("app_settings")
        val audits = harness.countWriterTable("domain_audit", "outcome = 'applied'")
        return BenchmarkStats(
            label = label,
            requests = ops,
            leases = harness.leaseCounter.get(),
            receipts = receipts,
            effects = effects,
            storageBytes = queryTotalStorageBytes(),
            throughput = ops / elapsedSec,
            medianMs = sorted[ops / 2],
            p95Ms = sorted[(ops * 95 / 100).coerceAtMost(ops - 1)],
            deadlineOverruns = overruns,
            duplicateEffects = (audits - effects).toInt().coerceAtLeast(0),
        )
    }

    private fun queryTotalStorageBytes(): Long {
        val metaBytes =
            harness.metadataAdminConnection().use { conn ->
                conn.createStatement().use { stmt ->
                    stmt
                        .executeQuery(
                            "SELECT pg_total_relation_size('public.write_fences') + " +
                                "pg_total_relation_size('public.write_admissions') + " +
                                "pg_total_relation_size('public.write_admission_fences')",
                        ).use { rs ->
                            rs.next()
                            rs.getLong(1)
                        }
                }
            }
        val writerBytes =
            harness.writerAdminConnection().use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT pg_total_relation_size('dp_settlement.receipts')").use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }
        return metaBytes + writerBytes
    }
}
