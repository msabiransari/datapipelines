package co.datapipelines.integration

import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/** How the locked completion of one pair fails after its discovery succeeded. */
enum class CompletionFailure { STATEMENT_TIMEOUT, DATABASE_ERROR, LOST_COMMIT }

/** Two releasable pairs share a budget of one completion per tick, and the older one always fails (#1339, C2-14). */
internal class HeldCompletionFailureScenario(
    private val harness: BusinessMetadataContractHarness,
) {
    fun failingPairDoesNotKeepTheHead(failure: CompletionFailure) {
        val scopes = ActivatedScopes(harness)
        val inputs = ContractBusinessRecovery(scopeObserver = scopes, limits = WriteRecoveryLimits(maxCompletions = 1))
        harness.onTwoReplicas(inputs) { worker, other ->
            val biz = BusinessContractScenario(harness, worker)
            val (older, younger) = twoDuePairs(worker, biz, scopes)
            val dueBefore = biz.dueAt(older)
            var failed = 0
            whileCompletionFails(failure, older, listOf(worker, other)) { arm ->
                for (tick in 0 until TICKS) {
                    if (biz.holdReleasesOf(younger) != 0L) break
                    arm()
                    failed +=
                        (if (tick % 2 == 0) worker else other)
                            .recovery.runtime
                            .tick()
                            .failed
                }
                biz.holdReleasesOf(younger) shouldBe 1L
                biz.holdMembersOf(younger) shouldBe 0L
                biz.holdReleasesOf(older) shouldBe 0L
                biz.holdMembersOf(older) shouldBe 3L
                biz.dueAt(older) shouldBeGreaterThan dueBefore
                biz.attemptsOf(older) shouldBe failed.toLong()
                failed.toLong() shouldBeGreaterThan 0L
            }
            repeat(2) {
                harness.migrator.update(
                    "UPDATE business_auth.assignment_hold_recovery SET due_at = clock_timestamp() WHERE audit_id IS NULL",
                )
                other.recovery.runtime.tick()
            }
            biz.holdReleasesOf(older) shouldBe 1L
            biz.holdReleasesOf(younger) shouldBe 1L
        }
    }

    /** A row lock on the oldest episode must not keep a younger ready pair out of a one-completion page (#1339 F5). */
    fun lockedHeadDoesNotBlockYoungerPair(concurrentReplicas: Boolean) {
        val scopes = ActivatedScopes(harness)
        val inputs = ContractBusinessRecovery(scopeObserver = scopes, limits = WriteRecoveryLimits(maxCompletions = 1))
        harness.onTwoReplicas(inputs) { worker, other ->
            val biz = BusinessContractScenario(harness, worker)
            val (older, younger) = twoDuePairs(worker, biz, scopes)
            val dueBefore = biz.dueAt(older)
            val attemptsBefore = biz.attemptsOf(older)
            whileEpisodeLocked(older) {
                tickUntilReleased(worker, other, biz, younger, concurrentReplicas)
                tickPair(worker, other, concurrentReplicas)
                biz.holdReleasesOf(younger) shouldBe 1L
                biz.holdMembersOf(younger) shouldBe 0L
                biz.holdReleasesOf(older) shouldBe 0L
                biz.holdMembersOf(older) shouldBe 3L
                biz.dueAt(older) shouldBe dueBefore
                biz.attemptsOf(older) shouldBe attemptsBefore
            }
            tickUntilReleased(worker, other, biz, older, concurrentReplicas)
            tickPair(worker, other, concurrentReplicas)
            biz.holdReleasesOf(older) shouldBe 1L
            biz.holdMembersOf(older) shouldBe 0L
            biz.holdReleasesOf(younger) shouldBe 1L
        }
    }

    /** An older due row belonging to another installation is never picked and cannot starve the current one (#1339 F5). */
    fun otherInstallationRowDoesNotBlockCurrentPair() {
        val scopes = ActivatedScopes(harness)
        val inputs = ContractBusinessRecovery(scopeObserver = scopes, limits = WriteRecoveryLimits(maxCompletions = 1))
        harness.onTwoReplicas(inputs) { worker, other ->
            val biz = BusinessContractScenario(harness, worker)
            val ready = singleDuePair(worker, biz, scopes)
            val foreignEpisode = UUID.randomUUID()
            harness.migrator.update(
                """
                INSERT INTO business_auth.assignment_hold_recovery (
                    episode_id, installation_id, principal_id, tenant_id, restore_epoch, due_at, attempts
                ) VALUES (?, ?, ?, ?, 1, clock_timestamp() - INTERVAL '10 minutes', 0)
                """.trimIndent(),
                foreignEpisode,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
            ) shouldBe 1
            val foreignDueBefore = biz.dueAtEpisode(foreignEpisode)
            tickUntilReleased(worker, other, biz, ready, concurrentReplicas = false)
            biz.holdReleasesOf(ready) shouldBe 1L
            biz.holdMembersOf(ready) shouldBe 0L
            biz.dueAtEpisode(foreignEpisode) shouldBe foreignDueBefore
            biz.text("SELECT attempts::text FROM business_auth.assignment_hold_recovery WHERE episode_id = ?", foreignEpisode) shouldBe "0"
            biz.text("SELECT audit_id::text FROM business_auth.assignment_hold_recovery WHERE episode_id = ?", foreignEpisode) shouldBe null
        }
    }

    private fun tickUntilReleased(
        worker: BusinessContractReplica,
        other: BusinessContractReplica,
        biz: BusinessContractScenario,
        person: UUID,
        concurrentReplicas: Boolean,
    ) {
        for (tick in 0 until TICKS) {
            if (biz.holdReleasesOf(person) != 0L) break
            if (concurrentReplicas) {
                tickBothAtOnce(worker, other)
            } else {
                (if (tick % 2 == 0) worker else other).recovery.runtime.tick()
            }
        }
    }

    private fun tickPair(
        worker: BusinessContractReplica,
        other: BusinessContractReplica,
        concurrentReplicas: Boolean,
    ) {
        if (concurrentReplicas) tickBothAtOnce(worker, other) else other.recovery.runtime.tick()
    }

    private fun tickBothAtOnce(
        first: BusinessContractReplica,
        second: BusinessContractReplica,
    ) {
        val gate = CyclicBarrier(2)
        val run = { replica: BusinessContractReplica ->
            CompletableFuture.supplyAsync {
                gate.await(CONCURRENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                replica.recovery.runtime.tick()
            }
        }
        val a = run(first)
        val b = run(second)
        a.get(CONCURRENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        b.get(CONCURRENT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun singleDuePair(
        worker: BusinessContractReplica,
        biz: BusinessContractScenario,
        scopes: ActivatedScopes,
    ): UUID {
        val admin = biz.administrator()
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        val scope = BusinessScope.tenant(biz.tenant(admin))
        val roles = biz.ordinaryRole(admin) to biz.ordinaryRole(admin)
        val marker = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "restore"), admin)
        val activation = worker.activationOf(marker.receiptId)
        scopes.activation = activation
        val held = biz.heldPair(harness, admin, scope, roles)
        biz.applied(held.revokeFirst(), admin)
        biz.holdMembersOf(held.pair.principalId) shouldBe 3L
        worker.stageActivation(activation, held.pair)
        harness.migrator.update(
            "UPDATE business_auth.assignment_hold_recovery SET due_at = clock_timestamp() - INTERVAL '1 minute' WHERE principal_id = ?",
            held.pair.principalId,
        ) shouldBe 1
        return held.pair.principalId
    }

    private fun BusinessContractScenario.dueAtEpisode(episodeId: UUID): Long =
        checkNotNull(
            text(
                """
                SELECT (extract(epoch FROM due_at) * 1000)::bigint::text
                  FROM business_auth.assignment_hold_recovery WHERE episode_id = ?
                """.trimIndent(),
                episodeId,
            ),
        ).toLong()

    private fun whileEpisodeLocked(
        person: UUID,
        block: () -> Unit,
    ) {
        checkNotNull(harness.migrator.dataSource).connection.use { holder ->
            holder.autoCommit = false
            holder
                .prepareStatement(
                    "SELECT episode_id FROM business_auth.assignment_hold_recovery WHERE principal_id = ? AND audit_id IS NULL FOR UPDATE",
                ).use {
                    it.setObject(1, person)
                    it.executeQuery().next() shouldBe true
                }
            try {
                block()
            } finally {
                holder.rollback()
            }
        }
    }

    private fun twoDuePairs(
        worker: BusinessContractReplica,
        biz: BusinessContractScenario,
        scopes: ActivatedScopes,
    ): Pair<UUID, UUID> {
        val admin = biz.administrator()
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        val scope = BusinessScope.tenant(biz.tenant(admin))
        val roles = biz.ordinaryRole(admin) to biz.ordinaryRole(admin)
        val marker = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "restore"), admin)
        val activation = worker.activationOf(marker.receiptId)
        scopes.activation = activation
        val pairs =
            List(2) {
                val held = biz.heldPair(harness, admin, scope, roles)
                biz.applied(held.revokeFirst(), admin)
                biz.holdMembersOf(held.pair.principalId) shouldBe 3L
                held.pair
            }
        worker.stageActivation(activation, *pairs.toTypedArray())
        pairs.forEachIndexed { index, pair ->
            harness.migrator.update(
                """
                UPDATE business_auth.assignment_hold_recovery
                   SET due_at = clock_timestamp() - ? * INTERVAL '1 minute' WHERE principal_id = ?
                """.trimIndent(),
                pairs.size - index,
                pair.principalId,
            ) shouldBe 1
        }
        return pairs[0].principalId to pairs[1].principalId
    }

    private fun BusinessContractScenario.dueAt(person: UUID): Long =
        checkNotNull(
            text(
                """
                SELECT (extract(epoch FROM due_at) * 1000)::bigint::text
                  FROM business_auth.assignment_hold_recovery WHERE principal_id = ?
                """.trimIndent(),
                person,
            ),
        ).toLong()

    private fun BusinessContractScenario.attemptsOf(person: UUID): Long =
        checkNotNull(text("SELECT attempts::text FROM business_auth.assignment_hold_recovery WHERE principal_id = ?", person)).toLong()

    /** [block] gets a function to call before every tick, because a lost commit has to be armed again each time. */
    private fun whileCompletionFails(
        failure: CompletionFailure,
        person: UUID,
        replicas: List<BusinessContractReplica>,
        block: (arm: () -> Unit) -> Unit,
    ) {
        when (failure) {
            CompletionFailure.STATEMENT_TIMEOUT -> whilePrincipalLocked(person) { block {} }
            CompletionFailure.DATABASE_ERROR -> whileReleaseRaises(person) { block {} }
            CompletionFailure.LOST_COMMIT -> loseCommits(person, replicas, block)
        }
    }

    private fun whilePrincipalLocked(
        person: UUID,
        block: () -> Unit,
    ) {
        checkNotNull(harness.migrator.dataSource).connection.use { holder ->
            holder.autoCommit = false
            holder.prepareStatement("SELECT id FROM business_auth.principals WHERE id = ? FOR UPDATE").use {
                it.setObject(1, person)
                it.executeQuery().next() shouldBe true
            }
            try {
                block()
            } finally {
                holder.rollback()
            }
        }
    }

    private fun whileReleaseRaises(
        person: UUID,
        block: () -> Unit,
    ) {
        harness.migrator.execute(
            """
            CREATE FUNCTION business_auth.contract_refuse_release() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN
                IF OLD.principal_id = '$person' THEN RAISE EXCEPTION 'contract fixture refuses this release'; END IF;
                RETURN OLD;
            END ${'$'}${'$'};
            CREATE TRIGGER contract_refuse_release BEFORE DELETE ON business_auth.assignment_hold_members
                FOR EACH ROW EXECUTE FUNCTION business_auth.contract_refuse_release();
            """.trimIndent(),
        )
        try {
            block()
        } finally {
            harness.migrator.execute("DROP FUNCTION business_auth.contract_refuse_release() CASCADE")
        }
    }

    private fun loseCommits(
        person: UUID,
        replicas: List<BusinessContractReplica>,
        block: (arm: () -> Unit) -> Unit,
    ) {
        val released = { connection: Connection -> releasedOn(connection, person) }
        try {
            block { replicas.forEach { it.statements.interruptCommitWhen(released) } }
        } finally {
            replicas.forEach { replica -> replica.statements.interruptCommitWhen { false } }
        }
    }

    private fun releasedOn(
        connection: Connection,
        person: UUID,
    ): Boolean =
        connection
            .prepareStatement("SELECT 1 FROM business_auth.assignment_hold_recovery WHERE principal_id = ? AND audit_id IS NOT NULL")
            .use { statement ->
                statement.setObject(1, person)
                statement.executeQuery().use { it.next() }
            }

    private companion object {
        const val TICKS = 6
        const val CONCURRENT_TIMEOUT_SECONDS = 20L
    }
}
