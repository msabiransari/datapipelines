package co.datapipelines.integration

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The end-user guide's authoring procedure over the cold reader's parent and child schema. */
internal class DashboardAuthoringProcedure(
    private val mcp: (String, Map<String, Any?>) -> JsonNode,
) {
    private lateinit var progressId: String
    private val scripts = DashboardScriptAuthoring(mcp, ROOT, SOURCE)

    fun author(): String {
        mcp("datasources_list", emptyMap())
        listOf("parents", "children", "parent_children", "progress").forEach { table ->
            mcp("datasources_get_columns", mapOf("name" to SOURCE, "table" to table))
        }
        pipeline()
        picker()
        lookup()
        visualization()
        return dashboard()
    }

    private fun pipeline() {
        template("progress.sql", PROGRESS)
        val own = mapOf("end_user_id" to "p-alba", "child_id" to "c-ada")
        mcp("templates_render", mapOf("id" to "$ROOT/progress.sql", "version" to 1, "context" to own))
        progressId = mcp("pipelines_create", progressDefinition("progress.sql") + ("confirm_new_root" to true)).path("id").asText()
        val other = mapOf("end_user_id" to "p-basil", "child_id" to "c-ben")
        listOf(own to 2, other to 1, (other + ("child_id" to "c-ada")) to 0).forEach { (params, count) ->
            val reply = mcp("pipelines_execute", mapOf("id" to progressId, "version" to 1, "parameters" to params))
            reply.path("status").asText() shouldBe "SUCCESS"
            reply.path("row_count").asInt(-1) shouldBe count
        }
    }

    private fun progressDefinition(template: String): Map<String, Any?> =
        JSON.readValue(
            """
            {"name":"$ROOT/progress","display_name":"Progress",
             "parameters":{"end_user_id":{"type":"STRING","required":true},"child_id":{"type":"STRING","required":false}},
             "nodes":[{"id":"read","description":"Read authorized progress","type":"DQL","source":"$SOURCE",
                       "template":{"id":"$ROOT/$template","version":1},"depends_on":[],"output":{"target":"caller"}}]}
            """,
            ARGUMENTS,
        )

    fun nested(): String {
        val narrowed = PROGRESS.replace(" ORDER BY", " AND p.score < 85 ORDER BY")
        template("progress_library.sql", "<#macro select>$narrowed</#macro>", mapOf("is_library" to true))
        template(
            "nested_progress.sql",
            "<@library.select/>",
            mapOf("imports" to listOf(mapOf("id" to "$ROOT/progress_library.sql", "version" to 1, "alias" to "library"))),
        )
        call(
            "pipelines_create",
            """
            {"name":"$ROOT/nested","display_name":"Nested progress",
             "parameters":{"end_user_id":{"type":"STRING","required":true},"child_id":{"type":"STRING","required":false}},
             "nodes":[{"id":"nested","description":"Run the pinned child","type":"PIPELINE","depends_on":[],
                       "pipeline":{"name":"$ROOT/progress","version":1},"output":{"target":"caller"},
                       "parameters":{"end_user_id":"${'$'}{end_user_id}","child_id":"${'$'}{child_id}"}}]}
            """,
        ).path("version").asInt() shouldBe 1
        return dashboard("nested")
    }

    fun editChild() {
        val before = mcp("pipelines_get", mapOf("id" to progressId))
        val metadata = mapOf("id" to progressId, "expected_hash" to before.path("body_hash").asText())
        val args = progressDefinition("nested_progress.sql") + metadata
        val updated = mcp("pipelines_update", args)
        updated.path("version").asInt() shouldBe 1
        (updated.path("body_hash").asText() != before.path("body_hash").asText()) shouldBe true
    }

    fun editChildImport() {
        val narrowed = PROGRESS.replace(" ORDER BY", " AND p.score > 80 ORDER BY")
        editTemplate("progress_library.sql", "<#macro select>$narrowed</#macro>", mapOf("is_library" to true))
    }

    fun editChildSql() {
        editTemplate("nested_progress.sql", PROGRESS)
    }

    fun scriptPipeline(): String {
        scripts.pipeline()
        return dashboard("scripted")
    }

    fun scriptedVisualization(): String {
        scripts.create("visualization_shape.jsonata")
        visualization("shaped_scores", "$ROOT/visualization_shape.jsonata")
        return dashboard(visualization = "shaped_scores")
    }

    fun editScript(name: String) = scripts.edit(name)

    private fun picker() {
        template("children.sql", CHILDREN)
        call(
            "parameter_sets_create",
            """
            {"name":"$ROOT/children","display_name":"Children","confirm_new_root":true,
             "parameters":[{"name":"child_id","label":"Child","type":"STRING","kind":"SELECT","cardinality":"SINGLE",
                            "required":false,"source":{"template":{"id":"$ROOT/children.sql","version":1},"datasource":"$SOURCE"}}]}
            """,
        ).path("version").asInt() shouldBe 1
    }

    private fun lookup() {
        val result =
            mcp(
                "sql_probe",
                mapOf(
                    "name" to SOURCE,
                    "sql" to LOOKUP,
                    "parameters" to mapOf("search" to mapOf("type" to "STRING", "value" to "Al")),
                    "limit" to 21,
                ),
            )
        result.path("rows").size() shouldBe 1
        template("parent_library.sql", lookupMacro(LOOKUP), mapOf("is_library" to true))
        template(
            "parents.sql",
            "<@people.search/>",
            mapOf("imports" to listOf(mapOf("id" to "$ROOT/parent_library.sql", "version" to 1, "alias" to "people"))),
        )
    }

    private fun visualization(
        name: String = "scores",
        template: String? = null,
    ) {
        val scriptBlock =
            template
                ?.let {
                    """"transform":{"template":{"name":"$it","version":1},"inputs":{"rows":"main"}},""" // The `transform.template` pin.
                }.orEmpty()
        call(
            "visualizations_create",
            """
            {"name":"$ROOT/$name","display_name":"Scores","confirm_new_root":true,"renderer":{"kind":"table","version":"1"},
             $scriptBlock
             "inputs":{"main":{"columns":[{"name":"lesson","type":"STRING","nullable":false},
                                              {"name":"score","type":"INTEGER","nullable":false}]}},
             "config":{"columns":[{"label":"Lesson","values":[]},{"label":"Score","values":[]}]},
             "bindings":{"columns[0].values":"lesson","columns[1].values":"score"},
             "tests":{"cases":[{"name":"sample","fixtures":{"main":[{"lesson":"addition","score":80}]},
                                 "assertions":[{"kind":"rendered"}]}]}}
            """,
        ).path("status").asText() shouldBe "DRAFT"
    }

    private fun dashboard(
        source: String = "progress",
        visualization: String = "scores",
    ): String {
        val created =
            call(
                "dashboards_create",
                """
            {"name":"$ROOT/${source}_${visualization}_dashboard","display_name":"My children's progress",
             "confirm_new_root":true,"parameter_set":{"name":"$ROOT/children","version":1},
             "end_user_lookup":{"template":{"id":"$ROOT/parents.sql","version":1},"datasource":"$SOURCE"},
             "sources":[{"name":"progress","pipeline":{"name":"$ROOT/$source","version":1},
                         "parameters":{"child_id":{"parameter":"child_id"}}}],
             "visualizations":[{"name":"scores","type":"visualization","visualization":{"name":"$ROOT/$visualization","version":1},
                                 "inputs":{"main":{"source":"progress"}}}],
             "layout":{"parameter_set":{"position":"top"},"grid":[{"name":"scores","x":0,"y":0,"w":6,"h":4}]}}
            """,
            )
        created.path("status").asText() shouldBe "DRAFT"
        val id = created.path("id").asText()
        val valid = mcp("dashboards_validate", mapOf("id" to id))
        valid.path("valid").asBoolean() shouldBe true
        valid.path("reads_end_user").asBoolean() shouldBe true
        return id
    }

    fun testAsParents(dashboard: String) {
        val first = find(dashboard, "Alba")
        val second = find(dashboard, "Basil")
        first shouldBe "p-alba"
        second shouldBe "p-basil"
        val pool = Executors.newFixedThreadPool(2)
        try {
            val alba = pool.submit<JsonNode> { test(dashboard, first) }
            val basil = pool.submit<JsonNode> { test(dashboard, second, mapOf("child_id" to "c-ada")) }
            assertRun(alba.get(20, TimeUnit.SECONDS), "ok", 2, 2)
            assertRun(basil.get(20, TimeUnit.SECONDS), "ok", 1, 1)
        } finally {
            pool.shutdownNow()
        }
        assertRun(test(dashboard, "p-unassigned-example"), "empty", 0, 0)
    }

    fun editPicker() {
        editTemplate("children.sql", "$CHILDREN LIMIT 1")
    }

    fun editLookupImport() {
        val narrowed = LOOKUP.replace(" > 0 ORDER BY", " > 0 AND id = 'p-basil' ORDER BY")
        editTemplate("parent_library.sql", lookupMacro(narrowed), mapOf("is_library" to true))
    }

    private fun lookupMacro(sql: String): String = "<#macro search>$sql</#macro>"

    private fun editTemplate(
        name: String,
        body: String,
        extras: Map<String, Any?> = emptyMap(),
    ) {
        val id = "$ROOT/$name"
        val before = mcp("templates_get", mapOf("id" to id))
        val updated =
            mcp(
                "templates_update",
                mapOf(
                    "id" to id,
                    "expected_hash" to before.path("body_hash").asText(),
                    "display_name" to name,
                    "description" to "Edited authoring fixture",
                    "body" to body,
                ) + extras,
            )
        updated.path("version").asInt() shouldBe 1
        (updated.path("body_hash").asText() != before.path("body_hash").asText()) shouldBe true
    }

    fun testAlba(dashboard: String): JsonNode = test(dashboard, "p-alba")

    private fun assertRun(
        result: JsonNode,
        card: String,
        options: Int,
        rows: Int,
    ) {
        result.path("valid").asBoolean() shouldBe true
        result.path("state").asText() shouldBe "completed"
        val picker = result.path("parameters").single()
        val resultCard = result.path("cards").single()
        picker.path("option_count").asInt(-1) shouldBe options
        resultCard.path("state").asText() shouldBe card
        resultCard.path("row_count").asInt(-1) shouldBe rows
        listOf("p-alba", "p-basil", "c-ada", "c-ben", "fractions", "geometry").forEach { result.toString() shouldNotContain it }
    }

    private fun test(
        dashboard: String,
        who: String,
        selections: Map<String, String> = emptyMap(),
    ): JsonNode = mcp("dashboards_test_run", mapOf("id" to dashboard, "end_user_id" to who, "selections" to selections))

    private fun find(
        dashboard: String,
        term: String,
    ): String {
        val reply = mcp("dashboards_end_users_search", mapOf("id" to dashboard, "search" to term))
        val match = reply.path("end_users").single()
        return match.path("value").asText()
    }

    private fun template(
        name: String,
        body: String,
        extras: Map<String, Any?> = emptyMap(),
    ) {
        mcp(
            "templates_create",
            mapOf(
                "id" to "$ROOT/$name",
                "dialect" to "POSTGRES",
                "display_name" to name,
                "description" to "Parent fixture",
                "confirm_new_root" to true,
                "body" to body,
            ) +
                extras,
        ).path("version").asInt() shouldBe 1
    }

    private fun call(
        tool: String,
        args: String,
    ): JsonNode = mcp(tool, JSON.readValue(args, ARGUMENTS))

    private companion object {
        const val ROOT = "dpend/authoring"
        const val SOURCE = "dpend-src"
        const val PROGRESS =
            "SELECT p.lesson, p.score FROM progress p WHERE p.child_id = :child_id AND EXISTS " +
                "(SELECT 1 FROM parent_children pc WHERE pc.parent_id = :end_user_id AND pc.child_id = p.child_id) ORDER BY p.lesson"
        const val CHILDREN =
            "SELECT c.id AS value, c.display_name AS display_value, FALSE AS is_default FROM children c " +
                "JOIN parent_children pc ON pc.child_id = c.id WHERE pc.parent_id = :end_user_id ORDER BY c.display_name, c.id"
        const val LOOKUP =
            "SELECT id AS value, display_name AS display_value FROM parents " +
                "WHERE strpos(lower(display_name), lower(:search)) > 0 ORDER BY display_name, id"
        val JSON = ObjectMapper()
        val ARGUMENTS = object : TypeReference<Map<String, Any?>>() {}
    }
}
