package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * The held-site reconcile command (B 245, 402–404; original lines 287–291), metadata-only, with the independent authority
 * and the custody-verified evidence bound in this test only (P8 supplies the route, P9 the real authority, P4 the
 * evidence). The authority decides first and its refusals touch nothing; missing, foreign, stale-generation and consumed
 * evidence give 409 page.recovery_hold; a stale revision gives 409 page.conflict; a valid request journals the pending
 * record, consumes the evidence and releases the hold last (one RELEASE entry), and an interrupted request resumes with
 * its original operation.
 */
class SiteReconciliationPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val build = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val workspace = UUID.randomUUID()
    private val site = UUID.randomUUID()
    private val evidence = Evidence()
    private var decision = ReconcileAuthority.Decision.ADMINISTRATOR
    private lateinit var history: DirectoryWitness
    private lateinit var peer: WorkspaceAuthority
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var commands: DesignCommands
    private lateinit var reconciliation: SiteReconciliation

    @BeforeEach
    fun hold() {
        jdbc.update(
            "INSERT INTO users(id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'Admin', 'test', ?, true, true)",
            actor,
            "$actor@example.invalid",
            actor.toString(),
        ) shouldBe 1
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Held')", workspace, "rc-$workspace") shouldBe 1
        val journal = Files.createDirectory(root.resolve("journal"))
        Files.createFile(journal.resolve("writer.lock"))
        history = DirectoryWitness(journal, identity)
        history.provision(1L, "enrolled".toByteArray())
        peer = WorkspaceAuthority(history)
        continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        val rules = DesignCompatibility(PagesCapabilities.decode(build), continuity, peer)
        val writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        val compilation =
            DesignCompilation(Pages.compiler(), mockk<PipelineRepository>(), ClosedDesignReader(), DesignLimits(), PagesPresentations.productionDefault(null))
        commands = DesignCommands(writer, compilation, rules, true, RefusingProtectedSelectionPort())
        writer.site(workspace, {}) { db ->
            db.createStatement().use {
                it.executeUpdate(
                    "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES ('$site', '$workspace', 'recovered', false, 3, '{}', '{}')",
                )
            }
            3L
        }
        peer.close(peer.observe(scope()))
        reconciliation = SiteReconciliation(continuity, peer, transaction, jdbc, { decision }, evidence)
    }

    @Test
    fun `the authority decides first and its refusals change nothing`() {
        val report = evidence.record(heldGeneration())
        val head = history.read().head
        decision = ReconcileAuthority.Decision.NOT_ADMINISTRATOR
        refusal(report.evidenceId) shouldBe AuthErrorCodes.ROLE_REQUIRED
        decision = ReconcileAuthority.Decision.UNAVAILABLE
        refusal(report.evidenceId) shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        history.read().head shouldBe head
        evidence.pending shouldBe emptyMap()
        evidence.reports.getValue(report.evidenceId).consumedBy shouldBe null
        peer.observe(scope()).state shouldBe WorkspacePrefix.State.HELD
    }

    @Test
    fun `missing, foreign, stale and consumed evidence keeps the hold and a stale revision is a conflict`() {
        val head = history.read().head
        refusal(UUID.randomUUID()) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        refusal(evidence.record(UUID.randomUUID()).evidenceId) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        refusal(evidence.record(heldGeneration(), workspaceId = UUID.randomUUID()).evidenceId) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        refusal(evidence.record(heldGeneration(), installation = UUID.randomUUID()).evidenceId) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val consumed = evidence.record(heldGeneration(), consumedBy = UUID.randomUUID())
        refusal(consumed.evidenceId) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val valid = evidence.record(heldGeneration())
        refusal(valid.evidenceId, revision = 2) shouldBe PagesErrorCodes.PAGE_CONFLICT
        history.read().head shouldBe head
        evidence.pending shouldBe emptyMap()
        peer.observe(scope()).state shouldBe WorkspacePrefix.State.HELD
        shouldThrow<DatapipelinesException> { save() }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    @Test
    fun `valid evidence journals, consumes and releases the hold last, and a replay is refused`() {
        val report = evidence.record(heldGeneration())
        val before = history.read().head
        val result = reconciliation.reconcile(site, 3, report.evidenceId)
        result.revision shouldBe 3
        result.workspaceId shouldBe workspace
        evidence.pending[report.evidenceId] shouldBe result.operationId
        evidence.reports.getValue(report.evidenceId).consumedBy shouldBe result.operationId
        history.read().head.sequence shouldBe before.sequence + 1
        peer.observe(scope()).state shouldBe WorkspacePrefix.State.READY
        save()
        refusal(report.evidenceId) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    @Test
    fun `an interrupted request resumes with its original operation after consumption and before release`() {
        val report = evidence.record(heldGeneration())
        val original = UUID.randomUUID()
        evidence.begin(report, site, 3, original)
        evidence.consume(report.evidenceId, original)
        val result = reconciliation.reconcile(site, 3, report.evidenceId)
        result.operationId shouldBe original
        peer.observe(scope()).state shouldBe WorkspacePrefix.State.READY
    }

    private fun refusal(
        evidenceId: UUID,
        revision: Long = 3,
    ): String = shouldThrow<DatapipelinesException> { reconciliation.reconcile(site, revision, evidenceId) }.code

    private fun save() {
        commands.save(DesignEdit(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), actor, null), SHAPE)
    }

    private fun scope() = ContinuityScope(identity.installation, workspace)

    private fun heldGeneration(): UUID = checkNotNull(peer.observe(scope()).holdGeneration)

    /** A custody-verified report store with the durable pending record; test-only binding of P4's lookup. */
    private inner class Evidence : RecoveryEvidence {
        val reports = mutableMapOf<UUID, RecoveryReport>()
        val pending = mutableMapOf<UUID, UUID>()
        private val submitted = mutableMapOf<UUID, Pair<UUID, Long>>()

        fun record(
            generation: UUID,
            workspaceId: UUID = workspace,
            installation: UUID = identity.installation,
            consumedBy: UUID? = null,
        ): RecoveryReport =
            RecoveryReport(UUID.randomUUID(), installation, workspaceId, generation, "a".repeat(64), consumedBy).also {
                reports[it.evidenceId] = it
            }

        override fun find(evidenceId: UUID): RecoveryReport? = reports[evidenceId]

        override fun pending(evidenceId: UUID): UUID? = pending[evidenceId]

        override fun begin(
            report: RecoveryReport,
            siteId: UUID,
            expectedRevision: Long,
            operation: UUID,
        ): UUID {
            val existing = pending[report.evidenceId] ?: return operation.also {
                pending[report.evidenceId] = it
                submitted[report.evidenceId] = siteId to expectedRevision
            }
            check(submitted[report.evidenceId] == (siteId to expectedRevision)) { "not the interrupted request" }
            return existing
        }

        override fun consume(
            evidenceId: UUID,
            operation: UUID,
        ) {
            check(pending[evidenceId] == operation)
            reports[evidenceId] = reports.getValue(evidenceId).copy(consumedBy = operation)
        }
    }

    private companion object {
        val SHAPE =
            """
            {"name":"FaqEntry","fields":[
              {"id":"question","label":"Question","type":"STRING","nullable":false},
              {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
             "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent().toByteArray()
    }
}
