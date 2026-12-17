package co.datapipelines.browser

import java.sql.Connection

/**
 * Envelope v1 inventory document builder for browser stub targets (#1291 Gate 3).
 *
 * Pure string JSON builder (no Jackson compile dependency in `tests/browser-tests`).
 * Supports envelope v1 (`envelope_version: 1`, `families` map), legacy level-1 peer mode
 * (`legacyWithoutEnvelope = true`), and optional receipt lookup (`includeReceiptField = true`).
 */
internal object PromotionStubInventory {
    data class Row(
        val family: String,
        val id: String,
        val name: String,
        val version: Int,
        val hash: String,
        val visibility: String = "eligible",
        val pointer: String = "released",
        val currentVersion: Int? = version,
    )

    data class EndpointRow(
        val path: String,
        val method: String,
        val version: Int,
        val hash: String,
        val pointer: String = "none",
        val currentVersion: Int? = null,
        val visibility: String = "staged",
    )

    private const val API_LEVEL = 2
    private const val HEX = 16
    private const val UNICODE_DIGITS = 4

    private val ARMS =
        listOf(
            "templates" to "template",
            "parameter_sets" to "parameter_set",
            "pipelines" to "pipeline",
            "visualizations" to "visualization",
            "dashboards" to "dashboard",
        )

    private val TABLES =
        mapOf(
            "template" to Triple("templates", "template_id", true),
            "parameter_set" to Triple("parameter_sets", "parameter_set_id", false),
            "pipeline" to Triple("pipelines", "pipeline_id", false),
            "visualization" to Triple("visualizations", "visualization_id", false),
            "dashboard" to Triple("dashboards", "dashboard_id", false),
        )

    @Suppress("LongParameterList")
    fun document(
        workspace: String,
        olderLists: String,
        rows: List<Row>,
        deployment: String = "uat",
        authoringEnabled: Boolean = false,
        promotionSteps: Int = API_LEVEL,
        endpoints: List<EndpointRow> = emptyList(),
        legacyWithoutEnvelope: Boolean = false,
        includeReceiptField: Boolean = false,
        receiptJson: String? = null,
    ): String {
        val datasourcesJson = extractArray(olderLists, "datasources") ?: "[]"
        val lakeStatesJson = extractBoolean(olderLists, "lake_table_states") ?: "false"
        val receiptPart =
            if (includeReceiptField) {
                ""","receipt":${receiptJson ?: "null"}"""
            } else {
                ""
            }
        val bodyPart =
            if (legacyWithoutEnvelope) {
                val emptyArms = ARMS.joinToString(",", "{", "}") { (arm, _) -> "\"$arm\":[]" }
                """"promotion_steps":$promotionSteps,"stored_releases":$emptyArms"""
            } else {
                val families = familiesJson(rows, endpoints.takeIf { promotionSteps >= API_LEVEL || endpoints.isNotEmpty() })
                """"envelope_version":1,"families":$families"""
            }
        return """{"schema_version":1,"correlation_id":"stub","data":{"deployment":${quoted(deployment)},""" +
            """"authoring_enabled":$authoringEnabled,"business_enabled":false,"workspace":${quoted(workspace)},""" +
            """"datasources":$datasourcesJson,"lake_table_states":$lakeStatesJson,$bodyPart$receiptPart}}"""
    }

    private fun extractArray(
        raw: String,
        key: String,
    ): String? = Regex(""""$key"\s*:\s*(\[[^\]]*\])""").find(raw)?.groupValues?.get(1)

    private fun extractBoolean(
        raw: String,
        key: String,
    ): String? = Regex(""""$key"\s*:\s*(true|false)""").find(raw)?.groupValues?.get(1)

    private fun familiesJson(
        rows: List<Row>,
        endpoints: List<EndpointRow>?,
    ): String {
        val unknown = rows.map { it.family }.filter { family -> ARMS.none { it.second == family } }
        require(unknown.isEmpty()) { "not a built-in family: $unknown" }
        val builtIns =
            ARMS.map { (_, family) ->
                val list =
                    rows.filter { it.family == family }.joinToString(",", "[", "]") { row ->
                        """{"identity":[${quoted(row.id)}],"name":${quoted(row.name)},"version":${row.version},""" +
                            """"body_hash":${quoted(row.hash)},"format_version":1,"visibility":${quoted(row.visibility)},""" +
                            """"current_version":${row.currentVersion ?: "null"},"pointer_state":${quoted(row.pointer)}}"""
                    }
                """${quoted(family)}:{"transfer_classification":"portable","format_versions":[1],""" +
                    """"capabilities":{},"stored_releases":$list}"""
            }
        val api =
            endpoints?.let { list ->
                val rowsJson =
                    list.joinToString(",", "[", "]") { row ->
                        val pointer =
                            when (row.pointer) {
                                "release", "released" -> "released"
                                "draft" -> "draft"
                                else -> "none"
                            }
                        """{"identity":[${quoted(row.path)},${quoted(row.method)}],"name":${quoted("${row.method} ${row.path}")},""" +
                            """"version":${row.version},"body_hash":${quoted(row.hash)},"format_version":1,""" +
                            """"visibility":${quoted(row.visibility)},"current_version":${row.currentVersion ?: "null"},""" +
                            """"pointer_state":${quoted(pointer)}}"""
                    }
                """"api_endpoint":{"transfer_classification":"portable","format_versions":[1],""" +
                    """"capabilities":{"methods":["GET","POST","PUT","PATCH","DELETE"],"exact_pin":true,"request_body_modes":["json"]},""" +
                    """"stored_releases":$rowsJson}"""
            }
        return (builtIns + listOfNotNull(api)).joinToString(",", "{", "}")
    }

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

    fun rowOf(
        connect: () -> Connection,
        workspace: String,
        family: String,
        name: String,
    ): Row {
        val (table, foreignKey, byName) = TABLES[family] ?: throw IllegalArgumentException("not a built-in family: $family")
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
