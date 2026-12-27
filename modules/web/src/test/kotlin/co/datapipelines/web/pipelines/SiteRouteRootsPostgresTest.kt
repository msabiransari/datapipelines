package co.datapipelines.web.pipelines

import co.datapipelines.application.pages.WorkspaceSettlement
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * #1349 P-10: the enrolled root reader visits every page version a site route of the workspace retains, the active
 * route of an enabled site and the inactive route of a disabled (resumable) one alike, and nothing of another
 * workspace; under a confirmed hold it refuses with 409 page.recovery_hold before accepting any root.
 */
class SiteRouteRootsPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val actor = UUID.randomUUID()
    private val workspace = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val tag = UUID.randomUUID().toString().take(8)
    private lateinit var peer: WorkspaceAuthority
    private lateinit var roots: SiteRouteRoots

    @BeforeEach
    fun seed() {
        for (id in listOf(workspace, other)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Roots')", id, "sr-$id") shouldBe 1
        }
        val journal = Files.createDirectory(root.resolve("journal"))
        Files.createFile(journal.resolve("writer.lock"))
        val history = DirectoryWitness(journal, identity)
        history.provision(1L, "enrolled".toByteArray())
        peer = WorkspaceAuthority(history)
        val continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        // Site rows exist only through a settled operation of a joined workspace (rows without membership read as held).
        val settlement = WorkspaceSettlement(continuity, peer, TransactionTemplate(DataSourceTransactionManager(source)), jdbc)

        fun settled(
            workspaceId: UUID,
            effect: () -> Unit,
        ) {
            val reservation = settlement.reserve(continuity.pin(workspaceId), UUID.randomUUID()) {}
            settlement.write(reservation, {}) {
                effect()
                null
            }
        }
        settled(workspace) {
            val enabled = site(workspace, "live-$tag", enabled = true)
            val disabled = site(workspace, "paused-$tag", enabled = false)
            route(workspace, enabled, page(workspace, "b-home", 2), 2, active = true)
            route(workspace, disabled, page(workspace, "a-about", 1), 1, active = false)
        }
        settled(other) { route(other, site(other, "elsewhere-$tag", enabled = true), page(other, "c-other", 1), 1, active = true) }
        roots = SiteRouteRoots(NamedParameterJdbcTemplate(jdbc), continuity)
    }

    @Test
    fun `every retained route of the workspace is a root, active or resumable, and no other workspace's`() {
        val visited = mutableListOf<Pair<LogicalObjectKey, Int>>()
        roots.visit(workspace) { key, version -> visited += key to version } shouldBe true
        visited shouldBe listOf(LogicalObjectKey.of("a-about") to 1, LogicalObjectKey.of("b-home") to 2)
    }

    @Test
    fun `a held workspace refuses before any root is accepted`() {
        peer.close(peer.observe(ContinuityScope(identity.installation, workspace)))
        val visited = mutableListOf<LogicalObjectKey>()
        val refused = shouldThrow<DatapipelinesException> { roots.visit(workspace) { key, _ -> visited += key } }
        refused.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        visited shouldBe emptyList()
        roots.visit(other) { key, _ -> visited += key } shouldBe true
        visited shouldBe listOf(LogicalObjectKey.of("c-other"))
    }

    private fun site(
        workspaceId: UUID,
        name: String,
        enabled: Boolean,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, ?, ?, 1, '{}'::jsonb, '{}'::jsonb)",
            id,
            workspaceId,
            name,
            enabled,
        ) shouldBe 1
        return id
    }

    private fun page(
        workspaceId: UUID,
        name: String,
        versions: Int,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO pages(id, workspace_id, name, next_version) VALUES (?, ?, ?, ?)", id, workspaceId, name, versions + 1)
        for (version in 1..versions) {
            jdbc.update(
                "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, pins_json, " +
                    "requirements_json, created_by, released_at, released_by) VALUES (?, ?, ?, 'RELEASED', 1, '{}'::jsonb, ?, " +
                    "'[]'::jsonb, '[]'::jsonb, ?, NOW(), ?)",
                workspaceId,
                id,
                version,
                "0".repeat(64),
                actor,
                actor,
            ) shouldBe 1
        }
        return id
    }

    private fun route(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        active: Boolean,
    ) {
        jdbc.update(
            "INSERT INTO site_routes(workspace_id, site_id, page_id, exposed_version, route, skeleton, active) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
            workspaceId,
            siteId,
            pageId,
            version,
            "/r-$pageId",
            "/r-$pageId",
            active,
        ) shouldBe 1
    }
}
