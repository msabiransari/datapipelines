package co.datapipelines.integration

import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignAdmission
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** PostgreSQL state, with the downstream admission decision isolated from the transaction under test. */
class PagesDesignStoreE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext
    private val workspace = UUID.fromString("defa0000-0000-0000-0000-000000000001")
    private val actor = UUID.randomUUID()
    private val address = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
    private val source get() = context.getBean("dataSource", DataSource::class.java)

    private fun admissionFor(expectedWorkspace: UUID) =
        object : DesignAdmission {
            override fun save(
                address: DesignAddress,
                candidate: CompileResult.Compiled,
            ) {
                address.workspaceId shouldBe expectedWorkspace
                candidate.design.kind shouldBe address.kind
            }

            override fun change(
                version: DesignVersion,
                operation: DesignTransition,
                currentAfter: Int?,
            ) {
                version.head.address.workspaceId shouldBe expectedWorkspace
            }
        }

    private fun compile(
        input: ByteArray,
        workspaceId: UUID = workspace,
    ): CompileResult.Compiled {
        val ctx = PagesAuthorityFixtures.context(DesignOperation.SAVE, BodyOrigin.SUBMITTED).copy(workspaceId = workspaceId.toString())
        return Pages.compiler().compile(input, ctx) as CompileResult.Compiled
    }

    private fun isolated(block: (PostgresDesignRepository) -> Unit) {
        source.connection.use { db ->
            db.autoCommit = false
            try {
                block(PostgresDesignRepository(db, admissionFor(workspace), authoring = true))
            } finally {
                db.rollback()
            }
        }
    }

    @Test
    fun `only one competing editor can replace a committed working hash`() {
        val id = UUID.randomUUID()
        val first = compile(PagesAuthorityFixtures.staticPage("/before"), id)
        val winner = compile(PagesAuthorityFixtures.staticPage("/one"), id)
        val stale = compile(PagesAuthorityFixtures.staticPage("/two"), id)
        val target = address.copy(workspaceId = id)
        val peer = source.connection
        try {
            peer.autoCommit = false
            val initial = PostgresDesignRepository(peer, admissionFor(id), authoring = true)
            peer.prepareStatement("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Design competition')").use {
                it.setObject(1, id)
                it.setString(2, "design-$id")
                it.executeUpdate()
            }
            initial.saveDraft(target, first, null, actor)
            peer.commit()
            initial.saveDraft(target, winner, first.design.digest, actor)
            val competing =
                CompletableFuture.supplyAsync {
                    source.connection.use { other ->
                        other.autoCommit = false
                        val store = PostgresDesignRepository(other, admissionFor(id), authoring = true)
                        try {
                            store.saveDraft(target, stale, first.design.digest, actor)
                            other.commit()
                            "committed"
                        } catch (problem: DatapipelinesException) {
                            other.rollback()
                            problem.code
                        }
                    }
                }
            try {
                awaitBlockedWriter(peer)
            } finally {
                peer.commit()
            }
            competing.get(15, TimeUnit.SECONDS) shouldBe "page.conflict"
            checkWinner(target, winner)
        } finally {
            peer.rollback()
            peer.close()
        }
    }

    private fun checkWinner(
        target: DesignAddress,
        winner: CompileResult.Compiled,
    ) {
        source.connection.use { other ->
            val store = PostgresDesignRepository(other, admissionFor(target.workspaceId), authoring = false)
            val after = requireNotNull(store.find(target, 1))
            after.digest shouldBe winner.design.digest
            after.head.revision shouldBe 2L
            context.getBean(WorkspaceContentCheck::class.java).nonDeletedCounts(target.workspaceId)["pages"] shouldBe 1
        }
    }

    private fun awaitBlockedWriter(owner: java.sql.Connection) {
        val sql = "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)))"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        owner.createStatement().use { statement ->
            while (System.nanoTime() < deadline) {
                val waiting = statement.executeQuery(sql).use { it.next() && it.getBoolean(1) }
                if (waiting) return
                Thread.sleep(20)
            }
        }
        error("The second editor never waited on the first")
    }

    @Test
    fun `draft replacement compares the locked digest and persists the compiled snapshot as a unit`() {
        val first = compile(PagesAuthorityFixtures.FAQ_PAGE)
        val second =
            compile(
                PagesAuthorityFixtures.FAQ_PAGE
                    .decodeToString()
                    .replace("Synthetic answer", "Updated answer")
                    .toByteArray(),
            )
        isolated { store ->
            store.saveDraft(address, first, null, actor).revision shouldBe 1L
            val initial = requireNotNull(store.find(address, 1))
            initial.schemaFormat shouldBe 2
            initial.pins shouldBe first.pins
            initial.canonical.contentEquals(first.design.canonical) shouldBe true
            store.saveDraft(address, first, initial.digest, actor) shouldBe initial.head
            store.saveDraft(address, second, initial.digest, actor).revision shouldBe 2L
            shouldThrow<DatapipelinesException> { store.saveDraft(address, first, initial.digest, actor) }.code shouldBe "page.conflict"
            val after = requireNotNull(store.find(address, 1))
            after.digest shouldBe second.design.digest
            after.head.revision shouldBe 2L
            after.canonical.contentEquals(second.design.canonical) shouldBe true
            store.find(address.copy(workspaceId = UUID.randomUUID()), 1) shouldBe null
        }
    }

    @Test
    fun `release preserves bytes and stale revisions cannot switch even to the selected release`() {
        val design = compile(PagesAuthorityFixtures.staticPage("/private"))
        isolated { store ->
            store.saveDraft(address, design, null, actor)
            val draft = requireNotNull(store.find(address, 1))
            draft.schemaFormat shouldBe 1
            val expected = ExpectedDesign(1, draft.digest, draft.head.revision)
            val released = store.transition(address, expected, DesignTransition.RELEASE, actor)
            released.currentVersion shouldBe 1
            released.revision shouldBe 2L
            shouldThrow<DatapipelinesException> { store.transition(address, expected, DesignTransition.SWITCH, actor) }.code shouldBe
                "page.conflict"
            val fresh = expected.copy(revision = released.revision)
            store.transition(address, fresh, DesignTransition.SWITCH, actor) shouldBe released
            val discarded = store.transition(address, fresh, DesignTransition.DISCARD, actor)
            discarded.currentVersion shouldBe null
            store.find(address, 1)?.status shouldBe DesignStatus.DISCARDED
            val restored = store.transition(address, expected.copy(revision = discarded.revision), DesignTransition.RESTORE, actor)
            restored.currentVersion shouldBe 1
            store.saveDraft(address, design, null, actor)
            val next = requireNotNull(store.find(address, 2))
            val purge = ExpectedDesign(2, next.digest, next.head.revision)
            store.transition(address, purge, DesignTransition.PURGE, actor).currentVersion shouldBe 1
            store.find(address, 2) shouldBe null
            requireNotNull(store.find(address, 1)).canonical.contentEquals(draft.canonical) shouldBe true
        }
    }
}
