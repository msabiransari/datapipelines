package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PagesWorkspaceLifecycleFence
import co.datapipelines.application.promotion.DesignWorkspaceContent
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceErrorCodes
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspacePrefix.State
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1431 under the production lock guard: two first uses of one workspace on one or on two peers, and the deletion of a
 * workspace at every stage of its first use.
 */
class FirstUsePlatformWriterGuardPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspace = UUID.randomUUID()
    private val name = "fg-$workspace"
    private val effects = AtomicInteger()
    private lateinit var rig: EnrolledWriterRig

    @BeforeEach
    fun enroll() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", workspace, name) shouldBe 1
        rig = EnrolledWriterRig(root, jdbc, transaction)
    }

    @AfterEach
    fun `no witness read held a metadata transaction`() {
        rig.probe.insideTransaction shouldBe 0
    }

    /** Both writers have proved the workspace a nonmember; the barrier lets them into the recording transaction together. */
    @ParameterizedTest
    @ValueSource(ints = [1, 2])
    fun `two first uses record, join and commit once, and the loser is unavailable and writes next`(peers: Int) {
        val meet = CyclicBarrier(2)
        val opened = ThreadLocal.withInitial { 0 }
        val together = {
            opened.set(opened.get() + 1)
            if (opened.get() == RECORDING) meet.await(RACE_SECONDS, TimeUnit.SECONDS)
        }
        rig.transactions.before = together
        val elsewhere = HookedTransactions(transaction).also { it.before = together }
        val other = if (peers == 1) rig.writer else rig.second(elsewhere)
        val pool = Executors.newFixedThreadPool(2)
        val results =
            try {
                listOf(rig.writer, other)
                    .map { writer -> pool.submit<Result<String>> { runCatching { change(writer) } } }
                    .map { it.get(RACE_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
        rig.clearSeams()
        elsewhere.clear()

        withClue(results) {
            results.count { it.isSuccess } shouldBe 1
            val loser = results.single { it.isFailure }.exceptionOrNull()
            (loser as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        }
        effects.get() shouldBe 1
        rig.rows("site_continuity", workspace) shouldBe 1
        rig.entries(workspace, WitnessKind.MEMBERSHIP) shouldBe 1
        rig.committed(workspace) shouldBe 1L
        rig.recorded(workspace) shouldBe null

        val retried = listOf(rig.writer, other)[results.indexOfFirst { it.isFailure }]
        change(retried) shouldBe "done"
        rig.committed(workspace) shouldBe 2L
        rig.outcomes(workspace) shouldBe listOf("COMMITTED", "COMMITTED")
        rig.entries(workspace, WitnessKind.MEMBERSHIP) shouldBe 1
    }

    @Test
    fun `a deletion before the first use is recorded leaves nothing for the writer or the witness`() {
        var opened = 0
        val head = rig.head()
        rig.transactions.before = {
            if (++opened == RECORDING) {
                rig.transactions.before = {}
                service().delete(superAdmin(), name)
            }
        }
        shouldThrow<DatapipelinesException> { change(rig.writer) }.code shouldBe "workspace.not_found"
        deleted() shouldBe true
        effects.get() shouldBe 0
        rig.rows("site_continuity", workspace) shouldBe 0
        rig.state(workspace) shouldBe State.UNUSED
        rig.head() shouldBe head
    }

    @ParameterizedTest
    @ValueSource(strings = ["MEMBERSHIP", "RESERVE"])
    fun `a deletion while the first use is recorded or joined is unavailable and the writer still commits`(step: String) {
        var refused: Throwable? = null
        rig.witness.beforeAppend = { kind ->
            if (kind.name == step) {
                rig.witness.beforeAppend = {}
                refused = runCatching { service().delete(superAdmin(), name) }.exceptionOrNull()
            }
        }
        change(rig.writer) shouldBe "done"
        (refused as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        deleted() shouldBe false
        rig.committed(workspace) shouldBe 1L
        rig.outcomes(workspace) shouldBe listOf("COMMITTED")
    }

    @Test
    fun `a deletion after the first use settles the member's second operation`() {
        change(rig.writer)
        service().delete(superAdmin(), name)
        deleted() shouldBe true
        rig.committed(workspace) shouldBe 2L
        rig.outcomes(workspace) shouldBe listOf("COMMITTED", "COMMITTED")
    }

    private fun change(writer: DesignWriter): String =
        writer.mutate(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), {}) {
            effects.incrementAndGet()
            check(jdbc.update("UPDATE workspaces SET display_name = 'After' WHERE id = ?", workspace) == 1)
            "done"
        }

    private fun deleted(): Boolean =
        jdbc.queryForObject("SELECT is_deleted FROM workspaces WHERE id = ?", Boolean::class.javaObjectType, workspace) == true

    private fun superAdmin() =
        AuthenticatedPrincipal(UUID.randomUUID(), "root@example.invalid", "Root", AuthMethod.OIDC, superAdmin = true)

    /** The production service over the real workspace table and lock guard; no case here gives the workspace a design. */
    private fun service(): WorkspaceService =
        WorkspaceService(
            WorkspaceRepository(named),
            mockk(relaxed = true),
            mockk<UserRepository>(relaxed = true),
            AuthCache(AuthProperties()),
            null,
            mockk<AuditLogger>(relaxed = true),
            mockk(relaxed = true),
            AuthProperties(),
            DesignWorkspaceContent(jdbc, PromotionStagedVersionRepository(named))::counts,
            deletionGuard =
                WorkspaceDeletionGuard { workspaceId, delete ->
                    rig.guard.withinOneDeadline {
                        checkNotNull(
                            transaction.execute {
                                rig.guard.workspaces(listOf(workspaceId), WorkspaceErrorCodes.WRITE_BUSY)
                                delete()
                            },
                        )
                    }
                },
            lifecycleFence = PagesWorkspaceLifecycleFence(rig.writer),
        )

    private companion object {
        /** The recording transaction of a first use; the first one is its preview. */
        const val RECORDING = 2
        const val RACE_SECONDS = 60L
    }
}
