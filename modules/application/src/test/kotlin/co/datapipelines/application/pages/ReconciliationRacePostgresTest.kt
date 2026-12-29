package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContentMarkerProbe
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Section E.3 Test 3(iii): two application peers that both passed `C3` to `C9` for one `(E, O)` meet at `C10`. */
class ReconciliationRacePostgresTest {
    @TempDir
    lateinit var work: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspace = UUID.randomUUID()
    private val site = UUID.randomUUID()

    @AfterEach
    fun cleanup() {
        val owner = SharedPostgres.ownerJdbc
        owner.update("DELETE FROM sites WHERE workspace_id = ?", workspace)
        owner.update("DELETE FROM site_continuity WHERE workspace_id = ?", workspace)
        owner.update("DELETE FROM workspaces WHERE id = ?", workspace)
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `two peers past C9 commit exactly one release and the loser reads a recovery hold`(backend: CustodyBackend) {
        CustodyWitnessRig(backend, work).use { rig ->
            val held = rig.held(workspace)
            seed(rig, held)
            val evidence = rig.report(workspace)
            val report = rig.port.findReport(evidence).shouldNotBeNull()
            val operation = rig.port.beginReconciliation(report, site, REVISION, UUID.randomUUID())
            rig.port.consumeReport(evidence, operation)

            val outcomes = race(rig, evidence)

            rig.releases() shouldBe 1
            outcomes.mapNotNull { it.getOrNull() }.map { it.operationId } shouldBe listOf(operation)
            outcomes.mapNotNull { it.exceptionOrNull() }.map { (it as DatapipelinesException).code } shouldBe
                listOf(PagesErrorCodes.PAGE_RECOVERY_HOLD)
            val view = rig.port.operationView(operationId = operation).shouldNotBeNull()
            view.consumed shouldBe true
            view.releasedAtSequence shouldBe held.deployment.sequence + 1
            rig.runtime.observe(rig.scope(workspace)).state shouldBe WorkspacePrefix.State.READY
        }
    }

    /** Neither peer may send its release before the other one stands at the same step with the same consumed report. */
    private fun race(
        rig: CustodyWitnessRig,
        evidence: UUID,
    ): List<Result<SiteReconciliation.Result>> {
        val before = CyclicBarrier(2)
        val after = CyclicBarrier(2)
        val port =
            object : WitnessReconciliationPort by rig.port {
                override fun reconciledRelease(
                    evidenceId: UUID,
                    operationId: UUID,
                    proposedPayload: ByteArray,
                ): WitnessHead {
                    before.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    val answer = runCatching { rig.port.reconciledRelease(evidenceId, operationId, proposedPayload) }
                    after.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    return answer.getOrThrow()
                }
            }
        val peers = Executors.newFixedThreadPool(2)
        try {
            return List(2) {
                peers.submit<Result<SiteReconciliation.Result>> {
                    runCatching { peer(rig, port).reconcile(site, REVISION, evidence) }
                }
            }.map { it.get(2 * WAIT_SECONDS, TimeUnit.SECONDS) }
        } finally {
            peers.shutdownNow()
        }
    }

    private fun peer(
        rig: CustodyWitnessRig,
        port: WitnessReconciliationPort,
    ): SiteReconciliation {
        val installation = rig.identity.installation
        val continuity =
            WorkspaceContinuity(
                installation,
                rig.runtime::observe,
                { key ->
                    checkNotNull(
                        jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, installation, key.workspaceId) }),
                    )
                },
            )
        return SiteReconciliation(
            continuity = continuity,
            witness = rig.runtime,
            transaction = transaction,
            jdbc = jdbc,
            authority = { ReconcileAuthority.Decision.ADMINISTRATOR },
            evidence = WitnessRecoveryEvidenceAdapter(port),
            reconciliationPort = port,
            contentProbe = ContentMarkerProbe { _, _ -> null },
        )
    }

    private fun seed(
        rig: CustodyWitnessRig,
        held: WorkspacePrefix,
    ) {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Race')", workspace, "race-$workspace")
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'race', false, ?, '{}', '{}')",
            site,
            workspace,
            REVISION,
        )
        val marker = checkNotNull(held.markers).metadata
        jdbc.update(
            "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, ?, ?) " +
                "ON CONFLICT (workspace_id) DO UPDATE SET installation_id = EXCLUDED.installation_id, " +
                "committed_sequence = EXCLUDED.committed_sequence, metadata_epoch = EXCLUDED.metadata_epoch",
            workspace,
            rig.identity.installation,
            marker.committedSequence,
            marker.epoch,
        )
    }

    private companion object {
        const val REVISION = 5L
        const val WAIT_SECONDS = 20L
    }
}
