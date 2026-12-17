package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.integration.PromotionChainFixtures.Companion.ADMIN_USER_ID
import co.datapipelines.integration.PromotionChainFixtures.Companion.WORKSPACE
import co.datapipelines.integration.PromotionChainFixtures.Jdbc
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID

/**
 * The boots, the content and the reads of [PromotionTreeWalkE2eTest] (#523 stage E). The boot is COPIED from
 * [PromotionChainFixtures.boot] (itself the two-server class's `boot`): command-line arguments, which win over
 * application.yml's placeholders where builder properties would not; the difference is that a deployment here runs
 * over a scratch database of the module's shared Postgres and may carry an initializer (a bean replaced, test code
 * only). Content is made through the source's REAL routes as the chain's admin ([PromotionChainFixtures.session]);
 * a visualization's release is stamped by SQL, the evidence gate's precedent the chain fixtures follow. A state no
 * route makes is seeded by the test class itself, said beside the seed.
 *
 * One top-level type on purpose: the pre-gate's inventory schedules a helper file's consumers by the type it declares.
 */
internal class PromotionTreeWalkFixtures(
    private val secret: String,
) {
    val chain = PromotionChainFixtures(secret)
    private val mapper = ObjectMapper()
    private val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    fun session(): String = chain.session()

    // ------------------------------------------------------------------ boot

    /** One deployment over [database] and its own Redis at [redisPort], with [extra] arguments and [initializers]. */
    fun boot(
        database: SharedE2e.SharedPostgresRef,
        redisHost: String,
        redisPort: Int,
        name: String,
        authoring: Boolean,
        extra: List<String>,
        vararg initializers: ApplicationContextInitializer<ConfigurableApplicationContext>,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .initializers(*initializers)
            .run(
                *(
                    listOf(
                        "--server.port=0",
                        "--management.server.port=0",
                        "--spring.datasource.url=${database.jdbcUrl}",
                        "--spring.datasource.username=${database.username}",
                        "--spring.datasource.password=${database.password}",
                        "--datapipelines.redis.password=",
                        "--datapipelines.redis.host=$redisHost",
                        "--datapipelines.redis.port=$redisPort",
                        "--datapipelines.jwt.secret=$secret",
                        "--datapipelines.db.encryption-key=$secret",
                        "--datapipelines.auth.local.enabled=true",
                        "--datapipelines.auth.base-url=http://localhost:8080",
                        "--datapipelines.env=$name",
                        "--datapipelines.posture=development",
                        "--datapipelines.deployment.authoring-enabled=$authoring",
                    ) + extra
                ).toTypedArray(),
            )

    // ------------------------------------------------------------------ REST verbs, as the admin

    fun get(
        port: Int,
        path: String,
    ): Response = given().port(port).asSession(session()).get(path)

    fun post(
        port: Int,
        path: String,
        body: String = "",
        ifMatch: String? = null,
    ): Response =
        given()
            .port(port)
            .asSession(session())
            .contentType(ContentType.JSON)
            .apply { ifMatch?.let { header("If-Match", it) } }
            .body(body)
            .post(path)

    fun put(
        port: Int,
        path: String,
        body: String,
        ifMatch: String,
    ): Response =
        given()
            .port(port)
            .asSession(session())
            .contentType(ContentType.JSON)
            .header("If-Match", ifMatch)
            .body(body)
            .put(path)

    private fun Response.ok(
        what: String,
        status: Int = HTTP_OK,
    ): Response = also { require(it.statusCode == status) { "$what: ${it.statusCode} ${it.asString().take(EXCERPT)}" } }

    // ------------------------------------------------------------------ content: the five families

    /** A template [name] released at 1 with [body] (H2), importing [imports] at 1 each. */
    fun template(
        port: Int,
        name: String,
        body: String = "SELECT 1 AS n",
        isLibrary: Boolean = false,
        imports: List<String> = emptyList(),
    ) = chain.createReleasedTemplateOn(port, name, body, isLibrary, imports)

    /** The next release of the template [name]: a draft of [body] (the version's content) through the route, released. */
    fun templateNext(
        port: Int,
        name: String,
        body: String,
        imports: List<Pair<String, Int>> = emptyList(),
        isLibrary: Boolean = false,
    ) {
        val hash = get(port, "/api/v1/templates?name=$name").ok("read $name").jsonPath().getString("data.body_hash")
        val document =
            mapOf(
                "id" to name,
                "dialect" to "H2",
                "display_name" to "Promotion chain $name",
                "description" to "Promotion chain E2E template",
                "is_library" to isLibrary,
                "imports" to imports.map { (id, version) -> mapOf("id" to id, "version" to version, "alias" to "lib") },
                "body" to body,
            )
        val draft = put(port, "/api/v1/templates", mapper.writeValueAsString(document), hash).ok("draft of $name")
        post(port, "/api/v1/templates/release", """{"name": "$name"}""", draft.jsonPath().getString("data.body_hash")).ok("release $name")
    }

    /** A pipeline [name] with [nodes], released at 1; its id. */
    fun pipeline(
        port: Int,
        jdbc: Jdbc,
        name: String,
        nodes: List<Map<String, Any?>> = calculator(),
    ): String {
        chain.createReleasedPipelineOn(port, name, nodes)
        return jdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")
    }

    /** The next release of the pipeline [name], written with [nodes] (a revised description: content). */
    fun pipelineNext(
        port: Int,
        jdbc: Jdbc,
        name: String,
        nodes: List<Map<String, Any?>> = calculator(),
    ) = chain.bumpAndReleaseOn(port, jdbc, name, nodes)

    /**
     * The next release of the pipeline [id] on the deployment [context] (serving [port]) written under the name [asName]
     * with [nodes]: the draft's content through the route under the pipeline's stored name, then — when [asName] is
     * another name — the rename at release a history made before #1158, as a REPOSITORY FIXTURE
     * ([PipelineRenameSeed]: the draft's name rewritten, then released, through that deployment's own repository), since
     * no route renames a pipeline any more. Under the stored name it is released through the route.
     */
    fun pipelineNextAs(
        context: ApplicationContext,
        port: Int,
        id: String,
        asName: String,
        nodes: List<Map<String, Any?>>,
    ) {
        val pipelineId = UUID.fromString(id)
        val stored = PipelineRenameSeed.registryName(context, PromotionChainFixtures.WORKSPACE_ID, pipelineId)
        val hash = get(port, "/api/v1/pipelines/$id").ok("read $id").jsonPath().getString("data.body_hash")
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to stored,
                    "display_name" to asName,
                    "description" to "Promotion tree E2E, ${UUID.randomUUID()}",
                    "nodes" to nodes,
                ),
            )
        put(port, "/api/v1/pipelines/$id", body, hash).ok("draft of $id")
        if (asName != stored) {
            PipelineRenameSeed.renameAndRelease(
                context,
                PromotionChainFixtures.WORKSPACE_ID,
                pipelineId,
                asName,
                UUID.fromString(ADMIN_USER_ID),
            )
            return
        }
        val draftHash = get(port, "/api/v1/pipelines/$id").ok("read draft $id").jsonPath().getString("data.body_hash")
        post(port, "/api/v1/pipelines/$id/release", "", draftHash).ok("release $id as $asName")
    }

    /** A constants-only parameter set [name] released at 1 (its constant `EMEA`); its id. */
    fun set(
        port: Int,
        jdbc: Jdbc,
        name: String,
    ): String {
        chain.createReleasedSetOn(port, name)
        return jdbc.scalar("SELECT id::text FROM parameter_sets WHERE name = '$name'")
    }

    /** The next release of the set [name]: its one constant changed to [value] (content), released through the route. */
    fun setNext(
        port: Int,
        jdbc: Jdbc,
        name: String,
        value: String,
    ) {
        val id = jdbc.scalar("SELECT id::text FROM parameter_sets WHERE name = '$name'")
        val hash = get(port, "/api/v1/parameter-sets/$id").ok("read $name").jsonPath().getString("data.body_hash")
        val document =
            """
            {"name": "$name", "display_name": "Promotion chain filters", "description": "the chain's set",
             "parameters": [
               {"name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                "cardinality": "SINGLE", "required": true,
                "source": {"constants": [{"value": "$value", "display_value": "$value", "is_default": true}]}}
             ]}
            """.trimIndent()
        val draft = put(port, "/api/v1/parameter-sets/$id", document, hash).ok("draft of $name")
        post(port, "/api/v1/parameter-sets/$id/release", "", draft.jsonPath().getString("data.body_hash")).ok("release $name")
    }

    /** A visualization [name] created through the route and stamped RELEASED at 1 (the chain fixtures' way); its id. */
    fun visualization(
        port: Int,
        jdbc: Jdbc,
        name: String,
    ): String {
        chain.createReleasedVisualizationOn(port, jdbc, name)
        return jdbc.scalar("SELECT id::text FROM visualizations WHERE name = '$name'")
    }

    /**
     * The next release of the visualization [name]: a draft through the route with the title [title] (content), then
     * stamped RELEASED by SQL with the pointer moved to it, as a release moves it (the evidence gate refuses a REST
     * release: the chain fixtures' precedent). [description] is the document's own description (at most 2 000 chars).
     */
    fun visualizationNext(
        port: Int,
        jdbc: Jdbc,
        name: String,
        title: String,
        description: String = CHAIN_DESCRIPTION,
    ) {
        val id = jdbc.scalar("SELECT id::text FROM visualizations WHERE name = '$name'")
        val read = get(port, "/api/v1/visualizations/$id").ok("read $name").jsonPath()
        val document = visualizationDocument(name, title, description)
        val draft = put(port, "/api/v1/visualizations/$id", document, read.getString("data.body_hash")).ok("draft of $name")
        val version = draft.jsonPath().getInt("data.version")
        stamp(jdbc, "visualizations", "visualization_versions", "visualization_id", id, version)
    }

    /** The chain fixtures' visualization document with its title [title] and its description [description]. */
    fun visualizationDocument(
        name: String,
        title: String,
        description: String = CHAIN_DESCRIPTION,
    ): String =
        """
        {"name": "$name", "display_name": "Promotion chain viz", "description": "$description",
         "renderer": {"kind": "chart", "version": "1"},
         "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                            {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
         "config": {"title": {"text": "$title"}, "mark": {"type": "bar"},
                    "encoding": {"x": {"field": "month", "type": "temporal", "sort": "ascending"},
                                 "y": {"field": "amount", "type": "quantitative", "aggregate": "sum"}}},
         "bindings": {"amount": "amount", "month": "month"},
         "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                              "assertions": [{"kind": "rendered"}]}]}}
        """.trimIndent()

    /** The rows a real release writes for [version], stamped by SQL, and the pointer moved to it. */
    fun stamp(
        jdbc: Jdbc,
        table: String,
        versions: String,
        fk: String,
        id: String,
        version: Int,
    ) {
        jdbc.execute(
            "UPDATE $versions SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_USER_ID'" +
                " WHERE $fk = '$id' AND version = $version",
        )
        jdbc.execute("UPDATE $table SET current_version = $version WHERE id = '$id'")
    }

    /**
     * A dashboard [name] over the source pipeline [source] at [sourceVersion] and one occurrence of each chart of
     * [charts] (each at [chartVersion]), pinning [set] at 1 when given; released through the route. Its id.
     */
    @Suppress("LongParameterList")
    fun dashboard(
        port: Int,
        name: String,
        source: String,
        sourceVersion: Int,
        charts: List<String>,
        set: String? = null,
        chartVersion: Int = 1,
    ): String {
        val created =
            post(
                port,
                "/api/v1/dashboards",
                dashboardDocument(name, source, sourceVersion, charts, set, 300, chartVersion),
            ).ok("dashboard $name", 201)
        val id = created.jsonPath().getString("data.id")
        post(port, "/api/v1/dashboards/$id/release", "", created.jsonPath().getString("data.body_hash")).ok("release $name")
        return id
    }

    /** The next release of the dashboard [name]: the same occurrences refreshed every [refreshSeconds] (content). */
    @Suppress("LongParameterList")
    fun dashboardNext(
        port: Int,
        jdbc: Jdbc,
        name: String,
        source: String,
        sourceVersion: Int,
        charts: List<String>,
        refreshSeconds: Int,
    ) {
        val id = jdbc.scalar("SELECT id::text FROM dashboards WHERE name = '$name'")
        val hash = get(port, "/api/v1/dashboards/$id").ok("read $name").jsonPath().getString("data.body_hash")
        val document = dashboardDocument(name, source, sourceVersion, charts, null, refreshSeconds)
        val draft = put(port, "/api/v1/dashboards/$id", document, hash).ok("draft of $name")
        post(port, "/api/v1/dashboards/$id/release", "", draft.jsonPath().getString("data.body_hash")).ok("release $name")
    }

    @Suppress("LongParameterList")
    private fun dashboardDocument(
        name: String,
        source: String,
        sourceVersion: Int,
        charts: List<String>,
        set: String?,
        refreshSeconds: Int,
        chartVersion: Int = 1,
    ): String {
        val occurrences =
            charts.mapIndexed { i, chart ->
                """{"name": "chart_$i", "type": "visualization", "visualization": {"name": "$chart", "version": $chartVersion},
                   "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}"""
            }
        val grid =
            (charts.indices.map { "chart_$it" } + "refresh_button")
                .mapIndexed { row, item -> """{"name": "$item", "x": 0, "y": $row, "w": 6, "h": 4}""" }
                .joinToString(",")
        val pinnedSet = set?.let { """"parameter_set": {"name": "$it", "version": 1},""" }.orEmpty()
        return """
            {"name": "$name", "display_name": "Promotion tree dash", "description": "promotion tree walk", $pinnedSet
             "sources": [{"name": "src0", "pipeline": {"name": "$source", "version": $sourceVersion}, "parameters": {}}],
             "visualizations": [${occurrences.joinToString(",")}],
             "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets", "targets": ["chart_0"], "initial": true}],
             "action_controls": [{"name": "refresh_button", "type": "action_control", "action": "refresh_overview", "label": "Apply"}],
             "layout": {"grid": [$grid], "columns": 12},
             "timeouts": {"refresh_seconds": $refreshSeconds}}
            """.trimIndent()
    }

    /**
     * A JSONata shape template [name] (the template a chart's body pins) released at 1 whose rows map `amount` through [amounts], or —
     * when it exists — its next release written so (content), through the routes.
     */
    fun shapeTemplate(
        port: Int,
        name: String,
        amounts: String,
    ) {
        val existing = get(port, "/api/v1/templates?name=$name")
        val document =
            """
            {"id": "$name", "type": "jsonata", "display_name": "Shape", "description": "promotion tree walk",
             "body": ${mapper.writeValueAsString("[ rows.{\"month_labels\": month, \"amounts\": $amounts} ]")},
             "contract": {"mode": "row", "inputs": {"rows": {"kind": "table", "columns": [
                            {"name": "month", "type": "DATE"}, {"name": "amount", "type": "DECIMAL", "precision": 12, "scale": 2}]}},
                          "output": {"kind": "table", "columns": [{"name": "month_labels", "type": "STRING"},
                            {"name": "amounts", "type": "DECIMAL", "precision": 12, "scale": 2}]}},
             "invariants": [], "tests": [{"name": "empty input", "input": {"rows": [], "inputs": {}}, "expect": {"output": []}}]}
            """.trimIndent()
        val draft =
            if (existing.statusCode == HTTP_OK) {
                put(port, "/api/v1/templates", document, existing.jsonPath().getString("data.body_hash")).ok("draft of $name")
            } else {
                post(port, "/api/v1/templates", document).ok("shape $name", HTTP_CREATED)
            }
        post(port, "/api/v1/templates/release", """{"name": "$name"}""", draft.jsonPath().getString("data.body_hash")).ok("release $name")
    }

    /** A chart [name] whose body pins the shape template [shape] at [shapeVersion], stamped RELEASED at 1; its id. */
    fun chartOverShape(
        port: Int,
        jdbc: Jdbc,
        name: String,
        shape: String,
        shapeVersion: Int,
    ): String {
        val document =
            """
            {"name": "$name", "display_name": "Promotion tree shaped chart", "description": "promotion tree walk",
             "renderer": {"kind": "chart", "version": "1"},
             "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
             "transform": {"template": {"name": "$shape", "version": $shapeVersion}, "inputs": {"rows": "revenue"}},
             "config": {"mark": {"type": "bar"},
                        "encoding": {"x": {"field": "month_labels", "type": "nominal", "sort": "ascending"},
                                     "y": {"field": "amounts", "type": "quantitative", "aggregate": "sum"}}},
             "bindings": {"amounts": "amounts", "month_labels": "month_labels"},
             "tests": {"cases": [{"name": "one month", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                  "assertions": [{"kind": "rendered"}]}]}}
            """.trimIndent()
        val id = post(port, "/api/v1/visualizations", document).ok("chart $name", HTTP_CREATED).jsonPath().getString("data.id")
        stamp(jdbc, "visualizations", "visualization_versions", "visualization_id", id, 1)
        return id
    }

    // ------------------------------------------------------------------ nodes

    /** A node that reads nothing: a pipeline with no datasource and no template ([seed] makes the content its own). */
    fun calculator(seed: String = "2026-08-14"): List<Map<String, Any?>> =
        listOf(
            mapOf(
                "id" to "fq",
                "description" to "Fiscal quarter of a fixed date",
                "type" to "CALCULATOR",
                "kind" to "fiscal_quarter",
                "inputs" to mapOf("date" to seed, "fiscal_start" to "09-15"),
                "context_key" to "run_fiscal_quarter",
                "depends_on" to emptyList<String>(),
            ),
        )

    /** A DQL node reading [datasource] through [template] at [version], answering the caller. */
    fun reader(
        datasource: String,
        template: String,
        version: Int,
    ): Map<String, Any?> =
        mapOf(
            "id" to "read",
            "description" to "promotion tree read",
            "type" to "DQL",
            "source" to datasource,
            "template" to mapOf("id" to template, "version" to version),
            "output" to mapOf("target" to "caller"),
            "depends_on" to emptyList<String>(),
        )

    /** A node that runs the pipeline [child] at [version]; the node id is its own so two can sit in one body. */
    fun runs(
        child: String,
        version: Int,
        id: String = "run_child",
    ): Map<String, Any?> =
        mapOf(
            "id" to id,
            "description" to "promotion tree child run",
            "type" to "PIPELINE",
            "pipeline" to mapOf("name" to child, "version" to version),
            "depends_on" to emptyList<String>(),
        )

    // ------------------------------------------------------------------ reads of a receiver

    /** The receiver's inventory `data`, read with its own server key. */
    fun inventory(
        port: Int,
        key: String,
    ): JsonNode {
        val response =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/inventory?workspace=$WORKSPACE"))
                    .header(PROMOTION_HEADER, key)
                    .timeout(Duration.ofSeconds(HTTP_WAIT_SECONDS))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        require(response.statusCode() == HTTP_OK) { "inventory: ${response.statusCode()} ${response.body().take(EXCERPT)}" }
        return mapper.readTree(response.body()).path("data")
    }

    /** The envelope v1 `families.<family>.stored_releases` row of [arm] named [name], or null. */
    fun storedRow(
        inventory: JsonNode,
        arm: String,
        name: String,
    ): JsonNode? {
        val family =
            when (arm) {
                "templates" -> "template"
                "parameter_sets" -> "parameter_set"
                "pipelines" -> "pipeline"
                "visualizations" -> "visualization"
                "dashboards" -> "dashboard"
                "endpoints" -> "api_endpoint"
                else -> arm
            }
        return inventory
            .path("families")
            .path(family)
            .path("stored_releases")
            .filter { it.path("name").asText() == name }
            .maxByOrNull { it.path("version").asInt() }
    }

    /**
     * The real execute route on [port] for the pipeline [id] (its served release); the execution's status on the
     * deployment's own table. The stream is read whole: the POST answers when the run ended.
     */
    fun execute(
        port: Int,
        jdbc: Jdbc,
        id: String,
    ): String {
        val response =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port/api/v1/pipelines/$id/execute"))
                    .header("Cookie", E2eSession.cookieHeader(session()))
                    .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .timeout(Duration.ofSeconds(HTTP_WAIT_SECONDS))
                    .POST(HttpRequest.BodyPublishers.ofString("""{"parameters":{}}"""))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        require(response.statusCode() == HTTP_OK) { "execute $id: ${response.statusCode()} ${response.body().take(EXCERPT)}" }
        return jdbc.scalar(
            "SELECT coalesce(string_agg(status, ',' ORDER BY started_at), '') FROM pipeline_executions WHERE pipeline_id = '$id'",
        )
    }

    /** A GET of [path] on [port] in the admin's session plus the servlet [cookies]; the page's HTML (200 required). */
    fun page(
        port: Int,
        path: String,
        cookies: List<String>,
    ): String {
        val response =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port").resolve(path))
                    .header("Cookie", (listOf(E2eSession.cookieHeader(session())) + cookies).joinToString("; "))
                    .timeout(Duration.ofSeconds(HTTP_WAIT_SECONDS))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        require(response.statusCode() == HTTP_OK) { "GET $path: ${response.statusCode()}" }
        return response.body()
    }

    /** A form POST of [form] to [path] on [port] in the admin's session, with the CSRF double-submit; never followed. */
    fun postForm(
        port: Int,
        path: String,
        form: List<Pair<String, String>>,
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .header("Cookie", E2eSession.cookieHeader(session()))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(HTTP_WAIT_SECONDS))
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        form.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, StandardCharsets.UTF_8) },
                    ),
                ).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    /** The TEST's own step: [body] POSTed to the push route at [baseUrl] with the server [key]; the status and the envelope. */
    fun pushThrough(
        baseUrl: String,
        key: String,
        body: String,
    ): Pair<Int, JsonNode> {
        val response =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("$baseUrl/api/v1/promotion/push"))
                    .header(PROMOTION_HEADER, key)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(HTTP_WAIT_SECONDS))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        return response.statusCode() to mapper.readTree(response.body())
    }

    /** A fresh id of a run the test makes itself (a hand-made step's `run_id`). */
    fun newRunId(): String = UUID.randomUUID().toString()

    companion object {
        const val PROMOTION_HEADER = "DP-Promotion-Key"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val EXCERPT = 600
        const val HTTP_WAIT_SECONDS = 60L

        /** The chain fixtures' description of a visualization document. */
        const val CHAIN_DESCRIPTION = "promotion chain"
    }
}
