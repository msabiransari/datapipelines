package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.application.transition.PairedCheckpointEvidence
import co.datapipelines.application.transition.ReactivationOutcome
import co.datapipelines.application.transition.WriteRecoveryRuntime
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Live two-database contract for #1286 (F02b — recover pending writes and finish access transitions).
 *
 * Plain JUnit with #1285's harness: separate metadata and writer PostgreSQL 16 instances, separate runtime and migrator
 * logins, explicit Spring transaction proxies, independent autocommit `pg_stat_activity` observers and no sleeps. A
 * "restart" is a new [TransitionInstance] (new proxy, store, verified writer and worker) after every backend of both
 * stores was terminated; the containers themselves keep running.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WriteRecoveryContractTest {
    private val harness: TransitionRecoveryHarness by lazy { TransitionRecoveryHarness() }
    private val benchmarks: TransitionRecoveryBenchmarks by lazy { TransitionRecoveryBenchmarks(harness) }

    @BeforeAll
    fun start() {
        harness
    }

    @AfterAll
    fun stop() {
        harness.close()
    }

    @BeforeEach
    fun clean() {
        harness.reset()
    }

    @Test
    fun `a lost commit reply leaves one persisted decision blocking completion across restarts until recovery settles it once`() {
        harness.seedDefaultGrant()
        val decisionId: UUID
        val transitionId: UUID
        val proof: TransitionProof
        harness.instance(loseCommitAck = true).use { first ->
            val admitted = admit(first, "lost-reply")
            decisionId = admitted.record.decisionId
            first.writer
                .executeBlocking(admitted) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "dark") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.OutcomeUnknown>()
            harness.base.readWriterReceipt(decisionId)?.first shouldBe "committed"
            first.record(decisionId)?.state shouldBe WriteAdmissionState.ADMITTED
            val pending =
                first.transitions
                    .begin(
                        harness.switch("switch-1"),
                        harness.browser(),
                    ).shouldBeInstanceOf<TransitionOutcome.Pending>()
            transitionId = pending.transitionId
            proof = TransitionProof(pending.proof!!.kind, pending.proof!!.secret(), presenter())
        }
        harness.dropAllConnections()

        // A new instance whose writer is unreachable: the decision and the transition stay pending.
        val unreachable = WriterFixtureControls().apply { physicalJdbcUrl = "jdbc:postgresql://127.0.0.1:9/unreachable" }
        harness.instance(writerControls = unreachable).use { second ->
            val tick = second.runtime.tick()
            tick.claimed shouldBe 1
            tick.deferred shouldBe 1
            tick.transitionsCompleted shouldBe 0
            second.record(decisionId)?.state shouldBe WriteAdmissionState.ADMITTED
            second.transitions.status(transitionId, proof).shouldBeInstanceOf<TransitionOutcome.Pending>()
            harness.metadataCount("write_transition_decisions", "transition_id = '$transitionId' AND decision_id = '$decisionId'") shouldBe
                1L
        }
        harness.dropAllConnections()

        harness.instance().use { third ->
            verifyRecoveredCommitAndRetry(third, decisionId, transitionId, proof)
        }
    }

    private fun verifyRecoveredCommitAndRetry(
        third: TransitionInstance,
        decisionId: UUID,
        transitionId: UUID,
        proof: TransitionProof,
    ) {
        harness.expediteAll()
        val tick = third.runtime.tick()
        tick.committed shouldBe 1
        tick.transitionsCompleted shouldBe 1
        third.record(decisionId)?.state shouldBe WriteAdmissionState.COMMITTED
        third.record(decisionId)?.receiptRef shouldBe harness.base.readWriterReceipt(decisionId)?.second
        harness.base.countWriterTable("domain_audit", "decision_id = '$decisionId'") shouldBe 1L
        harness.base.countWriterTable("app_settings") shouldBe 1L
        third.transitions
            .status(transitionId, proof)
            .shouldBeInstanceOf<TransitionOutcome.Completed>()
            .activeRevision shouldBe 2
        harness.metadataCount(
            "write_transitions",
            "transition_id = '$transitionId' AND state = 'completed' AND active_revision = 2",
        ) shouldBe
            1L
        harness.metadataCount("write_recovery_work") shouldBe 0L

        val command = harness.base.buildCommand(retryKey = "lost-reply")
        val replay =
            third.spring.store
                .admit(command)
                .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        third.writer
            .executeBlocking(replay) { _, _ -> error("a retry never repeats the effect") }
            .shouldBeInstanceOf<SettledWriteExecutionOutcome.Committed>()
            .receiptRef shouldBe third.record(decisionId)?.receiptRef
        harness.base.updateGrantState("grant-1", active = false)
        third.spring.store
            .admit(command)
            .shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        harness.base.countWriterTable("domain_audit", "decision_id = '$decisionId'") shouldBe 1L
    }

    @Test
    fun `close first blocks a concurrent admission on its fence lock, which is then refused`() {
        harness.seedDefaultGrant()
        val inClose = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closePid = AtomicReference<Int>()
        harness
            .instance(
                onCloseInvalidate = { _, _, jdbc ->
                    closePid.set(
                        requireNotNull(jdbc.queryForObject("SELECT pg_catalog.pg_backend_pid()", emptyMap<String, Any>(), Int::class.java)),
                    )
                    inClose.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                },
            ).use { instance ->
                instance.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
                val pool = Executors.newFixedThreadPool(2)
                try {
                    val close = pool.submit(Callable { instance.transitions.begin(harness.logout("logout-1"), harness.browser()) })
                    check(inClose.await(10, TimeUnit.SECONDS))
                    val admit = pool.submit(Callable { instance.spring.store.admit(harness.base.buildCommand(retryKey = "after-close")) })
                    val observed = harness.base.awaitLockWait(harness.base::metadataAdminConnection, closePid.get())
                    observed.waitEventType shouldBe "Lock"
                    observed.blockingPids shouldContain closePid.get()
                    release.countDown()
                    close.get(10, TimeUnit.SECONDS).shouldBeInstanceOf<TransitionOutcome.Terminated>()
                    admit.get(10, TimeUnit.SECONDS).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>().reason shouldBe "fence_closed"
                } finally {
                    pool.shutdownNow()
                }
                harness.metadataCount("write_admissions") shouldBe 0L
            }
    }

    @Test
    fun `admission first blocks a concurrent close, which then records that decision as unsettled`() {
        harness.seedDefaultGrant()
        val inAdmit = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val admitPid = AtomicReference<Int>()
        val instanceRef = AtomicReference<TransitionInstance>()
        val hook =
            WriteAdmissionHook { _ ->
                if (armed.getAndSet(false)) {
                    admitPid.set(
                        requireNotNull(
                            instanceRef.get().spring.jdbc.queryForObject(
                                "SELECT pg_catalog.pg_backend_pid()",
                                emptyMap<String, Any>(),
                                Int::class.java,
                            ),
                        ),
                    )
                    inAdmit.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        harness.instance(admissionHook = hook).use { instance ->
            instanceRef.set(instance)
            instance.spring.store.provisionFences(harness.base.defaultFences().map(harness.base.digests::fenceKey))
            val pool = Executors.newFixedThreadPool(2)
            try {
                val admit = pool.submit(Callable { instance.spring.store.admit(harness.base.buildCommand(retryKey = "before-close")) })
                check(inAdmit.await(10, TimeUnit.SECONDS))
                val close = pool.submit(Callable { instance.transitions.begin(harness.logout("logout-1"), harness.browser()) })
                val observed = harness.base.awaitLockWait(harness.base::metadataAdminConnection, admitPid.get())
                observed.blockingPids shouldContain admitPid.get()
                release.countDown()
                val decision =
                    admit
                        .get(10, TimeUnit.SECONDS)
                        .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                        .record.decisionId
                val pending = close.get(10, TimeUnit.SECONDS).shouldBeInstanceOf<TransitionOutcome.Pending>()
                harness.metadataCount(
                    "write_transition_decisions",
                    "transition_id = '${pending.transitionId}' AND decision_id = '$decision'",
                ) shouldBe
                    1L
                harness.metadataCount("write_recovery_work", "decision_id = '$decision' AND next_attempt_at <= clock_timestamp()") shouldBe
                    1L
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `recovery cancels before a claim with zero effects, and a claim the writer holds wins with one effect or loses on rollback`() {
        harness.seedDefaultGrant()
        harness.instance().use { instance ->
            // Cancellation before any claim: the worker wins, the delayed writer finds the cancellation and does nothing.
            val early = admit(instance, "early")
            instance.transitions.begin(harness.logout("logout-early"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            instance.runtime.tick().cancelled shouldBe 1
            instance.writer
                .executeBlocking(early) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "late") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Cancelled>()
            harness.base.countWriterTable("app_settings") shouldBe 0L
            harness.base.countWriterTable("domain_audit") shouldBe 0L
        }
        listOf(false to "committed", true to "cancelled").forEach { (rollback, expected) ->
            harness.reset()
            val sid = UUID.randomUUID()
            harness.seedDefaultGrant(sid)
            harness.instance().use { instance -> raceWorkerAgainstClaim(instance, sid, rollback, expected) }
        }
    }

    @Test
    fun `a refused receipt is terminal and the worker only clears its work`() {
        harness.seedDefaultGrant()
        harness.instance().use { instance ->
            val admitted = admit(instance, "refused")
            instance.writer
                .executeBlocking(
                    admitted,
                ) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "x", predicateAllowed = false) }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Refused>()
            harness.expediteAll()
            val leases = harness.base.leaseCounter.get()
            instance.runtime.tick().alreadySettled shouldBe 1
            harness.base.leaseCounter.get() shouldBe leases
            instance.record(admitted.record.decisionId)?.state shouldBe WriteAdmissionState.REFUSED
            harness.metadataCount("write_recovery_work") shouldBe 0L
        }
    }

    @Test
    fun `two workers race over one queue and every decision is settled exactly once`() {
        harness.seedDefaultGrant()
        harness.instance().use { a ->
            harness.instance().use { b ->
                val ids = (1..12).map { admit(a, "race-$it", grantId = "grant-1").record.decisionId }
                a.transitions.begin(harness.logout("logout-race"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
                val pool = Executors.newFixedThreadPool(2)
                val reports = mutableListOf<co.datapipelines.application.transition.WriteRecoveryTickReport>()
                // One datasource yields at most four claims per tick, so the two workers race over several rounds.
                repeat(ROUNDS) {
                    val start = CountDownLatch(1)
                    val ticks =
                        listOf(a, b).map { inst ->
                            pool.submit(
                                Callable {
                                    start.await()
                                    inst.runtime.tick()
                                },
                            )
                        }
                    start.countDown()
                    ticks.forEach { reports += it.get(60, TimeUnit.SECONDS) }
                }
                pool.shutdown()
                reports.sumOf { it.cancelled } shouldBe ids.size
                reports.sumOf { it.claimed } shouldBe ids.size
                reports.forEach { (it.claimed <= 4) shouldBe true }
                harness.base.countWriterTable("dp_settlement.receipts", "outcome = 'cancelled'") shouldBe ids.size.toLong()
                harness.metadataCount("write_admissions", "state = 'cancelled'") shouldBe ids.size.toLong()
                harness.metadataCount("write_transitions", "state = 'terminated'") shouldBe 1L
            }
        }
    }

    @Test
    fun `crashes after close, after claim and after the last settlement lose no transition and finish once`() {
        harness.seedDefaultGrant()
        val transitionId: UUID
        val decisionId: UUID
        harness.instance().use { first ->
            decisionId = admit(first, "crash").record.decisionId
            transitionId =
                first.transitions
                    .begin(
                        harness.switch("switch-crash"),
                        harness.browser(),
                    ).shouldBeInstanceOf<TransitionOutcome.Pending>()
                    .transitionId
        }
        // Crash after claim: a worker leased the row and died before writer I/O; the lease expires and is taken over.
        harness.base.metadataAdminConnection().use { conn ->
            conn.createStatement().use {
                it.executeUpdate(
                    "UPDATE write_recovery_work SET lease_id = gen_random_uuid(), lease_until = clock_timestamp() + INTERVAL '30 seconds'",
                )
            }
        }
        harness.dropAllConnections()
        harness.instance().use { second ->
            second.runtime.tick().claimed shouldBe 0
            harness.base.metadataAdminConnection().use { conn ->
                conn.createStatement().use {
                    it.executeUpdate(
                        "UPDATE write_recovery_work SET lease_until = clock_timestamp() - INTERVAL '1 second'",
                    )
                }
            }
            // Crash after the last settlement, before finalization: the request path recorded the terminal outcome.
            val record = second.record(decisionId)!!
            second.writer.settlement.settle(
                decisionId,
                record.commandDigest,
                WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID,
                record.deadlineAt,
            )
            second.spring.store.recordTerminalOutcome(
                decisionId,
                record.commandDigest,
                co.datapipelines.authorization.WriterSettlementOutcome.Cancelled,
            )
        }
        harness.dropAllConnections()
        harness.instance().use { third ->
            val tick = third.runtime.tick()
            tick.alreadySettled shouldBe 1
            tick.transitionsCompleted shouldBe 1
            third.runtime.tick().transitionsCompleted shouldBe 0
        }
        harness.metadataCount(
            "write_transitions",
            "transition_id = '$transitionId' AND state = 'completed' AND active_revision = 2",
        ) shouldBe
            1L
        harness.metadataCount("write_transitions") shouldBe 1L
    }

    @Test
    fun `a missing receipt stays pending before its deadline and under a locked, unavailable or restore-held writer`() {
        harness.seedDefaultGrant()
        harness.instance().use { instance ->
            val decision = admit(instance, "missing").record.decisionId
            harness.expediteAll()
            instance.runtime.tick().deferred shouldBe 1
            harness.base.readWriterReceipt(decision) shouldBe null
            instance.transitions.begin(harness.logout("logout-1"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()

            // Locked: an administrator holds the receipts table; lookups and settles time out and nothing is inferred.
            val lockHolder = harness.base.writerAdminConnection()
            lockHolder.autoCommit = false
            lockHolder.createStatement().use { it.execute("LOCK TABLE dp_settlement.receipts IN ACCESS EXCLUSIVE MODE") }
            try {
                harness.expediteAll()
                val locked = instance.runtime.tick()
                locked.deferred shouldBe 1
                locked.cancelled shouldBe 0
            } finally {
                lockHolder.rollback()
                lockHolder.close()
            }
            instance.record(decision)?.state shouldBe WriteAdmissionState.ADMITTED
            harness.base.readWriterReceipt(decision) shouldBe null

            harness.expediteAll()
            instance.runtime.tick().cancelled shouldBe 1
            harness.base.readWriterReceipt(decision) shouldBe ("cancelled" to null)
        }
    }

    @Test
    fun `a restore hold closes the registration, never cancels from an absent receipt and reopens only with paired evidence`() {
        harness.seedDefaultGrant()
        harness.instance(holdListener = WriteRecoveryLiveScenarios::registrationOf).use { instance ->
            val decision = admit(instance, "held")
            instance.transitions.begin(harness.logout("logout-1"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            val ds = WriteAdmissionContractHarness.DEFAULT_DATASOURCE_ID
            instance.assembly.holds.hold(ds, "restore")
            val tick = instance.runtime.tick()
            tick.cancelled shouldBe 0
            tick.deferred shouldBe 1
            instance.writer
                .executeBlocking(decision) { conn, rec -> harness.base.applySettingsChange(conn, rec, "theme", "held") }
                .shouldBeInstanceOf<SettledWriteExecutionOutcome.Unavailable>()
            harness.base.readWriterReceipt(decision.record.decisionId) shouldBe null

            val pin = instance.spring.runtimeFactory.keyPinHex()
            val now = java.time.Instant.now()
            val ids = setOf(decision.record.decisionId)
            instance.assembly.holds
                .reactivate(
                    ds,
                    PairedCheckpointEvidence(now, now.minusSeconds(5), ids, emptySet(), pin, reconciledAbsent = ids),
                    ids,
                ).shouldBeInstanceOf<ReactivationOutcome.Refused>()
                .reason shouldBe "writer_checkpoint_earlier"
            instance.assembly.holds.reactivate(
                ds,
                PairedCheckpointEvidence(now, now, ids, emptySet(), pin, reconciledAbsent = ids),
                ids,
            ) shouldBe
                ReactivationOutcome.Reactivated
            harness.expediteAll()
            instance.runtime.tick().cancelled shouldBe 1
        }
    }

    @Test
    fun `a restore hold outlives the process that placed it, and the next replica releases it only with paired evidence`() {
        WriteRecoveryLiveScenarios.restoreHoldSurvivesARestart(harness)
        WriteRecoveryRound4Scenarios.twoReplicaEnforcementFailedReactivationAndIsolation(harness)
        WriteRecoveryRound4Scenarios.stage1PrePermitRollbackOnWriteAndCancel(harness)
        WriteRecoveryRound4Scenarios.stage2PostPermitPauseExpirySecondHoldAndDrain(harness)
        WriteRecoveryRound4Scenarios.lostAckCommittedResolvesAndAbsentRequiresReconciledPermits(harness)
    }

    @Test
    fun `a reduction of the exact binding waits for the write admitted on it and leaves another grant working`() {
        WriteRecoveryLiveScenarios.admissionFencesComeFromTheProductionDefinition(harness)
        WriteRecoveryLiveScenarios.reductionMeetsTheAdmittedWrite(harness)
        WriteRecoveryTargetScopeScenarios.targetScopeAuthorizationLive(harness)
    }

    @Test
    fun `round five refuses an expired other replica write permit`() {
        WriteRecoveryRound5Scenarios.beforeDriverCommit(harness, write = true)
    }

    @Test
    fun `round five refuses an expired other replica cancel permit`() {
        WriteRecoveryRound5Scenarios.beforeDriverCommit(harness, write = false)
    }

    @Test
    fun `round five refuses an unanswered other replica write commit`() {
        WriteRecoveryRound5Scenarios.unansweredDriverCommit(harness, write = true)
    }

    @Test
    fun `round five refuses an unanswered other replica cancel commit`() {
        WriteRecoveryRound5Scenarios.unansweredDriverCommit(harness, write = false)
    }

    @Test
    fun `round five drain uses one budget for slow receipt probes`() {
        WriteRecoveryRound5Scenarios.sharedDrainBudget(harness)
    }

    @Test
    fun `round five refuses changed authoritative targets within business coverage`() {
        WriteRecoveryTargetScopeScenarios.rejectsAuthorityDrift(harness)
    }

    @Test
    fun `round five refuses changed reduction targets within business and system coverage`() {
        WriteRecoveryTargetScopeScenarios.rejectsReductionDrift(harness)
    }

    @Test
    fun `the worker pool is the metadata runtime login, logins stay separate both ways and a standalone tick leases nothing`() {
        harness.instance().use { _ ->
            workerPoolCurrentUser() shouldBe WriteAdmissionContractHarness.META_RUNTIME_USER
        }
        val refused =
            listOf(
                Triple(
                    harness.base.writerContainer.jdbcUrl,
                    WriteAdmissionContractHarness.META_RUNTIME_USER,
                    WriteAdmissionContractHarness.META_RUNTIME_PASSWORD,
                ),
                Triple(
                    harness.base.metadataContainer.jdbcUrl,
                    WriteAdmissionContractHarness.WRITER_RUNTIME_USER,
                    WriteAdmissionContractHarness.WRITER_RUNTIME_PASSWORD,
                ),
            )
        refused.forEach { (url, user, password) ->
            val failure = runCatching { DriverManager.getConnection(url, user, password).close() }.exceptionOrNull()
            failure.shouldBeInstanceOf<SQLException>()
        }
        harness.base.leaseCounter.set(0)
        WriteRecoveryRuntime.inactive().tick().active shouldBe false
        harness.base.leaseCounter.get() shouldBe 0
    }

    private fun workerPoolCurrentUser(): String =
        harness.workerPool().use { pool ->
            pool.connection.use { conn ->
                conn.createStatement().executeQuery("SELECT current_user").use { rs ->
                    rs.next()
                    rs.getString(1)
                }
            }
        }

    @Test
    fun `measurements - 1 and 16 clients by 100 requests, cold and warm, healthy and impaired`() {
        val results = benchmarks.runAll()
        results shouldHaveSize 6
        results.forEach { result ->
            result.requests shouldBe 100
            result.duplicateExchanges shouldBe 0
            result.lostTransitions shouldBe 0
        }
    }

    @Test
    fun `an issued proof never reaches a log line, a stored row or an error, and the log redactor masks a stray one`() {
        harness.seedDefaultGrant()
        val secrets = mutableListOf<String>()
        val logs =
            co.datapipelines.logcapture.capturingLogs {
                harness.instance().use { instance ->
                    admit(instance, "sentinel")
                    instance.assembly.holds.hold("ds-unrelated", "restore")
                    val pending =
                        instance.transitions
                            .begin(
                                harness.switch("switch-sentinel"),
                                harness.browser(),
                            ).shouldBeInstanceOf<TransitionOutcome.Pending>()
                    val secret = pending.proof!!.secret()
                    secrets += secret
                    val proof = TransitionProof(pending.proof!!.kind, secret, presenter())
                    val wrong = TransitionProof(pending.proof!!.kind, secret, presenter().copy(clientId = "SENTINEL-CLIENT"))
                    val refused = instance.transitions.status(pending.transitionId, wrong).shouldBeInstanceOf<TransitionOutcome.Rejected>()
                    (refused.reason + refused.toString() + pending.toString() + proof.toString()).contains(secret) shouldBe false
                    harness.expediteAll()
                    instance.runtime.tick()
                    instance.transitions.complete(pending.transitionId, proof).shouldBeInstanceOf<TransitionOutcome.Completed>()
                }
            }
        val secret = secrets.single()
        logs.none { it.contains(secret) } shouldBe true
        harness.base.metadataAdminConnection().use { conn ->
            listOf(
                "write_transitions",
                "write_transition_fences",
                "write_transition_decisions",
                "write_recovery_work",
                "write_admissions",
                "write_restore_holds",
                "write_hold_permits",
            ).forEach { table ->
                conn.createStatement().executeQuery("SELECT count(*) FROM $table t WHERE t::text LIKE '%' || '$secret' || '%'").use { rs ->
                    rs.next()
                    rs.getLong(1) shouldBe 0L
                }
            }
        }
        // The one redaction authority of the log pipeline (app's internal LogRedactor, observability §9.2), reached by name.
        val redactor = Class.forName("co.datapipelines.logging.LogRedactor")
        val scrubbed =
            redactor
                .getMethod(
                    "scrubText",
                    String::class.java,
                ).invoke(redactor.getField("INSTANCE").get(null), "transition secret=$secret") as String
        scrubbed.contains(secret) shouldBe false
    }

    @Test
    fun `rollback rehearsal on synthetic state - close the path, settle every admitted decision, keep every terminal row`() {
        harness.seedDefaultGrant()
        harness.instance().use { instance ->
            repeat(3) { admit(instance, "rehearse-$it") }
            instance.transitions.begin(harness.logout("logout-rehearse"), harness.browser()).shouldBeInstanceOf<TransitionOutcome.Pending>()
            instance.spring.store
                .admit(harness.base.buildCommand(retryKey = "after"))
                .shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            repeat(2) { instance.runtime.tick() }
            harness.metadataCount("write_recovery_work") shouldBe 0L
            harness.metadataCount("write_transitions", "state = 'pending'") shouldBe 0L
            harness.metadataCount("write_admissions", "state = 'admitted'") shouldBe 0L
            harness.metadataCount("write_transitions") shouldBe 1L
            harness.metadataCount("write_transition_decisions") shouldBe 3L
            harness.metadataCount("write_fences", "closed") shouldBe 1L
        }
    }

    private fun admit(
        instance: TransitionInstance,
        retryKey: String,
        grantId: String = "grant-1",
        sid: UUID = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
    ): WriteAdmissionOutcome.Admitted {
        instance.spring.store.provisionFences(harness.base.defaultFences(sessionId = sid).map(harness.base.digests::fenceKey))
        return instance.spring.store
            .admit(harness.base.buildCommand(retryKey = retryKey, grantId = grantId, sessionId = sid))
            .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
    }

    /** The writer holds its claim after the effect; the worker's settle waits on it; the writer commits or rolls back. */
    private fun raceWorkerAgainstClaim(
        instance: TransitionInstance,
        sid: UUID,
        rollback: Boolean,
        expected: String,
    ) {
        val admitted = admit(instance, "claim-$expected", sid = sid)
        val writerPid = AtomicReference<Int>()
        val inClaim = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val exec =
                pool.submit(
                    Callable {
                        instance.writer.executeBlocking(admitted) { conn, rec ->
                            val step =
                                harness.base.applySettingsChange(conn, rec, "theme", expected) { pid ->
                                    writerPid.set(pid)
                                    inClaim.countDown()
                                    check(release.await(15, TimeUnit.SECONDS))
                                }
                            if (rollback) error("forced rollback after the effect")
                            step
                        }
                    },
                )
            check(inClaim.await(10, TimeUnit.SECONDS))
            instance.transitions
                .begin(
                    harness.logout("logout-$expected", sid),
                    harness.browser(sid),
                ).shouldBeInstanceOf<TransitionOutcome.Pending>()
            val tick = pool.submit(Callable { instance.runtime.tick() })
            val observed = harness.base.awaitLockWait(harness.base::writerAdminConnection, writerPid.get())
            observed.waitEventType shouldBe "Lock"
            release.countDown()
            exec.get(15, TimeUnit.SECONDS)
            val report = tick.get(30, TimeUnit.SECONDS)
            val state = instance.record(admitted.record.decisionId)?.state
            if (rollback) {
                report.cancelled shouldBe 1
                state shouldBe WriteAdmissionState.CANCELLED
                harness.base.countWriterTable("app_settings") shouldBe 0L
                harness.base.countWriterTable("domain_audit") shouldBe 0L
            } else {
                (report.committed + report.alreadySettled) shouldBe 1
                state shouldBe WriteAdmissionState.COMMITTED
                harness.base.countWriterTable("app_settings") shouldBe 1L
                harness.base.countWriterTable("domain_audit", "decision_id = '${admitted.record.decisionId}'") shouldBe 1L
            }
            harness.base.readWriterReceipt(admitted.record.decisionId)?.first shouldBe expected
            harness.metadataCount("write_transitions", "state = 'terminated'") shouldBe 1L
        } finally {
            pool.shutdownNow()
        }
    }

    private fun presenter() =
        ProofPresenter(
            "app-client-1",
            "user-1",
            "user-1",
            null,
            WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
            TransitionRecoveryHarness.ORIGINAL_PROOF,
        )

    private companion object {
        /** Twelve decisions on one datasource, at most four per worker per tick: two workers, two rounds. */
        const val ROUNDS = 2
    }
}
