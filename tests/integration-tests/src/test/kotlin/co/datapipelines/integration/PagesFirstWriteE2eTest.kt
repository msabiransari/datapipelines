package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceInUseException
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PortableDesign
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.WriterBusy
import co.datapipelines.web.api.ApiErrorCatalog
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

    private fun definition(address: DesignAddress): ByteArray =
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

    private fun save(address: DesignAddress) {
        val body = definition(address)
        val result = context.getBean(DesignCommands::class.java).save(DesignEdit(address, admin.userId, null), body)
        result.revision shouldBe 1L
    }

    private fun receive(address: DesignAddress) {
        val kind = address.kind
        val workspace = address.workspaceId
        val body = definition(address).decodeToString()
        val bytes = """{"definition":$body,"version":1,"pins":[]}""".toByteArray()
        val candidate = PortableDesign.decode(kind, bytes, 1, bytes.size, 64)
        val storage =
            DesignTransferStorage(
                kind,
                sql,
                context.getBean(DesignCommands::class.java),
                context.getBean(DesignWriter::class.java),
                context.getBean(DesignCompatibility::class.java),
            )
        val outcome = storage.port.saveRelease(SaveContext(OwnerScope.Workspace(workspace), actor), candidate, candidate.digest)
        (outcome is SaveOutcome.Added) shouldBe true
    }

    @Test
    fun `workspace removal commits before a waiting first save of each kind`() {
        deleteFirst(false, ::save)
    }

    @Test
    fun `workspace deletion commits before a direct receive of either family`() {
        deleteFirst(true, ::receive)
    }

    private fun deleteFirst(
        received: Boolean,
        write: (DesignAddress) -> Unit,
    ) {
        for (kind in DesignKind.entries) {
            val target = fresh(kind)
            val guard = context.getBean(WorkspaceDeletionGuard::class.java)
            lateinit var refused: CompletableFuture<DatapipelinesException>
            guard.locked(target.workspaceId) {
                service.delete(admin, "race-${target.workspaceId}")
                val owner = metadataPid()
                refused = CompletableFuture.supplyAsync { shouldThrow<DatapipelinesException> { write(target) } }
                awaitPeer(owner)
                emptyList()
            }
            assertAbsent(refused.get(15, TimeUnit.SECONDS))
            assertStored(target, 0, received)
            service.isActive(target.workspaceId) shouldBe false
        }
    }

    @Test
    fun `workspace removal waits for a first command and counts the committed identity in each family`() {
        writeFirst(false, ::save)
    }

    @Test
    fun `a direct receive blocks deletion and counts one object in either family`() {
        writeFirst(true, ::receive)
    }

    private fun writeFirst(
        received: Boolean,
        write: (DesignAddress) -> Unit,
    ) {
        for (kind in DesignKind.entries) {
            val target = fresh(kind)
            val actorPrincipal = admin
            val deletion =
                context.getBean(DesignWriter::class.java).locked(target) {
                    write(target)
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
            assertStored(target, 1, received)
            service.isActive(target.workspaceId) shouldBe true
        }
    }

    @Test
    fun `workspace deactivation after a live read prevents both first commands and an empty workspace can be deleted`() {
        inactiveFirst(false, ::save)
    }

    @Test
    fun `deactivation prevents direct receive without changing either family`() {
        inactiveFirst(true, ::receive)
    }

    private fun inactiveFirst(
        received: Boolean,
        write: (DesignAddress) -> Unit,
    ) {
        for (kind in DesignKind.entries) {
            val target = fresh(kind)
            service.isActive(target.workspaceId) shouldBe true
            service.deactivate(admin, "race-${target.workspaceId}")
            val before = snapshot(target)
            assertAbsent(shouldThrow<DatapipelinesException> { write(target) })
            snapshot(target) shouldBe before
            assertStored(target, 0, received)
            val control = fresh(kind)
            write(control)
            assertStored(control, 1, received)
        }
        val empty = fresh(DesignKind.SHAPE)
        service.delete(admin, "race-${empty.workspaceId}")
        service.isActive(empty.workspaceId) shouldBe false
    }

    private fun assertAbsent(refusal: DatapipelinesException) {
        refusal.code shouldBe "workspace.not_found"
        ApiErrorCatalog.statusFor(refusal.code).value() shouldBe 404
        refusal.details.isEmpty() shouldBe true
    }

    private fun snapshot(address: DesignAddress): List<String> =
        listOf("workspaces", "pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version").map { table ->
            val column = if (table == "workspaces") "id" else "workspace_id"
            val query = "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]')::text FROM $table t WHERE $column = ?"
            requireNotNull(sql.queryForObject(query, String::class.java, address.workspaceId))
        }

    @Test
    fun `first receive and first save respect the same workspace wait and can retry after unlock`() {
        for (kind in DesignKind.entries) {
            for (received in listOf(true, false)) {
                assertFirstWriterBusy(kind, received)
            }
        }
    }

    private fun assertFirstWriterBusy(
        kind: DesignKind,
        received: Boolean,
    ) {
        val target = fresh(kind)
        val before = snapshot(target)

        fun write() = if (received) receive(target) else save(target)
        context.getBean("dataSource", DataSource::class.java).connection.use { holder ->
            holder.autoCommit = false
            try {
                lockWorkspace(holder, target.workspaceId)
                val refusal = shouldThrow<DatapipelinesException> { write() }
                refusal.code shouldBe "${kind.name.lowercase()}.release.busy"
                ApiErrorCatalog.statusFor(refusal.code).value() shouldBe 409
                refusal.message shouldBe WriterBusy.MESSAGE
                refusal.details.keys shouldBe setOf(WriterBusy.DETAIL_LOCK_WAIT_SECONDS)
                (refusal.details[WriterBusy.DETAIL_LOCK_WAIT_SECONDS] as Int > 0) shouldBe true
                snapshot(target) shouldBe before
            } finally {
                holder.rollback()
            }
        }
        write()
        assertStored(target, 1, received)
    }

    private fun lockWorkspace(
        holder: java.sql.Connection,
        id: UUID,
    ) {
        holder.prepareStatement("SELECT id FROM workspaces WHERE id = ? FOR NO KEY UPDATE").use {
            it.setObject(1, id)
            it.executeQuery().use { rows -> rows.next() shouldBe true }
        }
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
        received: Boolean,
    ) {
        val workspace = target.workspaceId
        val content = context.getBean(WorkspaceContentCheck::class.java)
        val family = target.kind.name.lowercase()
        val counts = if (expected == 0) emptyMap() else mapOf("${family}s" to expected)
        content.nonDeletedCounts(workspace) shouldBe counts
        val count = "SELECT count(*) FROM ${family}s WHERE workspace_id = ? AND current_version IS NULL"
        val versions = "SELECT count(*) FROM ${family}_versions WHERE workspace_id = ?"
        val staged = "SELECT count(*) FROM promotion_staged_version WHERE workspace_id = ?"
        sql.queryForObject(staged, Int::class.java, workspace) shouldBe 0
        if (received) {
            sql.queryForObject(count, Int::class.java, workspace) shouldBe expected
            sql.queryForObject(versions, Int::class.java, workspace) shouldBe expected
            val released = "$versions AND status='RELEASED' AND version=1 AND pins_json='[]'::jsonb"
            sql.queryForObject(released, Int::class.java, workspace) shouldBe expected
        } else {
            sql.queryForObject("$count AND id = ?", Int::class.java, workspace, target.id) shouldBe expected
            sql.queryForObject("$versions AND object_id = ?", Int::class.java, workspace, target.id) shouldBe expected
        }
    }
}
