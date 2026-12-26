package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceInUseException
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** Each contender goes through the stock service. The surrounding transaction controls only the commit boundary. */
class PagesFirstWriteE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext
    private val sql by lazy { JdbcTemplate(context.getBean("dataSource", DataSource::class.java)) }
    private val service get() = context.getBean(WorkspaceService::class.java)
    private val actor = UUID.randomUUID()
    private val admin by lazy {
        val email = "$actor@example.invalid"
        sql.update(
            """
            INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
            VALUES (?, ?, 'Race', 'test', ?, true, true)
            """.trimIndent(),
            actor,
            email,
            actor.toString(),
        ) shouldBe 1
        AuthenticatedPrincipal(actor, email, "Race", AuthMethod.OIDC, superAdmin = true)
    }

    private fun fresh(kind: DesignKind): DesignAddress {
        val id = UUID.randomUUID()
        sql.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Writer')", id, "race-$id") shouldBe 1
        return DesignAddress(id, kind, UUID.randomUUID())
    }

    private fun save(address: DesignAddress) {
        val body =
            when (address.kind) {
                DesignKind.PAGE -> {
                    PagesAuthorityFixtures.staticPage("/first")
                }

                DesignKind.SHAPE -> {
                    """
                    {"name":"First","fields":[{"id":"label","label":"Label","type":"STRING","nullable":false}],
                     "projections":{"public":["label"],"editor":["label"]}}
                    """.trimIndent().toByteArray()
                }
            }
        val result = context.getBean(DesignCommands::class.java).save(DesignEdit(address, admin.userId, null), body)
        result.revision shouldBe 1L
    }

    @Test
    fun `workspace removal commits before a waiting first save of each kind`() {
        for (kind in DesignKind.entries) {
            val target = fresh(kind)
            val guard = context.getBean(WorkspaceDeletionGuard::class.java)
            lateinit var refused: CompletableFuture<String>
            guard.locked(target.workspaceId) {
                service.delete(admin, "race-${target.workspaceId}")
                val owner = metadataPid()
                refused = CompletableFuture.supplyAsync { shouldThrow<DatapipelinesException> { save(target) }.code }
                awaitPeer(owner)
                emptyList()
            }
            refused.get(15, TimeUnit.SECONDS) shouldBe "workspace.not_found"
            assertStored(target, 0)
            service.isActive(target.workspaceId) shouldBe false
        }
    }

    @Test
    fun `workspace removal waits for a first command and counts the committed identity in each family`() {
        for (kind in DesignKind.entries) {
            val target = fresh(kind)
            val actorPrincipal = admin
            val deletion =
                context.getBean(DesignWriter::class.java).locked(target) {
                    save(target)
                    val owner = metadataPid()
                    val peer =
                        CompletableFuture.supplyAsync {
                            shouldThrow<WorkspaceInUseException> { service.delete(actorPrincipal, "race-${target.workspaceId}") }
                        }
                    awaitPeer(owner)
                    peer
                }
            val refusal = deletion.get(15, TimeUnit.SECONDS)
            refusal.code shouldBe "workspace.in_use"
            refusal.status shouldBe 409
            refusal.details["counts"] shouldBe mapOf(kind.name.lowercase() + "s" to 1)
            assertStored(target, 1)
            service.isActive(target.workspaceId) shouldBe true
        }
    }

    @Test
    fun `workspace deactivation after a live read prevents both first commands and an empty workspace can be deleted`() {
        for (kind in DesignKind.entries) {
            val target = fresh(kind)
            service.isActive(target.workspaceId) shouldBe true
            service.deactivate(admin, "race-${target.workspaceId}")
            shouldThrow<DatapipelinesException> { save(target) }.code shouldBe "workspace.not_found"
            assertStored(target, 0)
        }
        val empty = fresh(DesignKind.SHAPE)
        service.delete(admin, "race-${empty.workspaceId}")
        service.isActive(empty.workspaceId) shouldBe false
    }

    private fun metadataPid(): Int = checkNotNull(sql.queryForObject("SELECT pg_backend_pid()", Int::class.java))

    private fun awaitPeer(owner: Int) {
        val waiting = "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (System.nanoTime() < deadline) {
            if (sql.queryForObject(waiting, Boolean::class.java, owner) == true) return
            Thread.sleep(20)
        }
        error("The workspace writer did not wait for the other transaction")
    }

    private fun assertStored(
        target: DesignAddress,
        expected: Int,
    ) {
        val workspace = target.workspaceId
        val content = context.getBean(WorkspaceContentCheck::class.java)
        val family = target.kind.name.lowercase()
        val counts = if (expected == 0) emptyMap() else mapOf("${family}s" to expected)
        content.nonDeletedCounts(workspace) shouldBe counts
        val count = "SELECT count(*) FROM ${family}s WHERE workspace_id = ? AND id = ? AND current_version IS NULL"
        sql.queryForObject(count, Int::class.java, workspace, target.id) shouldBe expected
        val versions = "SELECT count(*) FROM ${family}_versions WHERE workspace_id = ? AND object_id = ?"
        sql.queryForObject(versions, Int::class.java, workspace, target.id) shouldBe expected
    }
}
