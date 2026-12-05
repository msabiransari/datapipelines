package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import java.lang.reflect.InvocationTargetException
import java.sql.Connection
import java.sql.DriverManager

/**
 * **The read-only inventory of stored versions that mention `end_user_id` (#1124 r2, C3 H3.1).**
 *
 * The question an operator asks before the first dashboard depends on the end user's id: which stored version —
 * current or not, released, discarded or draft — already uses the name in a way this version refuses or now gives a
 * meaning? One read-only, repeatable-read transaction with a statement timeout reads EVERY row of the four version
 * tables (`pipeline_versions`, `parameter_set_versions`, `dashboard_versions`, `template_versions`); the text match
 * only counts candidates, and every version is then read with the PRODUCT'S OWN readers, never judged by text alone:
 *
 * - a pipeline version by `PipelineDeserializer` (written back by `PipelineSerializer` for its pins), its declaration
 *   judged by `EndUserParameter.shapeProblems` (the rule the save, the import and the restore apply) — a finding per
 *   wrong part: `type`, `not_required`, `cardinality`;
 * - a parameter-set version by `ParameterSetJson.readBody` — a control of that name is a `set_control` finding;
 * - a dashboard version by `ArtifactJson.readDashboard` — a source binding is `dashboard_binding`, an outgoing override
 *   `dashboard_override`;
 * - a template version only through a PIN, read at the pinned version — a DQL or other template node of a pipeline
 *   version (the rule of `PipelineDependencySource.pinsOf`: a CALCULATOR pins nothing, a PIPELINE node pins its child)
 *   and the `source.template` of a set's control — by `SqlBindScanner.scan`: a pinned query that binds `:end_user_id`
 *   is `query_binds`. A template no stored version pins can never run, so it is counted and not reported.
 *
 * A version the product's reader refuses is reported as `unreadable`, never skipped. The report carries, per finding:
 * table, object name, version, whether it is the current version, its lifecycle status, the field's path and the kind;
 * and the coverage: rows read against each table's row count, text candidates, findings per kind, and the pinning
 * versions that reach a binding query only through a pin. It never carries a body.
 *
 * The product's modules are not on this test module's compile classpath (module-structure §4.2 allows only `app`), so
 * the readers are reached by name at run time, from the application's own classes on the runtime classpath.
 */
class EndUserStoredVersionInventory(
    private val jdbcUrl: String,
    private val username: String,
    private val password: String,
) {
    /** One stored position that uses the name. */
    data class Finding(
        val table: String,
        val objectName: String,
        val version: Int,
        val current: Boolean,
        val status: String,
        val field: String,
        val kind: String,
        val via: String? = null,
    ) {
        /** The comparable identity a test asserts: table, object, version, field, kind. */
        val key: String = "$table $objectName v$version $field $kind"

        override fun toString(): String =
            "$key (${if (current) "current" else "not current"}, $status${via?.let { ", through $it" } ?: ""})"
    }

    /** What one table contributed. */
    data class Coverage(
        val table: String,
        val rowCount: Int,
        val rowsRead: Int,
        val candidates: Int,
    )

    /** One run's answer. */
    data class Report(
        val coverage: List<Coverage>,
        val findings: List<Finding>,
        val reachedOnlyThroughPin: List<String>,
    ) {
        val perKind: Map<String, Int> get() = findings.groupingBy { it.kind }.eachCount().toSortedMap()

        /** The printable report: counts, then one line per finding; no body, no credential. */
        fun lines(): List<String> =
            coverage.map { "table ${it.table}: rows ${it.rowCount}, read ${it.rowsRead}, text candidates ${it.candidates}" } +
                "findings per kind: $perKind" +
                "versions reaching a binding query only through a pin: ${reachedOnlyThroughPin.size} $reachedOnlyThroughPin" +
                findings.map { "finding $it" }
    }

    /** One stored version, as the transaction read it. */
    private data class Row(
        val table: String,
        val workspaceId: String,
        val objectName: String,
        val version: Int,
        val current: Boolean,
        val status: String,
        val body: String,
        val candidate: Boolean,
    )

    /** A template a stored version pins: (workspace, template name, version), and who pins it from which field. */
    private data class Pin(
        val workspaceId: String,
        val template: String,
        val version: Int,
        val from: String,
    )

    fun run(): Report =
        DriverManager.getConnection(jdbcUrl, username, password).use { connection ->
            connection.autoCommit = false
            try {
                connection.createStatement().use {
                    it.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
                    it.execute("SET LOCAL statement_timeout = '$STATEMENT_TIMEOUT'")
                }
                inventory(connection)
            } finally {
                connection.rollback()
            }
        }

    private fun inventory(connection: Connection): Report {
        val pipelines = read(connection, PIPELINES)
        val sets = read(connection, SETS)
        val dashboards = read(connection, DASHBOARDS)
        val templates = read(connection, TEMPLATES)
        val pins = mutableListOf<Pin>()
        val findings = mutableListOf<Finding>()
        pipelines.forEach { row -> findings += pipelineFindings(row, pins) }
        sets.forEach { row -> findings += setFindings(row, pins) }
        dashboards.forEach { row -> findings += dashboardFindings(row) }
        val templateFindings = walkPins(pins, templates)
        findings += templateFindings
        val pinners = templateFindings.flatMap { it.via.orEmpty().split("; ") }.toSet()
        val textCandidates = (pipelines + sets).filter { it.candidate }.map(::label).toSet()
        val coverage =
            listOf(PIPELINES to pipelines, SETS to sets, DASHBOARDS to dashboards, TEMPLATES to templates).map { (table, rows) ->
                Coverage(table.name, count(connection, table), rows.size, rows.count { it.candidate })
            }
        return Report(
            coverage = coverage,
            findings = findings.sortedBy { it.key },
            reachedOnlyThroughPin =
                pinners
                    .map(::pinnerOf)
                    .distinct()
                    .filter { it !in textCandidates }
                    .sorted(),
        )
    }

    // ------------------------------------------------------------------------- reading

    /** Every row of [table], with its object, its current pointer and whether its text mentions the name. */
    private fun read(
        connection: Connection,
        table: Table,
    ): List<Row> {
        val query =
            "SELECT o.workspace_id::text AS ws, o.name AS object_name, v.version, " +
                "(o.current_version IS NOT NULL AND o.current_version = v.version) AS is_current, v.status, " +
                "v.${table.bodyColumn}::text AS body, strpos(v.${table.bodyColumn}::text, '$NAME') > 0 AS candidate " +
                "FROM ${table.name} v JOIN ${table.parent} o ON o.id = v.${table.parentKey} ORDER BY o.name, v.version"
        return connection.createStatement().use { statement ->
            statement.executeQuery(query).use { rs ->
                buildList {
                    while (rs.next()) {
                        val row =
                            Row(
                                table = table.name,
                                workspaceId = rs.getString("ws"),
                                objectName = rs.getString("object_name"),
                                version = rs.getInt("version"),
                                current = rs.getBoolean("is_current"),
                                status = rs.getString("status"),
                                body = rs.getString("body"),
                                candidate = rs.getBoolean("candidate"),
                            )
                        if (keep(row)) add(row)
                    }
                }
            }
        }
    }

    /** Every version is read: current or not, released, discarded or draft. */
    private fun keep(row: Row): Boolean = row.version > 0

    private fun count(
        connection: Connection,
        table: Table,
    ): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM ${table.name}").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }

    // ------------------------------------------------------------------------- judging, with the product's readers

    private fun pipelineFindings(
        row: Row,
        pins: MutableList<Pin>,
    ): List<Finding> {
        val pipeline = Readers.pipeline(row.body) ?: return listOf(finding(row, "body", UNREADABLE))
        val tree = MAPPER.readTree(Readers.writePipeline(pipeline))
        tree.path("nodes").forEachIndexed { index, node ->
            val type = node.path("type").asText()
            val template = node.path("template")
            if (type != "CALCULATOR" && type != "PIPELINE" && template.has("id")) {
                pins += pin(row, template, "nodes[$index].template")
            }
        }
        val declared = Readers.parameters(pipeline)[NAME] ?: return emptyList()
        return Readers.shapeProblems(declared).map { reason -> finding(row, "parameters.$NAME", "declaration_$reason") }
    }

    private fun setFindings(
        row: Row,
        pins: MutableList<Pin>,
    ): List<Finding> {
        val tree = Readers.parameterSet(row.body)?.let(MAPPER::readTree) ?: return listOf(finding(row, "body", UNREADABLE))
        return tree.path("parameters").mapIndexedNotNull { index, control ->
            val template = control.path("source").path("template")
            if (template.has("id")) {
                pins += pin(row, template, "parameters[$index].source.template")
            }
            if (control.path("name").asText() == NAME) finding(row, "parameters[$index]", "set_control") else null
        }
    }

    private fun dashboardFindings(row: Row): List<Finding> {
        val tree = Readers.dashboard(row.body)?.let(MAPPER::readTree) ?: return listOf(finding(row, "body", UNREADABLE))
        val bindings =
            tree.path("sources").mapIndexedNotNull { index, source ->
                if (source.path("parameters").has(NAME)) finding(row, "sources[$index].parameters.$NAME", "dashboard_binding") else null
            }
        val outgoing = tree.path("outgoing_overrides")
        val overrides =
            outgoing.fieldNames().asSequence().toList().mapNotNull { source ->
                if (outgoing.path(source).has(NAME)) finding(row, "outgoing_overrides.$source.$NAME", "dashboard_override") else null
            }
        return bindings + overrides
    }

    /** Each pinned template version, read at the pinned version; a query binding the name is reported once, with who pins it. */
    private fun walkPins(
        pins: List<Pin>,
        templates: List<Row>,
    ): List<Finding> {
        val byPin = templates.associateBy { Triple(it.workspaceId, it.objectName, it.version) }
        return pins
            .groupBy { Triple(it.workspaceId, it.template, it.version) }
            .mapNotNull { (key, pinners) ->
                val row = byPin[key] ?: return@mapNotNull null
                if (NAME in Readers.bindNames(row.body)) {
                    finding(row, "body", "query_binds").copy(via = pinners.map { it.from }.sorted().joinToString("; "))
                } else {
                    null
                }
            }
    }

    private fun finding(
        row: Row,
        field: String,
        kind: String,
    ) = Finding(row.table, row.objectName, row.version, row.current, row.status, field, kind)

    private fun label(row: Row): String = "${row.table} ${row.objectName} v${row.version}"

    private fun pin(
        row: Row,
        template: com.fasterxml.jackson.databind.JsonNode,
        field: String,
    ) = Pin(row.workspaceId, template.path("id").asText(), template.path("version").asInt(), "${label(row)} $field")

    /** The pinning version a `via` entry names (`<table> <name> v<n> <field>` → `<table> <name> v<n>`). */
    private fun pinnerOf(via: String): String = via.substringBeforeLast(' ')

    /** The product's own readers, reached by name (see the class KDoc). A reader's refusal reads as null. */
    private object Readers {
        private val pipelineDeserializer = Class.forName("co.datapipelines.pipeline.PipelineDeserializer").getConstructor().newInstance()
        private val pipelineClass = Class.forName("co.datapipelines.pipeline.Pipeline")
        private val parameterClass = Class.forName("co.datapipelines.pipeline.Parameter")
        private val pipelineSerializer = Class.forName("co.datapipelines.pipeline.PipelineSerializer").getConstructor().newInstance()
        private val endUserParameter = kotlinObject("co.datapipelines.pipeline.EndUserParameter")
        private val parameterSetJson = kotlinObject("co.datapipelines.parameters.ParameterSetJson")
        private val artifactJson = kotlinObject("co.datapipelines.visualization.ArtifactJson")
        private val sqlBindScanner = kotlinObject("co.datapipelines.templates.SqlBindScanner")

        fun pipeline(json: String): Any? = refusedAsNull { call(pipelineDeserializer, "readOrThrow", String::class.java, json) }

        fun writePipeline(pipeline: Any): String = call(pipelineSerializer, "write", pipelineClass, pipeline) as String

        fun parameters(pipeline: Any): Map<*, *> = pipelineClass.getMethod("getParameters").invoke(pipeline) as Map<*, *>

        fun shapeProblems(parameter: Any?): List<*> = call(endUserParameter, "shapeProblems", parameterClass, parameter) as List<*>

        fun parameterSet(json: String): String? =
            refusedAsNull {
                val body = requireNotNull(call(parameterSetJson, "readBody", String::class.java, json))
                call(parameterSetJson, "writeBody", body.javaClass, body)
            } as String?

        fun dashboard(json: String): String? =
            refusedAsNull {
                val body = call(artifactJson, "readDashboard", String::class.java, json)
                call(artifactJson, "writeBody", Any::class.java, body)
            } as String?

        fun bindNames(sql: String): List<*> = call(sqlBindScanner, "scan", String::class.java, sql) as List<*>

        private fun kotlinObject(name: String): Any = Class.forName(name).getField("INSTANCE").get(null)

        private fun call(
            target: Any,
            method: String,
            parameterType: Class<*>,
            argument: Any?,
        ): Any? =
            try {
                target.javaClass.getMethod(method, parameterType).invoke(target, argument)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }

        // Any refusal of a reader is the finding `unreadable`, never a skip: the exception is the finding, so it is not kept.
        @Suppress("TooGenericExceptionCaught", "SwallowedException")
        private fun refusedAsNull(read: () -> Any?): Any? =
            try {
                read()
            } catch (e: Exception) {
                null
            }
    }

    private data class Table(
        val name: String,
        val parent: String,
        val parentKey: String,
        val bodyColumn: String,
    )

    companion object {
        const val NAME = "end_user_id"
        const val UNREADABLE = "unreadable"
        private const val STATEMENT_TIMEOUT = "30s"
        private val MAPPER = ObjectMapper()
        private val PIPELINES = Table("pipeline_versions", "pipelines", "pipeline_id", "body_json")
        private val SETS = Table("parameter_set_versions", "parameter_sets", "parameter_set_id", "body_json")
        private val DASHBOARDS = Table("dashboard_versions", "dashboards", "dashboard_id", "body_json")
        private val TEMPLATES = Table("template_versions", "templates", "template_id", "body")
    }
}
