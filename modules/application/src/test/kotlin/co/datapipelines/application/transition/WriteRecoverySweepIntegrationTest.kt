package co.datapipelines.application.transition

import co.datapipelines.application.MetadataLogins
import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.ShippedMigrations
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * The recovery worker over real PostgreSQL metadata (#1286 §A.2) with a controlled writer: proven outcomes only,
 * bounded batches, rotation, concurrency, lease ownership, abandonment, holds, repair and the inactive runtime.
 */
class WriteRecoverySweepIntegrationTest {
    @BeforeEach
    fun clean() {
        TransitionFixture.truncateAll()
    }

    @Test
    fun `an absent receipt stays pending before its deadline, and a closure lets the worker compete to cancel it`() {
        TransitionFixture().use { f ->
            val decision = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.count("write_recovery_work", "next_attempt_at = '${decision.deadlineAt}'::timestamptz") shouldBe 1
            f.expediteAll()
            f.runtime.tick().let {
                it.claimed shouldBe 1
                it.deferred shouldBe 1
                it.cancelled shouldBe 0
            }
            f.writer.settles.get() shouldBe 0
            f.count("write_recovery_work", "next_attempt_at = '${decision.deadlineAt}'::timestamptz AND lease_id IS NULL") shouldBe 1

            f.transitions
                .begin(
                    f.sessionCommand(TransitionAction.LOGOUT, "logout-1"),
                    f.browser(),
                ).shouldBeInstanceOf<TransitionOutcome.Pending>()
            val tick = f.runtime.tick()
            tick.cancelled shouldBe 1
            tick.transitionsTerminated shouldBe 1
            f.writer.receipts[decision.decisionId] shouldBe WriterSettlementOutcome.Cancelled
            f.store.findAdmission(decision.decisionId)?.state shouldBe WriteAdmissionState.CANCELLED
            f.count("write_recovery_work") shouldBe 0
        }
    }

    @Test
    fun `a decision past its deadline is settled, a refused receipt is recorded, and a late commit after closure is audited`() {
        val audits = CopyOnWriteArrayList<Pair<UUID, WriteAdmissionState>>()
        TransitionFixture(lateAuditor = { id, state, suppressed -> if (suppressed) audits += id to state }).use { f ->
            val expired =
                f
                    .admit(
                        "w-expired",
                        deadline = Instant.now().plusMillis(DEADLINE_MS),
                    ).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record
            val refused = f.admit("w-refused", grantId = "grant-2").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.writer.receipts[refused.decisionId] = WriterSettlementOutcome.Refused(UUID.randomUUID())
            TransitionFixture.awaitDatabasePast(expired.deadlineAt)
            f.expediteAll()
            f.runtime.tick().let {
                it.cancelled shouldBe 1
                it.refused shouldBe 1
            }
            val late = f.admit("w-late", grantId = "grant-3").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.transitions.begin(f.sessionCommand(TransitionAction.LOGOUT, "logout-1"), f.browser())
            f.writer.commit(late.decisionId)
            f.runtime.tick().committed shouldBe 1
            audits shouldContainExactly listOf(late.decisionId to WriteAdmissionState.COMMITTED)
        }
    }

    @Test
    fun `quarantine and unavailability leave decisions pending with backoff, and a terminal admission only clears its work`() {
        TransitionFixture().use { f ->
            val a = f.admit("w-a").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.writer.modes[TransitionFixture.DATASOURCE] = WriterMode.QUARANTINE
            f.expediteAll()
            f.runtime.tick().quarantined shouldBe 1
            f.count("write_recovery_work", "attempts = 1 AND next_attempt_at > clock_timestamp() + INTERVAL '25 seconds'") shouldBe 1
            f.store.findAdmission(a.decisionId)?.state shouldBe WriteAdmissionState.ADMITTED

            f.writer.modes[TransitionFixture.DATASOURCE] = WriterMode.UNAVAILABLE
            f.expediteAll()
            f.runtime.tick().deferred shouldBe 1
            f.count("write_recovery_work", "attempts = 2 AND next_attempt_at <= clock_timestamp() + INTERVAL '3 seconds'") shouldBe 1

            // The request path settled it meanwhile: the worker compares and clears the work, writing nothing else.
            f.store.recordTerminalOutcome(a.decisionId, a.commandDigest, WriterSettlementOutcome.Committed(UUID.randomUUID()))
            f.writer.modes.remove(TransitionFixture.DATASOURCE)
            f.expediteAll()
            val lookups = f.writer.lookups.get()
            f.runtime.tick().alreadySettled shouldBe 1
            f.writer.lookups.get() shouldBe lookups
            f.count("write_recovery_work") shouldBe 0
        }
    }

    @Test
    fun `two workers claim disjoint rows, an expired lease is taken over, and the losing worker never overwrites`() {
        TransitionFixture().use { f ->
            val ids = (1..6).map { f.admit("w-$it", grantId = "grant-$it").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record }
            f.expediteAll()
            val store = f.recoveryStore()
            val first = store.claim(TransitionFixture.DATASOURCE, 4, 30)
            val second = store.claim(TransitionFixture.DATASOURCE, 4, 30)
            first.size shouldBe 4
            second.size shouldBe 2
            (first.map { it.decisionId } intersect second.map { it.decisionId }.toSet()).size shouldBe 0
            store.claim(TransitionFixture.DATASOURCE, 4, 30).size shouldBe 0

            val stolen = first.first()
            SharedPostgres.ownerJdbc.update(
                "UPDATE write_recovery_work SET lease_until = clock_timestamp() - INTERVAL '1 second' WHERE decision_id = ?",
                stolen.decisionId,
            )
            val takeover = store.claim(TransitionFixture.DATASOURCE, 4, 30).single()
            takeover.decisionId shouldBe stolen.decisionId
            val digest = ids.first { it.decisionId == stolen.decisionId }.commandDigest
            store.applyTerminal(stolen, digest, WriterSettlementOutcome.Cancelled) shouldBe TerminalApply.LeaseLost
            store.defer(stolen, 1) shouldBe false
            store.release(stolen) shouldBe false
            f.store.findAdmission(stolen.decisionId)?.state shouldBe WriteAdmissionState.ADMITTED
            store.applyTerminal(takeover, digest, WriterSettlementOutcome.Cancelled) shouldBe
                TerminalApply.Settled(WriteAdmissionState.CANCELLED)
            store.applyTerminal(takeover, digest, WriterSettlementOutcome.Cancelled) shouldBe TerminalApply.LeaseLost

            val other = second.first()
            val otherDigest = ids.first { it.decisionId == other.decisionId }.commandDigest
            store
                .applyTerminal(other, f.digests.fenceKey(TransitionFixture.sessionFence()), WriterSettlementOutcome.Cancelled)
                .shouldBeInstanceOf<TerminalApply.Conflict>()
                .reason shouldBe WriteRecoveryStore.REASON_DIGEST_MISMATCH
            f.store.recordTerminalOutcome(other.decisionId, otherDigest, WriterSettlementOutcome.Committed(UUID.randomUUID()))
            store
                .applyTerminal(
                    other,
                    otherDigest,
                    WriterSettlementOutcome.Cancelled,
                ).shouldBeInstanceOf<TerminalApply.Conflict>()
                .reason shouldBe
                WriteRecoveryStore.REASON_TERMINAL_CONFLICT
        }
    }

    @Test
    fun `a tick rotates across more than eight sources, four per source, thirty-two at most, one in flight per source and four at once`() {
        TransitionFixture().use { f ->
            val sources = (1..SOURCES).map { "ds-%02d".format(it) }
            sources.forEach { ds -> repeat(PER_SOURCE) { f.admit("$ds-$it", grantId = "g-$ds-$it", datasourceId = ds) } }
            f.expediteAll()
            f.writer.rendezvous.set(CountDownLatch(4))
            val first = f.runtime.tick()
            first.sources shouldBe 8
            first.claimed shouldBe 32
            first.deferred shouldBe 32
            val second = f.runtime.tick()
            second.sources shouldBe 2
            second.claimed shouldBe 8
            f.writer.maxInFlight.get() shouldBeLessThanOrEqual 4
            f.writer.maxInFlight.get() shouldBe 4
            f.writer.perSourceMax.values
                .maxOf { it.get() } shouldBe 1
            first.maxConcurrent shouldBeLessThanOrEqual 4
            f.writer.lookups.get() shouldBe SOURCES * PER_SOURCE
            f.count("write_recovery_work", "lease_id IS NULL") shouldBe (SOURCES * PER_SOURCE).toLong()
        }
    }

    @Test
    fun `a writer that never answers is abandoned as pending, unstarted claims are released and the overrun is measured`() {
        val limits =
            WriteRecoveryLimits(
                tickBudget = Duration.ofMillis(1_500),
                phaseReserve = Duration.ofMillis(300),
                abandonGrace = Duration.ofMillis(200),
                attemptBound = Duration.ofMillis(400),
            )
        TransitionFixture(limits = limits).use { f ->
            repeat(3) { f.admit("w-$it", grantId = "g-$it") }
            f.writer.modes[TransitionFixture.DATASOURCE] = WriterMode.HANG
            f.expediteAll()
            val started = System.nanoTime()
            val tick = f.runtime.tick()
            val elapsedMs = Duration.ofNanos(System.nanoTime() - started).toMillis()
            tick.claimed shouldBe 3
            tick.abandoned shouldBe 1
            tick.released shouldBe 2
            elapsedMs shouldBeGreaterThanOrEqual 1_000
            (elapsedMs < 5_000) shouldBe true
            f.count("write_recovery_work") shouldBe 3
            f.count("write_admissions", "state = 'admitted'") shouldBe 3
            f.count("write_recovery_work", "lease_id IS NULL AND attempts = 0") shouldBe 2
            f.writer.release
                .get()
                .countDown()
        }
    }

    @Test
    fun `under a restore hold an absent receipt is never cancelled and reactivation needs paired, continuous evidence`() {
        val events = CopyOnWriteArrayList<String>()
        val verify =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val listener =
            object : RestoreHoldListener {
                override fun onHold(datasourceId: String) {
                    events += "hold:$datasourceId"
                }

                override fun verifyWriter(datasourceId: String): Boolean = verify.get().also { events += "verify:$datasourceId" }

                override fun onReleased(
                    datasourceId: String,
                    holdEpoch: Long,
                ) {
                    events += "release:$datasourceId:$holdEpoch"
                }
            }
        TransitionFixture(holdListener = listener).use { f ->
            val decision = f.admit("w-1").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            f.assembly.holds.hold(TransitionFixture.DATASOURCE, "restore")
            f.transitions.begin(f.sessionCommand(TransitionAction.LOGOUT, "logout-1"), f.browser())
            f.runtime.tick().cancelled shouldBe 0
            f.writer.settles.get() shouldBe 0
            f.store.findAdmission(decision.decisionId)?.state shouldBe WriteAdmissionState.ADMITTED

            val holds = f.assembly.holds
            val now = Instant.now()
            val pin = f.runtimeFactory.keyPinHex()
            val outstanding = setOf(decision.decisionId)
            val good = PairedCheckpointEvidence(now, now.plusSeconds(1), outstanding, outstanding, pin)
            holds.reactivate("ds-other", good, outstanding).shouldBeInstanceOf<ReactivationOutcome.Refused>().reason shouldBe
                WriteRestoreHolds.REASON_NOT_HELD
            holds.reactivate(TransitionFixture.DATASOURCE, good.copy(keyPinHex = "00"), outstanding).reason() shouldBe
                WriteRestoreHolds.REASON_KEY_DISCONTINUITY
            holds
                .reactivate(
                    TransitionFixture.DATASOURCE,
                    good.copy(writerCheckpointAt = now.minusSeconds(1)),
                    outstanding,
                ).reason() shouldBe
                WriteRestoreHolds.REASON_WRITER_EARLIER
            holds.reactivate(TransitionFixture.DATASOURCE, good.copy(writerReceiptDecisionIds = emptySet()), outstanding).reason() shouldBe
                WriteRestoreHolds.REASON_UNRECONCILED
            holds.reactivate(TransitionFixture.DATASOURCE, good.copy(metadataDecisionIds = emptySet()), outstanding).reason() shouldBe
                WriteRestoreHolds.REASON_UNRECONCILED
            holds.reactivate(TransitionFixture.DATASOURCE, good, outstanding).reason() shouldBe WriteRestoreHolds.REASON_VERIFICATION_FAILED
            holds.isHeld(TransitionFixture.DATASOURCE) shouldBe true
            verify.set(true)
            holds.reactivate(
                TransitionFixture.DATASOURCE,
                good.copy(writerReceiptDecisionIds = emptySet(), reconciledAbsent = outstanding),
                outstanding,
            ) shouldBe
                ReactivationOutcome.Reactivated
            holds.isHeld(TransitionFixture.DATASOURCE) shouldBe false
            // Placed; seen by tick and before settle; verify refused so closed again; read held; verified and released.
            events.map { it.substringBefore(':') } shouldContainExactly
                listOf("hold", "hold", "hold", "verify", "hold", "hold", "verify", "release")
            f.count(
                "write_restore_holds",
                "NOT active AND reactivated_at >= held_at AND writer_checkpoint_at > metadata_checkpoint_at AND key_pin_sha256 = '$pin'",
            ) shouldBe 1

            f.expediteAll()
            f.runtime.tick().cancelled shouldBe 1
        }
    }

    @Test
    fun `a restore hold binds every replica and survives a restart, and reactivation rechecks the primary's own decisions`() {
        RestoreHoldScenarios.secondReplicaHonoursTheHold()
        RestoreHoldScenarios.aHoldPlacedDuringVerificationWins()
        RestoreHoldScenarios.anIdleReplicaClosesItsRegistration()
    }

    @Test
    fun `the restore-hold gate refuses to run inside a metadata transaction`() {
        RestoreHoldPermitScenarios.aMetadataTransactionNeverSpansTheHoldGate()
    }

    @Test
    fun `commit-window permits outlive a hold, quiesce monotonically and are released only with covering paired evidence`() {
        RestoreHoldPermitScenarios.permitsSurviveTheHoldAndOnlyQuiescedPermitsAreReleased()
    }

    @Test
    fun `a worker thread routes every hold-gate statement to the worker pool, and the assembly governs its settlement`() {
        RestoreHoldPermitScenarios.workerThreadsUseOnlyTheWorkerPool()
    }

    @Test
    fun `the repair pass re-enqueues admitted rows that lost their work, in bounded rotating pages`() {
        TransitionFixture(limits = WriteRecoveryLimits(maxRepairs = 2)).use { f ->
            repeat(5) { f.admit("w-$it", grantId = "g-$it") }
            SharedPostgres.ownerJdbc.update("DELETE FROM write_recovery_work")
            f.runtime.tick().repaired shouldBe 2
            f.runtime.tick().repaired shouldBe 2
            f.runtime.tick().repaired shouldBe 1
            f.runtime.tick().repaired shouldBe 0
            f.count("write_recovery_work") shouldBe 5
        }
    }

    @Test
    fun `an inactive runtime does no database work and takes no writer lease`() {
        val runtime = WriteRecoveryRuntime.inactive()
        runtime.isActive shouldBe false
        runtime.tick() shouldBe WriteRecoveryTickReport.INACTIVE
        runtime.limits shouldBe WriteRecoveryLimits()
        runtime.close()
        WriteRecoveryTickReport.INACTIVE.settled shouldBe 0
    }

    @Test
    fun `V73 seeds every admitted decision into the work queue at its deadline and leaves settled ones out`() {
        val scratch = SharedPostgres.scratchDatabase("v73_seed")
        MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
        val migrator = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
        // Every other migration runs first so the seed rows have today's columns, up to V79: it alters V73's own
        // write_transitions check (#1338) and needs V73 applied, and the seed needs nothing from it.
        val (before, v73) =
            ShippedMigrations
                .paths()
                .takeWhile { !it.endsWith("V79__browser_entry_approval.sql") }
                .partition { !it.endsWith("V73__write_recovery.sql") }
        before.forEach { migrator.execute(MetadataLogins.migration(TestRepoFiles.read(it))) }
        val admitted = UUID.randomUUID()
        val committed = UUID.randomUUID()
        listOf(admitted to "admitted", committed to "committed").forEach { (id, state) ->
            migrator.update(
                "INSERT INTO write_admissions (decision_id, command_id, command_digest, deadline_at, state, " +
                    "receipt_ref, settled_at, caller_kind, caller_id, client_id, subject_id, subject_kind, " +
                    "channel, audience, scope, resource_workspace_id, datasource_id, operation_id, resource_id, " +
                    "policy_id, role_id, action, version, resource_version, policy_version, grant_revision) " +
                    "VALUES (?, ?, ?, now() + INTERVAL '1 hour', ?, ?, ?, 'service', 's', 'c', 's', 'service', " +
                    "'job', 'a', 'system', 'w', 'ds-seed', 'o', 'r', 'p', 'role', 'act', 1, 1, 1, 1)",
                id,
                ByteArray(32) { id.hashCode().toByte() },
                ByteArray(32),
                state,
                if (state ==
                    "admitted"
                ) {
                    null
                } else {
                    UUID.randomUUID()
                },
                if (state == "admitted") null else java.sql.Timestamp.from(Instant.now()),
            )
        }
        v73.forEach { migrator.execute(MetadataLogins.migration(TestRepoFiles.read(it))) }
        migrator.queryForList(
            "SELECT decision_id::text FROM write_recovery_work WHERE datasource_id = 'ds-seed' AND attempts = 0",
            String::class.java,
        ) shouldBe
            listOf(admitted.toString())
        migrator.queryForObject(
            "SELECT count(*) FROM write_recovery_work w JOIN write_admissions a USING (decision_id) " +
                "WHERE w.next_attempt_at = a.deadline_at",
            Long::class.java,
        ) shouldBe 1L
    }

    private fun ReactivationOutcome.reason(): String = (this as ReactivationOutcome.Refused).reason

    private fun TransitionFixture.recoveryStore(): WriteRecoveryStore {
        val repository = runtimeFactory.repository
        return WriteRecoveryStore(MetadataTransactions(txManager, repository), RecoveryWorkRepository(jdbc), repository)
    }

    private companion object {
        const val SOURCES = 10
        const val PER_SOURCE = 4
        const val DEADLINE_MS = 300L
    }
}
