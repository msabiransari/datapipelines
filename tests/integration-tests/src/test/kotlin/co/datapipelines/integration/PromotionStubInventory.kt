package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import java.sql.Connection

/**
 * #523 (§H, "Every test that plays a target") — the level-1 inventory document a STUB target answers. It keeps the
 * older lists as the calling test writes them, and adds `"promotion_steps": 1` and `stored_releases` with its five
 * arms, each written even when empty.
 *
 * A [Row] is what the stub target STORES of one source object. Under R2a an object is hidden by its OWN row and by
 * nothing else, so a test writes a row for every object it expects a promoter NOT to see. The row is read from the
 * SOURCE after the fixture exists ([rowOf]): its real id (a template's name), its name, its highest RELEASED number
 * and that release's hash, pointer `release`. N = T, so the object is not listed. An object the test expects to be
 * ADMITTED has no row (T = 0).
 */
object PromotionStubInventory {
    /** One stored object: [family] is the wire word (`template`, `parameter_set`, `pipeline`, `visualization`, `dashboard`). */
    data class Row(
        val family: String,
        val id: String,
        val name: String,
        val version: Int,
        val hash: String,
    )

    /**
     * One API the stub target stores (level 2): the route as stored ([path], [method]), its highest RELEASED number and
     * that release's hash, its pointer word and its current number.
     */
    data class EndpointRow(
        val path: String,
        val method: String,
        val version: Int,
        val hash: String,
        val pointer: String = "release",
        val currentVersion: Int? = version,
    )

    private val mapper = ObjectMapper()

    /** The five arms of `stored_releases`, in the wire's order, with the family word of each. */
    private val ARMS =
        listOf(
            "templates" to "template",
            "parameter_sets" to "parameter_set",
            "pipelines" to "pipeline",
            "visualizations" to "visualization",
            "dashboards" to "dashboard",
        )

    /** Each family's object table, the foreign key of its version table, and whether its identity is the NAME. */
    private val TABLES =
        mapOf(
            "template" to Triple("templates", "template_id", true),
            "parameter_set" to Triple("parameter_sets", "parameter_set_id", false),
            "pipeline" to Triple("pipelines", "pipeline_id", false),
            "visualization" to Triple("visualizations", "visualization_id", false),
            "dashboard" to Triple("dashboards", "dashboard_id", false),
        )

    /**
     * The whole envelope a stub answers: `data` holds [olderLists] (the members a test wrote before #523, a JSON
     * object's members WITHOUT braces, e.g. `"pipelines":[],"templates":[]`), the [deployment], the posture
     * ([authoringEnabled]), `promotion_steps` [promotionSteps] (1 unless a test plays a level-2 target) and the
     * `stored_releases` built from [rows] — with the API arm built from [endpoints] at level 2 or more.
     */
    @Suppress("LongParameterList") // the envelope's members, each defaulted to the level-1 stub every older test plays
    fun document(
        workspace: String,
        olderLists: String,
        rows: List<Row>,
        deployment: String = "uat",
        authoringEnabled: Boolean = false,
        promotionSteps: Int = 1,
        endpoints: List<EndpointRow> = emptyList(),
    ): String {
        val members = if (olderLists.isBlank()) "" else "$olderLists,"
        val stored = storedReleases(rows, endpoints.takeIf { promotionSteps >= API_LEVEL })
        return """{"schema_version":1,"correlation_id":"stub","data":{"deployment":"$deployment","authoring_enabled":$authoringEnabled,""" +
            """"workspace":"$workspace",$members"promotion_steps":$promotionSteps,"stored_releases":$stored}}"""
    }

    /** The lowest level whose `stored_releases` holds the API arm. */
    private const val API_LEVEL = 2

    /**
     * `stored_releases` alone: the five arms, every row's members in §A's order; the sixth, `endpoints`, written when
     * [endpoints] is given (a level-2 target), each row's six members in order.
     */
    fun storedReleases(
        rows: List<Row>,
        endpoints: List<EndpointRow>? = null,
    ): String {
        val unknown = rows.map { it.family }.filter { family -> ARMS.none { it.second == family } }
        require(unknown.isEmpty()) { "not a level-1 family: $unknown" }
        val node = mapper.createObjectNode()
        ARMS.forEach { (arm, family) ->
            val list = node.putArray(arm)
            rows.filter { it.family == family }.forEach { row ->
                list
                    .addObject()
                    .put("id", row.id)
                    .put("name", row.name)
                    .put("newest_version", row.version)
                    .put("newest_hash", row.hash)
                    .put("pointer", "release")
                    .put("current_version", row.version)
            }
        }
        endpoints?.let { list -> node.putArray("endpoints").also { arm -> list.forEach { endpointRow(arm, it) } } }
        return mapper.writeValueAsString(node)
    }

    /** One API row of the `endpoints` arm, its six members in order; a null current number is written as null. */
    private fun endpointRow(
        arm: com.fasterxml.jackson.databind.node.ArrayNode,
        row: EndpointRow,
    ) {
        val written =
            arm
                .addObject()
                .put("path", row.path)
                .put("method", row.method)
                .put("newest_version", row.version)
                .put("newest_hash", row.hash)
                .put("pointer", row.pointer)
        row.currentVersion?.let { written.put("current_version", it) } ?: written.putNull("current_version")
    }

    /**
     * The row at N = T for the source object [name] of [family] in [workspace]: its highest RELEASED version and that
     * version's stored hash, read through [connect] (the source's database). Fails when the object has no release.
     */
    fun rowOf(
        connect: () -> Connection,
        workspace: String,
        family: String,
        name: String,
    ): Row {
        val (table, foreignKey, byName) = TABLES[family] ?: throw IllegalArgumentException("not a level-1 family: $family")
        val versions = table.removeSuffix("s") + "_versions"
        val sql =
            "SELECT o.id::text AS id, v.version, v.body_hash FROM $table o JOIN workspaces w ON w.id = o.workspace_id " +
                "JOIN $versions v ON v.$foreignKey = o.id WHERE w.name = ? AND o.name = ? AND v.status = 'RELEASED' " +
                "ORDER BY v.version DESC LIMIT 1"
        connect().use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, workspace)
                statement.setString(2, name)
                statement.executeQuery().use { rs ->
                    check(rs.next()) { "$family '$name' has no RELEASED version in workspace '$workspace'" }
                    return Row(family, if (byName) name else rs.getString("id"), name, rs.getInt("version"), rs.getString("body_hash"))
                }
            }
        }
    }

    /**
     * level 2 — the API row at N = T for the source route ([path], [method]) in [workspace]: its highest RELEASED version
     * and that version's stored hash, read through [connect]. Fails when the route has no release.
     */
    fun endpointRowOf(
        connect: () -> Connection,
        workspace: String,
        path: String,
        method: String = "GET",
    ): EndpointRow {
        val sql =
            "SELECT v.version, v.body_hash FROM published_endpoints e JOIN workspaces w ON w.id = e.workspace_id " +
                "JOIN published_endpoint_versions v ON v.endpoint_id = e.id WHERE w.name = ? AND e.path_pattern = ? " +
                "AND e.method = ? AND v.status = 'RELEASED' ORDER BY v.version DESC LIMIT 1"
        connect().use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, workspace)
                statement.setString(2, path)
                statement.setString(3, method)
                statement.executeQuery().use { rs ->
                    check(rs.next()) { "$method $path has no RELEASED version in workspace '$workspace'" }
                    return EndpointRow(path, method, rs.getInt("version"), rs.getString("body_hash"))
                }
            }
        }
    }
}
