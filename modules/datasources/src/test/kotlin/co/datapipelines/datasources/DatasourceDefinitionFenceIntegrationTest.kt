package co.datapipelines.datasources

import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #1349 A2, the datasources side of the definition fence: the outermost guarded definition write hands its affected
 * set (stored owner, every grantee and any extra workspace) to the [DatasourceGrantFence]; the set re-read under the
 * datasource key must equal the planned one or the write refuses with [DefinitionSetChanged] before [block] runs; a
 * nested definition write and the unguarded shape never reach the fence; and the default fence runs the write
 * unplanned. A null result travels through the fence unchanged.
 */
class DatasourceDefinitionFenceIntegrationTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val transactions = TransactionTemplate(DataSourceTransactionManager(SharedPostgres.dataSource()))
    private val actor =
        UUID.randomUUID().let { id ->
            SharedPostgres.insertHumanUser(
                jdbc = jdbc.jdbcTemplate,
                id = id,
                email = "$id@x.invalid",
                displayName = "F",
                provider = "test",
                providerSubject = id.toString(),
                isActive = true,
                isAdmin = false,
            )
        }
    private val owner = workspace()
    private val grantee = workspace()
    private val extra = workspace()
    private val name = "fence-${UUID.randomUUID().toString().take(8)}"

    private class Recording(
        private val replan: Set<UUID>? = null,
    ) : DatasourceGrantFence {
        val planned = mutableListOf<Set<UUID>?>()

        override fun <T : Any> around(
            datasourceName: String,
            workspaceId: UUID,
            change: () -> T,
        ): T = change()

        override fun <T : Any> definition(
            datasourceName: String,
            affected: () -> Set<UUID>,
            change: (Set<UUID>?) -> T,
        ): T {
            val plan = replan ?: affected()
            planned += plan
            return change(plan)
        }
    }

    @Test
    fun `the outermost definition write plans owner, grantees and extras through the fence and runs once`() {
        registered()
        val fence = Recording()
        val writes = DatasourceWriteGuarding(jdbc, transactions, MetadataWriterGuard.NONE) { fence }
        var ran = 0
        val result: String? = writes.definition(name, listOf(extra, null)) { ran++.let { null } }
        result shouldBe null
        ran shouldBe 1
        fence.planned shouldBe listOf(setOf(owner, grantee, extra))
    }

    @Test
    fun `a set changed since planning refuses before the write and a nested write never reaches the fence`() {
        registered()
        val stale = Recording(replan = setOf(owner))
        var ran = 0
        shouldThrow<DefinitionSetChanged> {
            DatasourceWriteGuarding(jdbc, transactions, MetadataWriterGuard.NONE) { stale }.definition(name) { ran++ }
        }
        ran shouldBe 0
        val outer = Recording()
        val writes = DatasourceWriteGuarding(jdbc, transactions, MetadataWriterGuard.NONE) { outer }
        writes.inTransaction { writes.definition(name) { ran++ } }
        ran shouldBe 1
        outer.planned shouldBe emptyList<Set<UUID>?>()
        DatasourceWriteGuarding(null, null, MetadataWriterGuard.NONE) { error("unguarded never fences") }.definition(name) { ran++ }
        ran shouldBe 2
        DatasourceWriteGuarding(jdbc, transactions, MetadataWriterGuard.NONE).definition(name) { ran++ }
        ran shouldBe 3
        DatasourceGrantFence.NONE.definition(name, { error("the default fence plans nothing") }) { planned -> listOf(planned) } shouldBe
            listOf(null)
    }

    private fun registered() {
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by, owner_workspace_id) " +
                "VALUES (:name, 'F', 'POSTGRES', 'jdbc:postgresql://f.invalid/db', 'none', :actor, :owner)",
            mapOf("name" to name, "actor" to actor, "owner" to owner),
        ) shouldBe 1
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (:name, :grantee, :actor)",
            mapOf("name" to name, "grantee" to grantee, "actor" to actor),
        ) shouldBe 1
    }

    private fun workspace(): UUID =
        insert(
            "workspaces",
            "INSERT INTO workspaces(id, name, display_name) VALUES (CAST(:id AS uuid), 'f-' || :id, 'F')",
        )

    private fun insert(
        table: String,
        sql: String,
    ): UUID =
        UUID.randomUUID().also {
            check(jdbc.update(sql, mapOf("id" to it.toString())) == 1) { "one $table row" }
        }
}
