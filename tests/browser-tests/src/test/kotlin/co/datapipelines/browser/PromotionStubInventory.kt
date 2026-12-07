package co.datapipelines.browser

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
 *
 * A copy of `tests/integration-tests`' `PromotionStubInventory`: the two test modules share no source set, and this one
 * has no JSON library, so the arms are written as text.
 */
internal object PromotionStubInventory {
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

    /** The lowest level whose `stored_releases` holds the API arm. */
    private const val API_LEVEL = 2

    /** A control character's escape: `\u` and four hex digits. */
    private const val HEX = 16
    private const val UNICODE_DIGITS = 4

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
        val arms =
            ARMS.map { (arm, family) ->
                rows.filter { it.family == family }.joinToString(",", "\"$arm\":[", "]") { row ->
                    """{"id":${quoted(row.id)},"name":${quoted(row.name)},"newest_version":${row.version},""" +
                        """"newest_hash":${quoted(row.hash)},"pointer":"release","current_version":${row.version}}"""
                }
            }
        val apis =
            endpoints?.let { list ->
                list.joinToString(",", "\"endpoints\":[", "]") { row ->
                    """{"path":${quoted(row.path)},"method":${quoted(row.method)},"newest_version":${row.version},""" +
                        """"newest_hash":${quoted(row.hash)},"pointer":${quoted(row.pointer)},"current_version":${row.currentVersion}}"""
                }
            }
        return (arms + listOfNotNull(apis)).joinToString(",", "{", "}")
    }

    /** [text] as a JSON string literal (this module has no JSON library: quote, backslash and control characters escaped). */
    private fun quoted(text: String): String =
        text
            .fold(StringBuilder("\"")) { out, c ->
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c < ' ' -> out.append("\\u").append(c.code.toString(HEX).padStart(UNICODE_DIGITS, '0'))
                    else -> out.append(c)
                }
            }.append('"')
            .toString()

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
}
