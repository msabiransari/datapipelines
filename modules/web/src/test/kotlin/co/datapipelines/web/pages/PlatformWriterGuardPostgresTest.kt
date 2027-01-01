package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.PagesDatasourceGrantFence
import co.datapipelines.application.pages.PagesWorkspaceLifecycleFence
import co.datapipelines.application.promotion.DesignWorkspaceContent
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DemoWorkspaceSeeder
import co.datapipelines.auth.InstanceDatasourceGrants
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceErrorCodes
import co.datapipelines.auth.WorkspaceInUseException
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceWriteGuarding
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.pipelines.EnrolledReceiverRig
import co.datapipelines.web.release.GuardRows
import co.datapipelines.web.release.JdbcReleaseMutationGuard
import co.datapipelines.web.release.LockHolder
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * #1349 A2 and A3 (original lines 269, 295, 305): the platform writers of an enrolled installation through their real callers
 * under the PRODUCTION lock guard, which refuses a lock taken out of class order. A workspace Pages has never used changes
 * with zero reservations; a first use that joins between the pin and the lock makes the change replan as a member; a first
 * design save and the workspace's deletion never both commit. Every case also proves that no witness read ran inside a
 * metadata transaction.
 */
class PlatformWriterGuardPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val rows = GuardRows()
    private lateinit var enrolled: EnrolledWriterRig
    private lateinit var rig: EnrolledReceiverRig

    /** Nothing here reads it but the caller: a second connection for every after-state. */
    private val second = JdbcTemplate(SharedPostgres.dataSource())

    @BeforeEach
    fun enroll() {
        enrolled = EnrolledWriterRig(root, jdbc, transaction)
        rig = EnrolledReceiverRig(source, enrolled)
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        enrolled.probe.insideTransaction shouldBe 0
    }

    @Test
    fun `deactivate, reactivate and delete of a workspace Pages never used commit with zero reservations`() {
        val head = enrolled.head()
        val service = service(enrolled)
        service.deactivate(superAdmin(), rig.workspaceName)
        live(rig.workspace) shouldBe false
        service.reactivate(superAdmin(), rig.workspaceName)
        live(rig.workspace) shouldBe true
        service.delete(superAdmin(), rig.workspaceName)
        deleted(rig.workspace) shouldBe true
        untouched(rig.workspace)
        enrolled.head() shouldBe head
    }

    @Test
    fun `deactivate, reactivate and delete of a member each settle one operation`() {
        enrolled.change(rig.workspace)
        val start = enrolled.committed(rig.workspace)
        val service = service(enrolled)
        service.deactivate(superAdmin(), rig.workspaceName)
        service.reactivate(superAdmin(), rig.workspaceName)
        service.delete(superAdmin(), rig.workspaceName)
        deleted(rig.workspace) shouldBe true
        enrolled.committed(rig.workspace) shouldBe start + 3
        enrolled.state(rig.workspace) shouldBe WorkspacePrefix.State.READY
    }

    @Test
    fun `grant and revoke for a workspace Pages never used commit with zero reservations`() {
        rows.use {
            val datasource = rows.datasource("platform")
            val grants = grants()
            val fence = PagesDatasourceGrantFence(enrolled.writer)
            fence.around(datasource, rig.workspace) { grants.grant(datasource, rig.workspace, rows.user) } shouldBe true
            rows.grantees(datasource) shouldBe setOf(rig.workspace)
            fence.around(datasource, rig.workspace) { grants.revoke(datasource, rig.workspace) } shouldBe true
            rows.grantees(datasource) shouldBe emptySet()
            untouched(rig.workspace)
        }
    }

    @Test
    fun `a first use between the pin and the lock makes a deactivation and a grant settle as a member`() {
        val service = service(enrolled)
        joinBeforeNextTransaction()
        service.deactivate(superAdmin(), rig.workspaceName)
        live(rig.workspace) shouldBe false
        enrolled.committed(rig.workspace) shouldBe 2L
        rows.use {
            // Not a GuardRows workspace: a member keeps permanent continuity rows, so its row cannot be deleted again.
            val other = EnrolledReceiverRig(source, enrolled).workspace
            val datasource = rows.datasource("joined")
            joinBeforeNextTransaction(other)
            PagesDatasourceGrantFence(enrolled.writer)
                .around(datasource, other) { grants().grant(datasource, other, rows.user) } shouldBe true
            rows.grantees(datasource) shouldBe setOf(other)
            enrolled.committed(other) shouldBe 2L
        }
    }

    @Test
    fun `the demo workspace is created while its row is absent, with zero reservations`() {
        val demo = DemoWorkspaceSeeder.DEMO_WORKSPACE_ID
        withClue("no other suite leaves the demo row behind") { exists(demo) shouldBe false }
        rows.use {
            val datasource = rows.datasource("demo")
            val users = mockk<UserService> { every { systemActor() } returns mockk { every { id } returns rows.user } }
            val seeder =
                DemoWorkspaceSeeder(
                    WorkspaceRepository(named),
                    mockk<AuditLogger>(relaxed = true),
                    users,
                    lifecycleFence = PagesWorkspaceLifecycleFence(enrolled.writer),
                    instanceDatasourceGrants =
                        InstanceDatasourceGrants { workspace, actor -> grants().grantAllInstanceDatasourcesTo(workspace, actor) },
                )
            try {
                seeder.ensureDemoWorkspace()?.id shouldBe demo
                exists(demo) shouldBe true
                (demo in rows.grantees(datasource)) shouldBe true
                untouched(demo)
            } finally {
                jdbc.update("DELETE FROM datasource_workspaces WHERE workspace_id = ?", demo)
                jdbc.update("DELETE FROM workspaces WHERE id = ?", demo)
            }
        }
    }

    @Test
    fun `a lifecycle lock timeout answers 409 workspace write busy with only the wait, and changes nothing`() {
        val impatient = EnrolledWriterRig(root, jdbc, transaction, JdbcReleaseMutationGuard(jdbc, 1))
        val service = service(impatient)
        LockHolder().use { holder ->
            holder.workspace(rig.workspace)
            for (change in listOf(service::deactivate, service::delete)) {
                val refusal = shouldThrow<DatapipelinesException> { change(superAdmin(), rig.workspaceName) }
                refusal.code shouldBe WorkspaceErrorCodes.WRITE_BUSY
                refusal.details shouldBe mapOf("lock_wait_seconds" to 1)
                ApiErrorCatalog.statusFor(refusal.code).value() shouldBe 409
            }
        }
        live(rig.workspace) shouldBe true
        untouched(rig.workspace)
        impatient.probe.insideTransaction shouldBe 0
    }

    @Test
    fun `a deletion at each seam of a first design save leaves exactly one of the two committed`() {
        var seam = 0
        do {
            seam++
            val round = EnrolledReceiverRig(source, enrolled)
            var transactions = 0
            var deletion: Result<Unit>? = null
            enrolled.transactions.before = {
                if (++transactions == seam) {
                    enrolled.transactions.before = {}
                    deletion = runCatching { service(enrolled).delete(superAdmin(), round.workspaceName) }
                }
            }
            val save = runCatching { firstSave(round) }
            enrolled.transactions.before = {}
            val reached = deletion?.also { exactlyOne("seam $seam", round, save, it) }
        } while (reached != null)
        withClue("the preview, the reservation and the effect are three seams") { (seam > SAVE_TRANSACTIONS) shouldBe true }
    }

    @Test
    fun `a first design save before the deletion's lock is content the deletion refuses`() {
        var save: Result<Unit>? = null
        enrolled.transactions.before = {
            enrolled.transactions.before = {}
            save = runCatching { firstSave(rig) }
        }
        val deletion = runCatching { service(enrolled).delete(superAdmin(), rig.workspaceName) }
        exactlyOne("save first", rig, checkNotNull(save), deletion)
        (deletion.exceptionOrNull() is WorkspaceInUseException) shouldBe true
        deleted(rig.workspace) shouldBe false
    }

    @Test
    fun `a first design save racing the deletion on two threads never commits both or neither`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(ROUNDS) { round ->
                // Two writers with their own guards, as two requests on two replicas have.
                val here = EnrolledWriterRig(root, jdbc, transaction)
                val target = EnrolledReceiverRig(source, here)
                val start = CyclicBarrier(2)
                val save = pool.submit<Result<Unit>> { start.await().let { runCatching { firstSave(target) } } }
                val deletion =
                    pool.submit<Result<Unit>> {
                        start.await().let { runCatching { service(here).delete(superAdmin(), target.workspaceName) } }
                    }
                exactlyOne(
                    "round $round",
                    target,
                    save.get(RACE_SECONDS, TimeUnit.SECONDS),
                    deletion.get(RACE_SECONDS, TimeUnit.SECONDS),
                    here,
                )
                here.probe.insideTransaction shouldBe 0
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** One winner, and the state a second connection reads is that winner's alone. */
    private fun exactlyOne(
        clue: String,
        round: EnrolledReceiverRig,
        save: Result<Unit>,
        deletion: Result<Unit>,
        writer: EnrolledWriterRig = enrolled,
    ) = withClue("$clue: save=${save.exceptionOrNull()} deletion=${deletion.exceptionOrNull()}") {
        save.isSuccess shouldBe !deletion.isSuccess
        val gone = deletion.isSuccess
        deleted(round.workspace) shouldBe gone
        identities(round.workspace) shouldBe if (gone) 0L else 1L
        round.count("page_versions") shouldBe if (gone) 0L else 1L
        val state = writer.state(round.workspace)
        if (gone) {
            // A save refused after its reservation leaves a settled cancellation, never a participant with content.
            writer.outcomes(round.workspace).none { it == "COMMITTED" } shouldBe true
            (state == WorkspacePrefix.State.UNUSED || state == WorkspacePrefix.State.READY) shouldBe true
        } else {
            state shouldBe WorkspacePrefix.State.READY
            // A deletion that replanned as a member settles its own reservation as a cancellation.
            (writer.outcomes(round.workspace) - "CANCELLED") shouldBe listOf("COMMITTED")
            markers(round.workspace) shouldBe 1L
            when (val refusal = deletion.exceptionOrNull()) {
                is WorkspaceInUseException -> Unit
                is DatapipelinesException -> (refusal.code in RACE_REFUSALS) shouldBe true
                else -> throw AssertionError("unexpected deletion refusal", refusal)
            }
        }
    }

    private fun superAdmin() = AuthenticatedPrincipal(rig.actor, "root@example.invalid", "Root", AuthMethod.OIDC, superAdmin = true)

    private fun firstSave(target: EnrolledReceiverRig) {
        val address = DesignAddress(target.workspace, DesignKind.PAGE, UUID.randomUUID())
        target.commands.save(DesignEdit(address, target.actor, null), EnrolledReceiverRig.page().definition)
    }

    private fun joinBeforeNextTransaction(workspace: UUID = rig.workspace) {
        enrolled.transactions.before = {
            enrolled.transactions.before = {}
            enrolled.change(workspace)
        }
    }

    /** The lifecycle service as `AuthConfiguration` and `DomainConfiguration` wire it, over the real tables. */
    private fun service(writer: EnrolledWriterRig): WorkspaceService {
        val content = DesignWorkspaceContent(jdbc, PromotionStagedVersionRepository(named))
        return WorkspaceService(
            WorkspaceRepository(named),
            mockk(relaxed = true),
            mockk<UserRepository>(relaxed = true),
            AuthCache(AuthProperties()),
            null,
            mockk<AuditLogger>(relaxed = true),
            mockk(relaxed = true),
            AuthProperties(),
            content::counts,
            deletionGuard =
                WorkspaceDeletionGuard { workspaceId, delete ->
                    writer.guard.withinOneDeadline {
                        checkNotNull(
                            transaction.execute {
                                writer.guard.workspaces(listOf(workspaceId), WorkspaceErrorCodes.WRITE_BUSY)
                                delete()
                            },
                        )
                    }
                },
            lifecycleFence = PagesWorkspaceLifecycleFence(writer.writer),
        )
    }

    private fun grants() = DatasourceGrantRepository(named, DatasourceWriteGuarding(named, transaction, enrolled.guard))

    private fun untouched(workspace: UUID) {
        enrolled.state(workspace) shouldBe WorkspacePrefix.State.UNUSED
        markers(workspace) shouldBe 0L
        enrolled.outcomes(workspace) shouldBe emptyList()
    }

    private fun markers(workspace: UUID) = number("SELECT count(*) FROM site_continuity WHERE workspace_id = ?", workspace)

    private fun identities(workspace: UUID) = number("SELECT count(*) FROM pages WHERE workspace_id = ?", workspace)

    private fun live(workspace: UUID) =
        number("SELECT count(*) FROM workspaces WHERE id = ? AND NOT is_deleted AND deactivated_at IS NULL", workspace) == 1L

    private fun deleted(workspace: UUID) = number("SELECT count(*) FROM workspaces WHERE id = ? AND is_deleted", workspace) == 1L

    private fun exists(workspace: UUID) = number("SELECT count(*) FROM workspaces WHERE id = ?", workspace) == 1L

    private fun number(
        sql: String,
        workspace: UUID,
    ): Long = checkNotNull(second.queryForObject(sql, Long::class.java, workspace))

    private companion object {
        /** The preview, the reservation and the effect: the metadata transactions of one enrolled design save. */
        const val SAVE_TRANSACTIONS = 3
        const val ROUNDS = 12
        const val RACE_SECONDS = 60L
        val RACE_REFUSALS =
            setOf(PagesErrorCodes.PAGE_UNAVAILABLE, PagesErrorCodes.PAGE_RECOVERY_HOLD, WorkspaceErrorCodes.WRITE_BUSY)
    }
}
