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
import co.datapipelines.pages.witness.WitnessReconstruction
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
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actor,
            email = "$actor@example.invalid",
            displayName = "Admin",
            provider = "test",
            providerSubject = actor.toString(),
            isActive = true,
            isAdmin = true,
        )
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
            DesignCompilation(
                Pages.compiler(),
                mockk<PipelineRepository>(),
                ClosedDesignReader(),
                DesignLimits(),
                PagesPresentations.productionDefault(null),
            )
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
        reconciliation = SiteReconciliation(continuity, peer, transaction, jdbc, { decision }, evidence, evidence.port())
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

    /**
     * The site-bearing control on the installation that also holds the two site-less histories (original lines 287–291,
     * B 324/400 against B 245/402–404): after a shared restore holds every workspace, the evidence-bound reconcile reopens
     * only the site-bearing workspace; the design-only member and the never-joined workspace keep the restore's held
     * generation, refuse their read and first save, and keep their captured rows.
     */
    @Test
    fun `after a shared restore only the site-bearing control reconciles and the site-less histories stay held`() {
        val member = UUID.randomUUID()
        val virgin = UUID.randomUUID()
        for (id in listOf(member, virgin)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Siteless')", id, "rc-$id") shouldBe 1
        }
        save(member)
        peer.observe(scope(member)).state shouldBe WorkspacePrefix.State.READY
        val receipt = WitnessReconstruction(history).rebuild(history.read().head, 2L, "deployment_owner")
        for (id in listOf(workspace, member, virgin)) peer.observe(scope(id)).holdGeneration shouldBe receipt.generation
        val captured = listOf(member, virgin).associateWith(::rows)

        val report = evidence.record(heldGeneration())
        reconciliation.reconcile(site, 3, report.evidenceId).workspaceId shouldBe workspace
        peer.observe(scope()).state shouldBe WorkspacePrefix.State.READY
        save()

        val browser = DesignBrowser(jdbc, true, continuity)
        for (id in listOf(member, virgin)) {
            val prefix = peer.observe(scope(id))
            prefix.state shouldBe WorkspacePrefix.State.HELD
            prefix.holdGeneration shouldBe receipt.generation
            shouldThrow<DatapipelinesException> { browser.count(id) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
            shouldThrow<DatapipelinesException> { save(id) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
            rows(id) shouldBe captured.getValue(id)
        }
        rows(virgin) shouldBe listOf(0, 0, 0, 0)
        rows(member)[0] shouldBe 1
    }

    /** #1431: a hold over the record of a first use that never committed. Only the sweep finishes one, after the hold. */
    @Test
    fun `a first-use record refuses before anything is journaled and leaves an existing pending operation alone`() {
        val (held, zero) = heldAtZero()
        val report = evidence.record(heldGeneration(held), workspaceId = held)
        record(held)
        val head = history.read().head
        refusal(report.evidenceId, target = zero) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        evidence.pending shouldBe emptyMap()

        val original = UUID.randomUUID()
        evidence.begin(report, zero, 3, original)
        refusal(report.evidenceId, target = zero) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        evidence.pending shouldBe mapOf(report.evidenceId to original)
        evidence.reports.getValue(report.evidenceId).consumedBy shouldBe null
        history.read().head shouldBe head
        peer.observe(scope(held)).state shouldBe WorkspacePrefix.State.HELD
    }

    /** The marker turns into a record after the early check; only the check under the marker lock can see it. */
    @Test
    fun `a record that appears after journaling refuses under the lock, and the same operation reconciles once it is gone`() {
        val (held, zero) = heldAtZero()
        val report = evidence.record(heldGeneration(held), workspaceId = held)
        val head = history.read().head
        evidence.onBegin = { record(held) }
        refusal(report.evidenceId, target = zero) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val journaled = evidence.pending.getValue(report.evidenceId)
        evidence.reports.getValue(report.evidenceId).consumedBy shouldBe null
        history.read().head shouldBe head
        peer.observe(scope(held)).state shouldBe WorkspacePrefix.State.HELD

        evidence.onBegin = {}
        refusal(report.evidenceId, target = zero) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        evidence.pending shouldBe mapOf(report.evidenceId to journaled)
        evidence.consumptions shouldBe 0

        clearRecord(held)
        reconciliation.reconcile(zero, 3, report.evidenceId).operationId shouldBe journaled
        evidence.reports.getValue(report.evidenceId).consumedBy shouldBe journaled
        evidence.consumptions shouldBe 1
        history.read().head.sequence shouldBe head.sequence + 1
        peer.observe(scope(held)).state shouldBe WorkspacePrefix.State.READY
        refusal(report.evidenceId, target = zero) shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
    }

    /** A held member whose confirmed marker is still zero, with a site: its workspace and that site. */
    private fun heldAtZero(): Pair<UUID, UUID> {
        val id = UUID.randomUUID()
        val siteId = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Zero')", id, "rc-$id") shouldBe 1
        jdbc.update(
            "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, 0, 0)",
            id,
            identity.installation,
        ) shouldBe 1
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'zero', false, 3, '{}', '{}')",
            siteId,
            id,
        ) shouldBe 1
        peer.close(peer.join(peer.observe(scope(id)))).state shouldBe WorkspacePrefix.State.HELD
        return id to siteId
    }

    private fun record(id: UUID) {
        val sql = "UPDATE site_continuity SET first_use_fence = 1, first_use_operation_id = ? WHERE workspace_id = ?"
        jdbc.update(sql, UUID.randomUUID(), id) shouldBe 1
    }

    private fun clearRecord(id: UUID) {
        val sql = "UPDATE site_continuity SET first_use_fence = NULL, first_use_operation_id = NULL WHERE workspace_id = ?"
        jdbc.update(sql, id) shouldBe 1
    }

    private fun refusal(
        evidenceId: UUID,
        revision: Long = 3,
        target: UUID = site,
    ): String = shouldThrow<DatapipelinesException> { reconciliation.reconcile(target, revision, evidenceId) }.code

    private fun save(target: UUID = workspace) {
        commands.save(DesignEdit(DesignAddress(target, DesignKind.SHAPE, UUID.randomUUID()), actor, null), SHAPE)
    }

    private fun scope(target: UUID = workspace) = ContinuityScope(identity.installation, target)

    /** Shape versions, sites, continuity markers and site operations of one workspace. */
    private fun rows(target: UUID): List<Int> =
        listOf("shape_versions", "sites", "site_continuity", "site_operations").map { table ->
            checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = ?", Int::class.java, target))
        }

    private fun heldGeneration(target: UUID = workspace): UUID = checkNotNull(peer.observe(scope(target)).holdGeneration)

    /** A custody-verified report store with the durable pending record; test-only binding of P4's lookup. */
    private inner class Evidence : RecoveryEvidence {
        val reports = mutableMapOf<UUID, RecoveryReport>()
        val pending = mutableMapOf<UUID, UUID>()
        private val submitted = mutableMapOf<UUID, Pair<UUID, Long>>()

        /** Runs once the pending record is durable: the seam between the early check and the marker lock. */
        var onBegin: () -> Unit = {}
        var consumptions = 0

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
        ): UUID = journal(report, siteId, expectedRevision, operation).also { onBegin() }

        private fun journal(
            report: RecoveryReport,
            siteId: UUID,
            expectedRevision: Long,
            operation: UUID,
        ): UUID {
            val existing =
                pending[report.evidenceId] ?: return operation.also {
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
            consumptions++
            reports[evidenceId] = reports.getValue(evidenceId).copy(consumedBy = operation)
        }

        fun port(): co.datapipelines.pages.witness.WitnessReconciliationPort =
            object : co.datapipelines.pages.witness.WitnessReconciliationPort {
                override fun findReport(evidenceId: UUID) = null

                override fun pendingOperation(evidenceId: UUID) = pending[evidenceId]

                override fun beginReconciliation(
                    report: co.datapipelines.pages.witness.WitnessReportRecord,
                    siteId: UUID,
                    expectedRevision: Long,
                    operationId: UUID,
                ) = operationId

                override fun recordStep(
                    operationId: UUID,
                    key: String,
                    value: ByteArray,
                ) = Unit

                override fun consumeReport(
                    evidenceId: UUID,
                    operationId: UUID,
                ) = consume(evidenceId, operationId)

                override fun reconciledRelease(
                    evidenceId: UUID,
                    operationId: UUID,
                    proposedPayload: ByteArray,
                ): co.datapipelines.pages.witness.WitnessHead {
                    check(reports[evidenceId]?.consumedBy == operationId)
                    val tip = history.read().head
                    return history.advance(tip, tip.fence, co.datapipelines.pages.witness.WitnessKind.RELEASE, proposedPayload)
                }

                override fun operationView(
                    evidenceId: UUID?,
                    operationId: UUID?,
                ) = null

                override fun liveOperation(workspaceId: UUID) = null

                override fun lookupRegisteredMigrationPin(
                    workspaceId: UUID,
                    bindingId: UUID,
                    bindingGeneration: Long,
                ) = null

                override fun readCutover() =
                    co.datapipelines.pages.witness
                        .CutoverPin(0L, history.read().head.digest)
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
