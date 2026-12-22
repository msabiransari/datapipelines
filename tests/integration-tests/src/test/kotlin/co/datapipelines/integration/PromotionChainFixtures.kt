package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.DriverManager
import java.util.UUID

/**
 * The boot, content and promotion helpers of [PromotionChainE2eTest] (#1152), COPIED from
 * `PromotionTwoDeploymentE2eTest` rather than extracted from it: #523 and #879 rewrite that
 * class, and an extraction now would collide with both. Each helper names the exemplar function
 * it copies; the differences are that every helper takes the deployment (port, database) it acts
 * on instead of reading the exemplar's two fixed fields, and that the promotion driver reads ALL
 * the counts of `PromotionWire.Applied` (the exemplar's `promote` returns three).
 *
 * One top-level type on purpose: the pre-gate's inventory schedules a helper file's consumers by
 * the type it declares.
 */
internal class PromotionChainFixtures(
    /** The JWT secret every deployment of the chain shares, so one admin session signs for all. */
    private val secret: String,
) {
    private val mapper = ObjectMapper()

    /** The admin's session on any deployment of the chain (the exemplar's `adminSession`). */
    fun session(): String = E2eSession.jwt(secret, ADMIN_USER_ID, ADMIN_EMAIL, WORKSPACE)

    // ------------------------------------------------------------------ database reads

    /** A tiny JDBC reader (the exemplar's `Jdbc`), plus the admin seed every deployment needs. */
    class Jdbc(
        private val url: String,
        private val user: String,
        private val password: String,
    ) {
        constructor(postgres: PostgreSQLContainer<*>) : this(postgres.jdbcUrl, postgres.username, postgres.password)

        fun scalar(sql: String): String = row(sql).values.first()

        fun row(sql: String): Map<String, String> =
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        check(rs.next()) { "no row for: $sql" }
                        (1..rs.metaData.columnCount).associate { i ->
                            rs.metaData.getColumnLabel(i) to (rs.getString(i) ?: "")
                        }
                    }
                }
            }

        fun execute(sql: String) {
            DriverManager.getConnection(url, user, password).use { connection ->
                connection.createStatement().use { it.execute(sql) }
            }
        }

        /** The deployment's admin — a super admin, signed in as a session for every REST step. */
        fun seedAdmin() {
            execute(
                SharedE2e.withHumanDirectory(
                    """
                    INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                    VALUES ('$ADMIN_USER_ID', '$ADMIN_EMAIL', 'E2E Promotion Chain', 'test', 'e2e-promo-chain-sub', TRUE, TRUE)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent(),
                ),
            )
        }
    }

    /**
     * One versioned family's tables: the object row (keyed by [key]), its version rows and the
     * foreign key between them. The API row is keyed by its path, the others by their name.
     */
    enum class Family(
        val table: String,
        val versions: String,
        val fk: String,
        val key: String = "name",
    ) {
        TEMPLATE("templates", "template_versions", "template_id"),
        PARAMETER_SET("parameter_sets", "parameter_set_versions", "parameter_set_id"),
        PIPELINE("pipelines", "pipeline_versions", "pipeline_id"),
        VISUALIZATION("visualizations", "visualization_versions", "visualization_id"),
        DASHBOARD("dashboards", "dashboard_versions", "dashboard_id"),
        API("published_endpoints", "published_endpoint_versions", "endpoint_id", key = "path_pattern"),
    }

    /** The version the object's pointer names. */
    fun currentVersion(
        jdbc: Jdbc,
        family: Family,
        name: String,
    ): Int = jdbc.scalar("SELECT current_version FROM ${family.table} WHERE ${family.key} = '$name'").toInt()

    /** The body hash of the version the pointer names. */
    fun currentHash(
        jdbc: Jdbc,
        family: Family,
        name: String,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM ${family.versions} v JOIN ${family.table} o ON o.id = v.${family.fk}" +
                " WHERE o.${family.key} = '$name' AND v.version = o.current_version",
        )

    /** The body hash of one exact version. */
    fun hashOf(
        jdbc: Jdbc,
        family: Family,
        name: String,
        version: Int,
    ): String =
        jdbc.scalar(
            "SELECT v.body_hash FROM ${family.versions} v JOIN ${family.table} o ON o.id = v.${family.fk}" +
                " WHERE o.${family.key} = '$name' AND v.version = $version",
        )

    /** The highest version row that landed, whatever the pointer names (the exemplar's `uatLandedVersion`). */
    fun landedVersion(
        jdbc: Jdbc,
        family: Family,
        name: String,
    ): Int =
        jdbc
            .scalar(
                "SELECT MAX(v.version) FROM ${family.versions} v JOIN ${family.table} o ON o.id = v.${family.fk}" +
                    " WHERE o.${family.key} = '$name'",
            ).toInt()

    /** How many version rows the object holds. */
    fun versionRows(
        jdbc: Jdbc,
        family: Family,
        name: String,
    ): Int =
        jdbc
            .scalar(
                "SELECT COUNT(*) FROM ${family.versions} v JOIN ${family.table} o ON o.id = v.${family.fk}" +
                    " WHERE o.${family.key} = '$name'",
            ).toInt()

    // ------------------------------------------------------------------ content (REST, as the admin)

    /** The exemplar's `registerDatasourceOn`: an H2 datasource local to [port]. */
    fun registerDatasourceOn(
        port: Int,
        name: String,
    ) {
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session())
            .body(
                """
                {"name": "$name", "display_name": "Promotion chain E2E", "dialect": "H2",
                 "jdbc_url": "jdbc:h2:mem:promo_chain_${port}_$name;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
                 "username": "sa", "password": "sa"}
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .extract()
            .let { require(it.statusCode() == 201) { "datasource '$name' create failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    /** The exemplar's `createTemplateOn` + `releaseTemplateOn`: a template created and released. */
    fun createReleasedTemplateOn(
        port: Int,
        id: String,
        body: String,
        isLibrary: Boolean = false,
        imports: List<String> = emptyList(),
        dialect: String = "H2",
    ) {
        val importsJson = imports.joinToString(",") { """{"id": "$it", "version": 1, "alias": "lib"}""" }
        val hash =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session())
                .body(
                    """
                    {"id": "$id", "dialect": "$dialect", "display_name": "Promotion chain $id",
                     "description": "Promotion chain E2E template", "is_library": $isLibrary,
                     "imports": [$importsJson], "body": ${mapper.writeValueAsString(body)}}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/templates")
                .then()
                .extract()
                .let {
                    require(it.statusCode() == 201) { "template '$id' create failed ${it.statusCode()}: ${it.body().asString()}" }
                    it.jsonPath().getString("data.body_hash")
                }
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session())
            .header("If-Match", hash)
            .body("""{"name": "$id"}""")
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "template '$id' release failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    /** The exemplar's `createPipelineOn` + `releasePipelineOn`: a pipeline created and released at version 1. */
    fun createReleasedPipelineOn(
        port: Int,
        name: String,
        nodes: List<Map<String, Any?>>,
    ) {
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to name,
                    "display_name" to name,
                    "description" to "Promotion chain E2E",
                    "nodes" to nodes,
                ),
            )
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session())
                .body(body)
                .`when`()
                .post("/api/v1/pipelines")
                .then()
                .extract()
        require(created.statusCode() == 201) { "pipeline '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        releasePipelineOn(port, name, created.jsonPath().getString("data.id"), created.jsonPath().getString("data.body_hash"))
    }

    private fun releasePipelineOn(
        port: Int,
        name: String,
        id: String,
        hash: String,
    ) {
        given()
            .port(port)
            .asSession(session())
            .header("If-Match", hash)
            .`when`()
            .post("/api/v1/pipelines/$id/release")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "pipeline '$name' release failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    /**
     * The exemplar's `bumpAndRelease`, writing the pipeline's own [nodes] back under a revised
     * DESCRIPTION — content, so the new version's body hash differs — released as the next version.
     * The fixture sends the authored body so the version bump does not depend on a GET response
     * having the same shape as a draft PUT request.
     */
    fun bumpAndReleaseOn(
        port: Int,
        jdbc: Jdbc,
        name: String,
        nodes: List<Map<String, Any?>>,
    ) {
        val id = jdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")
        val hash = currentHash(jdbc, Family.PIPELINE, name)
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to name,
                    "display_name" to name,
                    "description" to "Promotion chain E2E, revised ${UUID.randomUUID()}",
                    "nodes" to nodes,
                ),
            )
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session())
            .header("If-Match", hash)
            .body(body)
            .`when`()
            .put("/api/v1/pipelines/$id")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "pipeline '$name' draft failed ${it.statusCode()}: ${it.body().asString()}" } }
        val draftHash =
            given()
                .port(port)
                .asSession(session())
                .`when`()
                .get("/api/v1/pipelines/$id")
                .then()
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        releasePipelineOn(port, name, id, draftHash)
    }

    /**
     * #523 — [bumpAndReleaseOn]'s first half alone: the pipeline's [nodes] written back under a revised description as
     * a DRAFT, not released. [expectedHash] is the If-Match the PUT carries (the pointer's version by default).
     */
    fun draftOn(
        port: Int,
        jdbc: Jdbc,
        name: String,
        nodes: List<Map<String, Any?>>,
        expectedHash: String = currentHash(jdbc, Family.PIPELINE, name),
    ) {
        val id = jdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")
        val body =
            mapper.writeValueAsString(
                mapOf(
                    "schema_version" to 1,
                    "name" to name,
                    "display_name" to name,
                    "description" to "Promotion chain E2E, draft ${UUID.randomUUID()}",
                    "nodes" to nodes,
                ),
            )
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session())
            .header("If-Match", expectedHash)
            .body(body)
            .`when`()
            .put("/api/v1/pipelines/$id")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "pipeline '$name' draft failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    /** #523 — the supported discard verb (versioning §3.4) of one RELEASED [version] of the pipeline [name]. */
    fun discardOn(
        port: Int,
        jdbc: Jdbc,
        name: String,
        version: Int,
    ) {
        val id = jdbc.scalar("SELECT id::text FROM pipelines WHERE name = '$name'")
        given()
            .port(port)
            .asSession(session())
            .`when`()
            .post("/api/v1/pipelines/$id/versions/$version/discard")
            .then()
            .extract()
            .let {
                require(
                    it.statusCode() == 200,
                ) { "pipeline '$name' discard of $version failed ${it.statusCode()}: ${it.body().asString()}" }
            }
    }

    /** #523 — an endpoint key named [name] minted on [port] (keys are environment-local), bound at [bindings]; its plaintext. */
    fun mintEndpointKeyOn(
        port: Int,
        name: String,
        bindings: List<String> = emptyList(),
    ): String =
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session())
            .body("""{"name": "$name", "kind": "endpoint", "bindings": ${bindings.joinToString(",", "[", "]") { "\"$it\"" }}}""")
            .`when`()
            .post("/api/v1/auth/api-keys")
            .then()
            .statusCode(201)
            .extract()
            .jsonPath()
            .getString("data.key")

    /** The exemplar's `createReleasedSetOn`: a constants-only parameter set, released. */
    fun createReleasedSetOn(
        port: Int,
        name: String,
    ) {
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session())
                .body(
                    """
                    {"name": "$name", "display_name": "Promotion chain filters", "description": "the chain's set",
                     "parameters": [
                       {"name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                        "cardinality": "SINGLE", "required": true,
                        "source": {"constants": [{"value": "EMEA", "display_value": "EMEA", "is_default": true}]}}
                     ]}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/parameter-sets")
                .then()
                .extract()
        require(created.statusCode() == 201) { "set '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        given()
            .port(port)
            .contentType(ContentType.JSON)
            .asSession(session())
            .header("If-Match", created.jsonPath().getString("data.body_hash"))
            .`when`()
            .post("/api/v1/parameter-sets/${created.jsonPath().getString("data.id")}/release")
            .then()
            .extract()
            .let { require(it.statusCode() == 200) { "set '$name' release failed ${it.statusCode()}: ${it.body().asString()}" } }
    }

    /**
     * The exemplar's `createReleasedVisualizationOn`: created as a draft over REST, then stamped
     * RELEASED by SQL on [jdbc] (the evidence gate refuses a REST release; the L2 fixtures' precedent).
     */
    fun createReleasedVisualizationOn(
        port: Int,
        jdbc: Jdbc,
        name: String,
    ) {
        val body =
            """
            {"name": "$name", "display_name": "Promotion chain viz", "description": "promotion chain",
             "renderer": {"kind": "chart", "version": "1"},
             "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
             "config": {"title": {"text": "Revenue"}, "mark": {"type": "bar"},
                        "encoding": {"x": {"field": "month", "type": "temporal", "sort": "ascending"},
                                     "y": {"field": "amount", "type": "quantitative", "aggregate": "sum"}}},
             "bindings": {"amount": "amount", "month": "month"},
             "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                  "assertions": [{"kind": "rendered"}]}]}}
            """.trimIndent()
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session())
                .body(body)
                .`when`()
                .post("/api/v1/visualizations")
                .then()
                .extract()
        require(created.statusCode() == 201) { "visualization '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        stampReleased(jdbc, Family.VISUALIZATION, created.jsonPath().getString("data.id"))
    }

    /**
     * The exemplar's `createReleasedDashboardOn`, over ONE visualization pinned twice and one
     * source pipeline at [sourceVersion]; stamped RELEASED by SQL like the visualization.
     */
    fun createReleasedDashboardOn(
        port: Int,
        jdbc: Jdbc,
        name: String,
        visualization: String,
        sourcePipeline: String,
        sourceVersion: Int,
    ) {
        val occurrence = { suffix: String ->
            """{"name": "chart_$suffix", "type": "visualization", "visualization": {"name": "$visualization", "version": 1},
               "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}"""
        }
        val grid =
            listOf("chart_a", "chart_b", "refresh_button")
                .mapIndexed { row, item -> """{"name": "$item", "x": 0, "y": $row, "w": 6, "h": 4}""" }
                .joinToString(",")
        val body =
            """
            {"name": "$name", "display_name": "Promotion chain dash", "description": "promotion chain",
             "sources": [{"name": "src0", "pipeline": {"name": "$sourcePipeline", "version": $sourceVersion}, "parameters": {}}],
             "visualizations": [${occurrence("a")}, ${occurrence("b")}],
             "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets", "targets": ["chart_a"], "initial": true}],
             "action_controls": [{"name": "refresh_button", "type": "action_control", "action": "refresh_overview", "label": "Apply"}],
             "layout": {"grid": [$grid], "columns": 12},
             "timeouts": {"refresh_seconds": 300}}
            """.trimIndent()
        val created =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session())
                .body(body)
                .`when`()
                .post("/api/v1/dashboards")
                .then()
                .extract()
        require(created.statusCode() == 201) { "dashboard '$name' create failed ${created.statusCode()}: ${created.body().asString()}" }
        stampReleased(jdbc, Family.DASHBOARD, created.jsonPath().getString("data.id"))
    }

    /** The rows a real release writes, stamped by SQL (the exemplar's `stampReleased`). */
    private fun stampReleased(
        jdbc: Jdbc,
        family: Family,
        id: String,
    ) {
        jdbc.execute(
            "UPDATE ${family.versions} SET status = 'RELEASED', released_at = NOW(), released_by = '$ADMIN_USER_ID'" +
                " WHERE ${family.fk} = '$id' AND version = 1",
        )
        jdbc.execute("UPDATE ${family.table} SET current_version = 1 WHERE id = '$id'")
    }

    /** The exemplar's `publishOn` for a GET: an API at [path] pinning [pipeline]@[version], released, with NO key bound. */
    fun publishGetOn(
        port: Int,
        path: String,
        pipeline: String,
        version: Int,
    ) {
        val id =
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(session())
                .body("""{"path": "$path", "method": "GET", "pipeline": "$pipeline", "pipeline_version": $version}""")
                .`when`()
                .post("/api/v1/endpoints")
                .then()
                .statusCode(201)
                .extract()
                .jsonPath()
                .getString("data.id")
        val hash =
            given()
                .port(port)
                .asSession(session())
                .get("/api/v1/endpoints/$id/versions/1")
                .jsonPath()
                .getString("data.body_hash")
        given()
            .port(port)
            .asSession(session())
            .header("If-Match", hash)
            .post("/api/v1/endpoints/$id/release")
            .then()
            .statusCode(200)
    }

    // ------------------------------------------------------------------ driving promotion (reflection)

    /** One row of the plan: a name, the sender's version, the target's (0 = absent on the target). */
    data class Row(
        val name: String,
        val localVersion: Int,
        val targetVersion: Int,
    )

    /** `PromotionService.Plan`, read by its getters: the four families' rows and the target it was read from. */
    data class Plan(
        val targetDeployment: String,
        val targetAuthoringEnabled: Boolean,
        val pipelines: List<Row>,
        val parameterSets: List<Row>,
        val visualizations: List<Row>,
        val dashboards: List<Row>,
        /** #523: templates are rows of the listing too (R2a). */
        val templates: List<Row> = emptyList(),
        /** Level 2: the API rows, each named by its route key. */
        val endpoints: List<Row> = emptyList(),
        /** The target's `envelope_version`, as the plan read it. */
        val targetEnvelopeVersion: Int = 0,
    ) {
        val isEmpty: Boolean
            get() =
                templates.isEmpty() && pipelines.isEmpty() && parameterSets.isEmpty() && visualizations.isEmpty() &&
                    dashboards.isEmpty() && endpoints.isEmpty()
    }

    /** A refusal's catalogued code and details, unwrapped from the reflective call. */
    class Refused(
        val code: String,
        val details: Any?,
        cause: Throwable,
    ) : RuntimeException("promotion refused: code=$code details=$details message=${cause.message}", cause)

    /**
     * The `PromotionService` of one deployment, driven by reflection as the exemplar drives dev's:
     * `tests/integration-tests` does not compile against `:modules:web` (its KDoc, "Reflection, deliberately").
     */
    class Sender(
        private val context: ConfigurableApplicationContext,
    ) {
        private val service: Any
            get() = context.getBean(Class.forName("co.datapipelines.web.pipelines.PromotionService"))

        /** `plan(workspaceId, workspaceName)` — what the promotion page renders. */
        fun plan(): Plan {
            val plan = invoke(service.javaClass.getMethod("plan", UUID::class.java, String::class.java), WORKSPACE_ID, WORKSPACE)
            return Plan(
                targetDeployment = getter(plan, "getTargetDeployment") as String,
                targetAuthoringEnabled = getter(plan, "getTargetAuthoringEnabled") as Boolean,
                pipelines = rows(plan, "getPromotable"),
                parameterSets = rows(plan, "getPromotableParameterSets"),
                visualizations = rows(plan, "getPromotableVisualizations"),
                dashboards = rows(plan, "getPromotableDashboards"),
                templates = rows(plan, "getPromotableTemplates"),
                endpoints = rows(plan, "getPromotableEndpoints"),
                targetEnvelopeVersion = getter(plan, "getTargetEnvelopeVersion") as Int,
            )
        }

        /** Every row [plan] lists, selected — the mutation entry with every family's names. */
        fun promote(plan: Plan): Map<String, Any?> =
            promote(
                templates = plan.templates.map { it.name },
                pipelines = plan.pipelines.map { it.name },
                parameterSets = plan.parameterSets.map { it.name },
                visualizations = plan.visualizations.map { it.name },
                dashboards = plan.dashboards.map { it.name },
                endpoints = plan.endpoints.map { it.name },
            )

        /**
         * #523 §C's mutation entry `promote(workspaceId, workspaceName, actor, lensed, templates, parameterSets,
         * pipelines, visualizations, dashboards, endpoints)` as the administrator ([lensed] false unless asked), its run read as
         * `asTree()`; a refusal is thrown as [Refused].
         */
        fun promote(
            templates: List<String> = emptyList(),
            pipelines: List<String> = emptyList(),
            parameterSets: List<String> = emptyList(),
            visualizations: List<String> = emptyList(),
            dashboards: List<String> = emptyList(),
            endpoints: List<String> = emptyList(),
            lensed: Boolean = false,
        ): Map<String, Any?> {
            val method =
                service.javaClass.getMethod(
                    "promote",
                    UUID::class.java,
                    String::class.java,
                    UUID::class.java,
                    java.lang.Boolean.TYPE,
                    List::class.java,
                    List::class.java,
                    List::class.java,
                    List::class.java,
                    List::class.java,
                    List::class.java,
                )
            val run =
                invoke(
                    method,
                    WORKSPACE_ID,
                    WORKSPACE,
                    UUID.fromString(ADMIN_USER_ID),
                    lensed,
                    templates,
                    parameterSets,
                    pipelines,
                    visualizations,
                    dashboards,
                    endpoints,
                )
            @Suppress("UNCHECKED_CAST")
            return run.javaClass.getMethod("asTree").invoke(run) as Map<String, Any?>
        }

        /**
         * The reflective call, unwrapped. `InvocationTargetException` is reflection's envelope and
         * carries nothing of its own: its `targetException` IS the failure, kept whole as the cause
         * of [Refused] or rethrown as itself — the exemplar's `throw e.targetException`, which
         * detekt cannot follow through [refusalOf].
         */
        @Suppress("SwallowedException")
        private fun invoke(
            method: java.lang.reflect.Method,
            vararg args: Any,
        ): Any =
            try {
                method.invoke(service, *args)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw refusalOf(e.targetException)
            }

        /** A catalogued refusal (it carries a CODE) as [Refused]; anything else — a bug, not a refusal — as itself. */
        private fun refusalOf(target: Throwable): Throwable {
            val code = runCatching { target.javaClass.getMethod("getCode").invoke(target) as String }.getOrNull() ?: return target
            return Refused(code, runCatching { target.javaClass.getMethod("getDetails").invoke(target) }.getOrNull(), target)
        }

        @Suppress("UNCHECKED_CAST")
        private fun rows(
            plan: Any,
            getter: String,
        ): List<Row> =
            (getter(plan, getter) as List<Any>).map {
                Row(getter(it, "getName") as String, getter(it, "getLocalVersion") as Int, getter(it, "getTargetVersion") as Int)
            }

        private fun getter(
            target: Any,
            name: String,
        ): Any? = target.javaClass.getMethod(name).invoke(target)
    }

    // ------------------------------------------------------------------ boot

    /**
     * The exemplar's `boot`: one deployment on its own Postgres and Redis, in this JVM, with
     * command-line arguments (they win over application.yml's placeholders; builder properties
     * would not).
     */
    fun boot(
        postgres: PostgreSQLContainer<*>,
        redis: GenericContainer<*>,
        name: String,
        authoring: Boolean,
        extra: List<String>,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .run(
                *(
                    listOf(
                        "--server.port=0",
                        "--management.server.port=0",
                        "--spring.datasource.url=${postgres.jdbcUrl}",
                        "--spring.datasource.username=${postgres.username}",
                        "--spring.datasource.password=${postgres.password}",
                        "--datapipelines.redis.password=",
                        "--datapipelines.redis.host=${redis.host}",
                        "--datapipelines.redis.port=${redis.getMappedPort(REDIS_PORT)}",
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

    companion object {
        const val REDIS_PORT = 6379
        const val WORKSPACE = "default"
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        const val ADMIN_USER_ID = "aaaa0000-0000-0000-0000-0000000001e2"
        private const val ADMIN_EMAIL = "e2e-promotion-chain@datapipelines.test"

        fun portOf(context: ConfigurableApplicationContext): Int =
            Integer.parseInt(checkNotNull(context.environment.getProperty("local.server.port")))
    }
}
