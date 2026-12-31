package co.datapipelines.integration

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * What a workspace holds: its rows by table; the receipts of its successful actions, which is where Pages commands record
 * them (`site_operations` and the content store's `content_operations`); and the platform audit rows that name it, by event.
 */
internal class IsolationEffects(
    val rows: Map<String, List<String>>,
    val receipts: Map<String, Long>,
    val audit: Map<String, Long>,
)

/** Reads everything one workspace owns, so a sweep can prove it changed nothing (`1354-r2.3`, closing check 4). */
internal class PagesIsolationState(
    private val rig: PagesIsolationRig.Booted,
) {
    private val db = owner(rig.dbUrl)

    /** The content store of one workspace, read as its owner. */
    fun store(at: PagesIsolationRig.Coordinates): JdbcTemplate = owner("${rig.dbUrl}?currentSchema=${at.schema}")

    fun effects(
        at: PagesIsolationRig.Coordinates,
        identifiers: Collection<String>,
    ) = IsolationEffects(
        rows(at),
        mapOf(
            "site_operations" to
                count("SELECT count(*) FROM site_operations WHERE status = 'COMMITTED' AND workspace_id = ?", at.workspace),
            "content_operations" to count("SELECT count(*) FROM \"${at.schema}\".content_operations WHERE outcome = 'COMMITTED'"),
        ),
        audit(identifiers),
    )

    /** Writes one audit row that names a workspace, to prove that the audit read finds such a row. */
    fun plantAuditRow(
        event: String,
        workspace: UUID,
    ) = db.update(
        "INSERT INTO audit_log(event, details_json) VALUES (?, jsonb_build_object('workspace_id', ?::text))",
        event,
        workspace.toString(),
    )

    private fun count(
        sql: String,
        vararg args: Any,
    ): Long = requireNotNull(db.queryForObject(sql, Long::class.java, *args))

    /** Every metadata row that names the workspace or its site, and every row of its content store, by table. */
    private fun rows(at: PagesIsolationRig.Coordinates): Map<String, List<String>> {
        val byWorkspace = tables("public", "workspace_id").minus(AUDIT)
        val bySite = tables("public", "site_id") - byWorkspace
        val metadata =
            byWorkspace.associateWith { dump("public.$it", "workspace_id::text = ?", at.workspace.toString()) } +
                bySite.associateWith { dump("public.$it", "site_id::text = ?", at.site.toString()) } +
                ("workspaces" to dump("public.workspaces", "id = ?::uuid", at.workspace.toString()))
        val content = tables(at.schema, null).associate { "content.$it" to dump("\"${at.schema}\".$it", "TRUE") }
        return (metadata + content).filterValues { it.isNotEmpty() }
    }

    /** Audit rows that name any of the identifiers, by event. */
    private fun audit(identifiers: Collection<String>): Map<String, Long> =
        db
            .query(
                "SELECT event, count(*) AS n FROM audit_log a WHERE EXISTS " +
                    "(SELECT 1 FROM unnest(string_to_array(?, ',')) x WHERE strpos(to_jsonb(a)::text, x) > 0) GROUP BY event",
                { rs, _ -> rs.getString("event") to rs.getLong("n") },
                identifiers.joinToString(","),
            ).toMap()

    /** Preview grants, sessions and handoffs now held in the shared cache. */
    fun previewKeys(): Set<String> = PagesTwoPeerHelpers.listRedisKeys(rig.redis.host, rig.redis.firstMappedPort, "dp:pages:pv:*")

    private fun tables(
        schema: String,
        column: String?,
    ): Set<String> =
        db
            .queryForList(
                "SELECT t.table_name FROM information_schema.tables t WHERE t.table_schema = ? AND t.table_type = 'BASE TABLE' " +
                    "AND (?::text IS NULL OR EXISTS (SELECT 1 FROM information_schema.columns c WHERE c.table_schema = t.table_schema " +
                    "AND c.table_name = t.table_name AND c.column_name = ?))",
                String::class.java,
                schema,
                column,
                column,
            ).filterNotNull()
            .toSortedSet()

    private fun dump(
        table: String,
        condition: String,
        vararg args: Any,
    ): List<String> =
        db.queryForList("SELECT to_jsonb(t)::text FROM $table t WHERE $condition ORDER BY 1", String::class.java, *args).filterNotNull()

    private fun owner(url: String) = JdbcTemplate(DriverManagerDataSource(url, rig.postgres.username, rig.postgres.password))

    private companion object {
        const val AUDIT = "audit_log"
    }
}
