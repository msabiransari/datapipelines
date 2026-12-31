package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** One served cache variant and the bytes it returns over the real listener. */
internal data class ConfigurationHelpRoute(
    val path: String,
    val accept: String? = null,
    val policy: String = "no-store",
    val status: Int = 200,
    val authenticated: Boolean = false,
) {
    fun read(origin: URI): HttpResponse<String> {
        val request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(120))
        accept?.let { request.header("Accept", it) }
        if (authenticated) request.header("Cookie", FleetServer.session)
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun verify(origin: URI): String {
        val response = read(origin)
        withClue("$path ($accept), signed in = $authenticated") {
            response.statusCode() shouldBe status
            response.headers().firstValue("Cache-Control").orElse("") shouldBe policy
        }
        return response.body()
    }

    companion object {
        private val CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        const val SHORT = "max-age=300, public"
        const val SKILL = "max-age=900, public"

        val installed =
            listOf(
                ConfigurationHelpRoute("/docs/configuration.md"),
                ConfigurationHelpRoute("/docs/configuration"),
                ConfigurationHelpRoute("/docs/configuration", "text/markdown"),
                ConfigurationHelpRoute("/docs/configuration", "text/html"),
                ConfigurationHelpRoute("/docs/Configuration.md"),
                ConfigurationHelpRoute("/docs/Configuration", "text/markdown"),
                ConfigurationHelpRoute("/docs/Configuration"),
                ConfigurationHelpRoute("/llms-full.txt"),
                ConfigurationHelpRoute("/skill/core-configuration.md"),
                ConfigurationHelpRoute("/skill/core-configuration.md.md"),
            )

        val indexes =
            listOf(
                ConfigurationHelpRoute("/docs", policy = SHORT),
                ConfigurationHelpRoute("/explore", policy = SHORT),
                ConfigurationHelpRoute("/llms.txt", policy = SHORT),
                ConfigurationHelpRoute("/sitemap.xml", policy = "max-age=86400, public"),
                ConfigurationHelpRoute("/skill.md", policy = SKILL),
            )

        val fixed =
            indexes +
                listOf(
                    ConfigurationHelpRoute("/docs/auth", policy = SHORT),
                    ConfigurationHelpRoute("/docs/auth", "text/markdown", SHORT),
                    ConfigurationHelpRoute("/docs/auth.md", policy = SHORT),
                    ConfigurationHelpRoute("/skill/connecting.md", policy = SKILL),
                )

        val rejects =
            listOf(
                ConfigurationHelpRoute("/docs/not-a-help-document", status = 404),
                ConfigurationHelpRoute("/docs/not-a-help-document", "text/markdown", status = 404),
                ConfigurationHelpRoute("/docs/not-a-help-document.md", status = 404),
                ConfigurationHelpRoute("/skill/not-a-help-document.md", status = 404),
                ConfigurationHelpRoute("/api/v1/executions", "application/json", "no-cache, no-store, max-age=0, must-revalidate", 401),
            )
    }
}

/** JSON-RPC over the booted stateless server and its actual API-key filter. */
internal class ConfigurationHelpMcp(
    private val origin: URI,
    private val key: String?,
) {
    fun invoke(
        method: String,
        params: Map<String, Any?>,
    ): HttpResponse<String> {
        val body = JSON.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params))
        val request =
            HttpRequest
                .newBuilder(origin.resolve("/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .timeout(Duration.ofSeconds(120))
        key?.let { request.header("DP-API-Key", it) }
        return CLIENT.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    fun tool(
        name: String,
        arguments: Map<String, Any?>,
    ): JsonNode {
        val result = result("tools/call", mapOf("name" to name, "arguments" to arguments))
        result.path("isError").asBoolean(false) shouldBe false
        return JSON.readTree(
            result
                .path("content")
                .path(0)
                .path("text")
                .asText(),
        )
    }

    fun discovery(): JsonNode =
        tool("docs_list", mapOf("area" to "core")).single { it.path("name").asText() == NAME }.also {
            it.path("area").asText() shouldBe "core"
            it.path("layer").asText() shouldBe "reference"
        }

    fun parts(): List<JsonNode> {
        val declared = discovery().path("sections").map { it.path("id").asText() }
        val visited = linkedSetOf<String>()
        val parts = mutableListOf<JsonNode>()
        var id: String? = declared.first()
        while (id != null) {
            check(visited.add(id)) { "The manual continued to $id twice." }
            val part = getPart(id)
            parts.add(part)
            id = part.path("next").takeIf(JsonNode::isTextual)?.asText()
        }
        check(visited.containsAll(declared)) { "The continuation chain did not reach $declared." }
        return parts
    }

    private fun getPart(id: String): JsonNode =
        tool("docs_get", mapOf("name" to NAME, "section" to id)).also { it.path("section").asText() shouldBe id }

    fun resource(): String {
        var cursor: String? = null
        do {
            val params = cursor?.let { mapOf("cursor" to it) }.orEmpty()
            val page = result("resources/list", params)
            if (page.path("resources").any { it.path("uri").asText() == RESOURCE }) {
                return result("resources/read", mapOf("uri" to RESOURCE))
                    .path("contents")
                    .single()
                    .path("text")
                    .asText()
            }
            cursor = page.path("nextCursor").takeIf(JsonNode::isTextual)?.asText()
        } while (cursor != null)
        error("$RESOURCE was not listed.")
    }

    fun shouldRefuseConfinedKey() {
        val request = mapOf("name" to "docs_get", "arguments" to mapOf("name" to NAME))
        val tools = invoke("tools/call", request)
        val resources = invoke("resources/read", mapOf("uri" to RESOURCE))
        for (response in listOf(tools, resources)) {
            response.statusCode() shouldBe 403
            val error = JSON.readTree(response.body()).path("error")
            error.path("code").asText() shouldBe "endpoint.key_kind_refused"
            error.path("details").path("reason").asText() shouldBe "endpoint_key_off_surface"
        }
    }

    private fun result(
        method: String,
        params: Map<String, Any?>,
    ): JsonNode {
        val response = invoke(method, params)
        response.statusCode() shouldBe 200
        val envelope = JSON.readTree(response.body())
        check(envelope.hasNonNull("result")) { "$method refused: ${envelope.path("error").path("code").asInt()}" }
        return envelope.path("result")
    }

    companion object {
        const val NAME = "core-configuration"
        const val RESOURCE = "datapipelines://docs/skill/core-configuration"
        private val JSON = ObjectMapper()
        private val CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

        fun mint(server: FleetServer): String =
            server.post("/api/v1/auth/api-keys", """{"name":"configuration-help","kind":"mcp","role":"author"}""")["key"].asText()

        fun confinedKey(server: FleetServer): ConfigurationHelpMcp {
            val key = server.post("/api/v1/auth/api-keys", """{"name":"confined-help-control","kind":"endpoint"}""")["key"].asText()
            return ConfigurationHelpMcp(server.origin, key)
        }
    }
}

/** Exercises the public variants, their fixed indexes and the actual tools and resources on one boot. */
internal class ConfigurationHelpReaders(
    val server: FleetServer,
    val key: String,
) : AutoCloseable {
    val mcp = ConfigurationHelpMcp(server.origin, key)
    val proxy = ConfigurationCachingProxy(server.origin)

    fun shouldShow(
        help: String,
        former: String? = null,
    ) {
        ConfigurationHelpRoute.installed.forEach { route ->
            val live = route.verify(server.origin)
            val proxied = route.verify(proxy.uri)
            (live == proxied) shouldBe true
            withClue("installed help at ${route.path}, accept=${route.accept}") { assertCurrent(proxied, help, former) }
        }
        val signedIn = ConfigurationHelpRoute("/docs/configuration", authenticated = true)
        assertCurrent(signedIn.verify(proxy.uri), help, former)
        mcp.discovery().toString() shouldNotContain help
        withClue("MCP docs_get help") {
            assertCurrent(mcp.parts().joinToString("\n") { it.path("markdown").asText() }, help, former)
        }
        withClue("MCP resource help") { assertCurrent(mcp.resource(), help, former) }
        ConfigurationHelpRoute.indexes.forEach { route -> route.verify(proxy.uri) shouldNotContain help }
    }

    override fun close() = proxy.close()

    private fun assertCurrent(
        body: String,
        current: String,
        former: String?,
    ) {
        body.contains(current) shouldBe true
        if (former != null) body.contains(former) shouldBe false
    }
}
