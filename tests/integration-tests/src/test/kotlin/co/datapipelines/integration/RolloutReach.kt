package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationApiClient.Companion.BASE
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

private val HOST_WORDS = listOf("preflight", "export", "reset", "rotate", "import", "install", "upgrade", "report")

/** Neither the live super admin nor any kind of key finds or reaches a host command or an internal step on this server. */
internal fun FleetServer.shouldReachNoHostCommand() {
    val api = ConfigurationApiClient(this)

    fun mint(
        kind: String,
        role: String?,
    ): String {
        val fields = listOfNotNull("name" to "rollout-$kind-${role ?: "key"}", "kind" to kind, role?.let { "role" to it })
        val body = fields.joinToString(",", "{", "}") { (name, value) -> "\"$name\":\"$value\"" }
        return post("/api/v1/auth/api-keys", body)["key"].textValue()
    }
    val agents = listOf("author", "promoter", "workspace_admin").associateWith { mint("mcp", it) }
    val others = listOf("endpoint", "server", "dashboard").associateWith { mint(it, null) }
    for (path in HOST_WORDS.flatMap { listOf("$BASE/$it", "$BASE/config-$it") }) {
        for (method in listOf("GET", "POST", "PUT")) {
            val call = ConfigurationCall(method, path, body = if (method == "GET") null else "{}".encodeToByteArray())
            withClue("$method $path as the super admin") { (api.send(call).statusCode() in listOf(404, 405)) shouldBe true }
        }
        // An MCP key is stopped before routing. For the others there is no route here at all.
        for ((name, key) in agents) api.refusesKey(path, name, key, 403 to "endpoint.key_kind_refused")
        for ((name, key) in others) api.refusesKey(path, name, key, 404 to "pipeline.execution.not_found")
    }
    for ((role, key) in agents) withClue("the MCP key of a $role") { ConfigurationHelpMcp(origin, key).shouldOfferNoHostCommand() }
    for ((kind, key) in others) {
        withClue("the $kind key at /mcp") {
            ConfigurationHelpMcp(origin, key).invoke("tools/list", emptyMap()).statusCode() shouldBe 403
        }
    }
}

private fun ConfigurationApiClient.refusesKey(
    path: String,
    name: String,
    key: String,
    refusal: Pair<Int, String>,
) {
    val call = ConfigurationCall("POST", path, "{}".encodeToByteArray(), cookie = null, headers = listOf("DP-API-Key" to key))
    val answer = send(call)
    withClue("POST $path with the $name key") { (answer.statusCode() to answer.answerCode) shouldBe refusal }
}

private fun ConfigurationHelpMcp.shouldOfferNoHostCommand() {
    val tools = mutableListOf<String>()
    var cursor: String? = null
    do {
        val page = invoke("tools/list", cursor?.let { mapOf("cursor" to it) }.orEmpty()).answerJson["result"]
        tools += page["tools"].map { it["name"].textValue() }
        cursor = page.path("nextCursor").takeIf(JsonNode::isTextual)?.textValue()
    } while (cursor != null)
    tools.isEmpty() shouldBe false
    tools.filter { "config" in it }.shouldBeEmpty()
    for (word in HOST_WORDS) {
        for (name in listOf("config_$word", "config-$word")) {
            val answer = invoke("tools/call", mapOf("name" to name, "arguments" to emptyMap<String, Any>())).answerJson
            withClue("$name: $answer") { (answer.has("error") || answer["result"]["isError"].booleanValue()) shouldBe true }
        }
    }
}
