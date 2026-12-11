package co.datapipelines.integration

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe

/** Executable script fixtures for the pipeline and visualization readers. */
internal class DashboardScriptAuthoring(
    private val mcp: (String, Map<String, Any?>) -> JsonNode,
    private val root: String,
    private val source: String,
) {
    fun pipeline() {
        create("node_shape.jsonata")
        val body = """
            {"name":"$root/scripted","display_name":"Scripted progress",
             "parameters":{"end_user_id":{"type":"STRING","required":true},"child_id":{"type":"STRING","required":false}},
             "nodes":[{"id":"read","description":"Read progress","type":"DQL","source":"$source",
                       "template":{"id":"$root/progress.sql","version":1},"depends_on":[],
                       "output":{"target":"tempdb","table":"progress_input"}},
                      {"id":"reshape","description":"Shape progress","type":"SCRIPT",
                       "template":{"id":"$root/node_shape.jsonata","version":1},"depends_on":["read"],
                       "inputs":{"rows":"progress_input"},"output":{"target":"caller"}}]}
        """
        mcp("pipelines_create", ObjectMapper().readValue(body, object : TypeReference<Map<String, Any?>>() {}))
            .path("version")
            .asInt() shouldBe 1
    }

    fun create(name: String) {
        mcp("templates_create", definition(name, "rows")).path("version").asInt() shouldBe 1
    }

    fun edit(name: String) {
        val id = "$root/$name"
        val before = mcp("templates_get", mapOf("id" to id))
        val updated =
            mcp(
                "templates_update",
                definition(name, "rows[score > 80]") +
                    ("expected_hash" to before.path("body_hash").asText()),
            )
        updated.path("version").asInt() shouldBe 1
        (updated.path("body_hash").asText() != before.path("body_hash").asText()) shouldBe true
    }

    private fun definition(
        name: String,
        rows: String,
    ): Map<String, Any?> {
        val columns = listOf(mapOf("name" to "lesson", "type" to "STRING"), mapOf("name" to "score", "type" to "INTEGER"))
        val table = mapOf("kind" to "table", "columns" to columns)
        val empty = emptyList<Any>()
        return mapOf(
            "id" to "$root/$name",
            "type" to "jsonata",
            "display_name" to "Progress shape",
            "description" to "Shape authorized rows",
            "body" to "[$rows.{\"lesson\":lesson,\"score\":score}]",
            "contract" to mapOf("mode" to "row", "inputs" to mapOf("rows" to table), "output" to table),
            "invariants" to empty,
            "tests" to listOf(mapOf("name" to "empty", "input" to mapOf("rows" to empty), "expect" to mapOf("output" to empty))),
        )
    }
}
