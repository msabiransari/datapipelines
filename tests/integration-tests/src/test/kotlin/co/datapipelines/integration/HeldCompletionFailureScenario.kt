package co.datapipelines.integration

import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.sql.Connection
import java.util.UUID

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
    }
}
