package co.datapipelines.web.requestlimits

import co.datapipelines.application.dashboards.DashboardKeyService
import co.datapipelines.application.endpoints.EndpointKeyBindingRepository
import co.datapipelines.application.endpoints.EndpointKeyService
import co.datapipelines.application.endpoints.EndpointPublishService
import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiExceptionHandler
import co.datapipelines.web.api.jackson2Converter
import co.datapipelines.web.authapi.AuthController
import co.datapipelines.web.dashboards.DashboardKeyBindingsController
import co.datapipelines.web.endpoints.EndpointsController
import co.datapipelines.web.pipelines.PromotionController
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionLakeTableStatesService
import co.datapipelines.web.pipelines.PromotionReceiveService
import co.datapipelines.web.pipelines.PromotionWire
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.http.converter.ByteArrayHttpMessageConverter
import org.springframework.http.converter.StringHttpMessageConverter
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.UUID

/**
 * #333 reader 4 - the five DTO-bodied handlers (#382 added the dashboard key binding) refuse a JSON number or
 * boolean where the DTO declares a STRING (and a string or float where it declares an integer), refuse an unknown key on every request
 * DTO that is not a cross-version wire, and never echo the value.
 *
 * Boot's mapper binds a scalar into a String field as text (`"name": 12` is the key named "12"), and the
 * bind happens in Spring's message converter, before any handler line - so the only place a route can own
 * the read is to take the body as a tree and bind it through a strict mapper. These cases go through the
 * real [ApiExceptionHandler] on standalone MVC, the collaborators STRICT mocks with nothing stubbed: a case
 * that reached one would fail, which is the point - a refusal happens before any service is touched.
 *
 * Every refusal asserts the KEY SET of `details`, that the response names the field's path, and that a
 * 9-digit sentinel is ABSENT from the whole body - so a message built from Jackson's own text (which quotes
 * the value) cannot pass.
 */
class StrictBodyReadersTest {
    private val apiKeyService = mockk<ApiKeyService>()
    private val apiKeyRepository = mockk<ApiKeyRepository>()
    private val userService = mockk<UserService>()
    private val endpointKeyService = mockk<EndpointKeyService>()
    private val publishing = mockk<EndpointPublishService>()
    private val bindings = mockk<EndpointKeyBindingRepository>()
    private val inventoryService = mockk<PromotionInventoryService>()
    private val receiveService = mockk<PromotionReceiveService>()
    private val dashboardKeys = mockk<DashboardKeyService>()

    /** #792 — the lake question's service: strict, nothing stubbed but the one admitted case's answer. */
    private val lakeTableStates = mockk<PromotionLakeTableStatesService>()

    private val mvc: MockMvc =
        MockMvcBuilders
            .standaloneSetup(
                AuthController(apiKeyService, apiKeyRepository, userService, endpointKeyService),
                EndpointsController(publishing, endpointKeyService, bindings, apiKeyRepository),
                PromotionController(inventoryService, receiveService, lakeTableStates),
                DashboardKeyBindingsController(dashboardKeys, apiKeyRepository),
            ).setMessageConverters(
                // #834: the promotion push reads raw bytes; Framework 7's stand-alone default would read JSON with Jackson 3.
                ByteArrayHttpMessageConverter(),
                StringHttpMessageConverter(),
                jackson2Converter(jacksonObjectMapper()),
            ).setControllerAdvice(ApiExceptionHandler())
            .build()

    @BeforeEach
    fun authenticate() {
        val principal =
            AuthenticatedPrincipal(
                UUID.randomUUID(),
                "a@b.c",
                "A",
                AuthMethod.API_KEY,
                "dpk_abc",
                workspace = WorkspaceContext(UUID.randomUUID(), "acme"),
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `a number or a boolean where a string is declared is refused with its path on all six routes, never bound as text`() {
        STRING_CASES.forEach { case ->
            SCALARS.forEach { scalar ->
                withClue("${case.route} ${case.path} = $scalar") {
                    val body = case.bodyWith(scalar)
                    val reply = refused(case.route, body)

                    reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
                    reply.at("/error/details/reason").asText() shouldBe "wrong_type"
                    reply.at("/error/details/path").asText() shouldBe case.path
                    reply.at("/error/details/expected").asText() shouldBe "a string"
                    detailKeys(reply) shouldContainExactlyInAnyOrder listOf("reason", "path", "expected")
                    reply.toString() shouldNotContain SENTINEL.toString()
                }
            }
        }
    }

    @Test
    fun `a string or a float where an integer is declared is refused, never coerced`() {
        listOf("\"5\"", "5.5").forEach { scalar ->
            withClue("timeout_seconds = $scalar") {
                val reply = refused(ENDPOINTS, """{"path":"/a","pipeline":"p","timeout_seconds":$scalar}""")

                reply.at("/error/details/reason").asText() shouldBe "wrong_type"
                reply.at("/error/details/path").asText() shouldBe "timeout_seconds"
                reply.at("/error/details/expected").asText() shouldBe "an integer"
            }
        }
    }

    @Test
    fun `an unknown key on every request DTO that is not a cross-version wire is refused by name, the key clipped`() {
        UNKNOWN_KEY_CASES.forEach { (route, body) ->
            withClue("$route with a $GARBAGE_LENGTH-char unknown key") {
                val reply = refused(route, body)

                reply.at("/error/details/reason").asText() shouldBe "unknown_key"
                detailKeys(reply) shouldContainExactlyInAnyOrder listOf("reason", "path")
                (reply.at("/error/details/path").asText().length <= MAX_PATH_ECHO) shouldBe true
                reply.toString() shouldNotContain GARBAGE
            }
        }
    }

    @Test
    fun `a missing required field is the same refusal naming the field`() {
        MISSING_CASES.forEach { (route, caseOf) ->
            withClue("$route missing ${caseOf.second}") {
                val reply = refused(route, caseOf.first)

                reply.at("/error/details/reason").asText() shouldBe "missing"
                reply.at("/error/details/path").asText() shouldBe caseOf.second
                detailKeys(reply) shouldContainExactlyInAnyOrder listOf("reason", "path")
            }
        }
    }

    @Test
    fun `a body that is not an object is refused as wrong_type at the root`() {
        ROOT_ROUTES.forEach { route ->
            withClue(route) {
                val reply = refused(route, "[1,2]")

                reply.at("/error/details/reason").asText() shouldBe "wrong_type"
                reply.at("/error/details/expected").asText() shouldBe "an object"
                detailKeys(reply) shouldContainExactlyInAnyOrder listOf("reason", "path", "expected")
            }
        }
    }

    /**
     * #382's non-vacuity floor: the dashboard binding route carries all THREE String fields, a missing
     * required field, an unknown key and a root-shape case in the tables above, so a table emptied or
     * filtered cannot leave the guard green. The inventory is printed so a reader sees what ran.
     */
    @Test
    fun `the dashboard binding route is in every table with all three fields`() {
        val fields = STRING_CASES.filter { it.route == DASHBOARD_BINDINGS }.map { it.path }
        val inventory =
            "dashboard bindings guard inventory: string fields=$fields x scalars=$SCALARS, " +
                "missing=${MISSING_CASES.filter { it.first == DASHBOARD_BINDINGS }.map { it.second.second }}, " +
                "unknown=${UNKNOWN_KEY_CASES.count { it.first == DASHBOARD_BINDINGS }}, " +
                "root=${ROOT_ROUTES.count { it == DASHBOARD_BINDINGS }}"
        println(inventory)

        withClue(inventory) {
            fields shouldContainExactlyInAnyOrder listOf("name_prefix", "api_key_name", "api_key_id")
            MISSING_CASES.count { it.first == DASHBOARD_BINDINGS } shouldBe 1
            UNKNOWN_KEY_CASES.count { it.first == DASHBOARD_BINDINGS } shouldBe 1
            ROOT_ROUTES.count { it == DASHBOARD_BINDINGS } shouldBe 1
        }
    }

    /** Envelope v1 push is closed-field: an unknown top-level key is refused with 400 unknown_key. */
    @Test
    fun `the promotion push refuses an unknown top-level key`() {
        val reply = refused(PUSH, """{$PUSH_HEAD,"from_the_future":1}""")

        reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        reply.at("/error/details/reason").asText() shouldBe "unknown_key"
        reply.at("/error/details/path").asText() shouldBe "from_the_future"
    }

    /** Envelope v1 rejects legacy push bodies without envelope_version with 409 sender_outdated. */
    @Test
    fun `a legacy push body without envelope_version is refused sender_outdated`() {
        val result =
            mvc
                .perform(
                    post(PUSH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"source_env":"s","key_fingerprint":"f","workspace":"w","run_id":"$RUN_ID"}"""),
                ).andReturn()

        result.response.status shouldBe 409
        JSON.readTree(result.response.contentAsString).at("/error/code").asText() shouldBe
            PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED
    }

    /** Coercion still fails on declared strings of the envelope v1 push object. */
    @Test
    fun `the promotion push refuses a number where a string is declared`() {
        val head = PUSH_HEAD.replace(""""workspace":"w"""", """"workspace":$SENTINEL""")
        val reply = refused(PUSH, """{$head}""")

        reply.at("/error/details/reason").asText() shouldBe "wrong_type"
        reply.at("/error/details/path").asText() shouldBe "workspace"
    }

    /** `operation_id` is declared a string: non-string JSON types are refused at the binder with their path. */
    @Test
    fun `the promotion step refuses an operation_id of any JSON type but a string, with its path`() {
        listOf(SENTINEL.toString(), "true", "[\"$RUN_ID\"]", "{\"id\":\"$RUN_ID\"}").forEach { value ->
            withClue("operation_id = $value") {
                val head = PUSH_HEAD.replace(""""operation_id":"$RUN_ID"""", """"operation_id":$value""")
                val reply = refused(PUSH, """{$head}""")

                reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
                reply.at("/error/details/reason").asText() shouldBe "wrong_type"
                reply.at("/error/details/path").asText() shouldBe "operation_id"
                reply.at("/error/details/expected").asText() shouldBe "a string"
            }
        }
    }

    /** A valid envelope v1 push binds and hands `operation_id` to `receiveService.applyPush` unchanged. */
    @Test
    fun `the promotion step binds a string operation_id and hands it to the receiver unchanged`() {
        every { receiveService.applyPush(any(), any()) } returns JSON.createObjectNode()

        val result = mvc.perform(post(PUSH).contentType(MediaType.APPLICATION_JSON).content("""{$PUSH_HEAD}""")).andReturn()

        result.response.status shouldBe 200
        verify(exactly = 1) { receiveService.applyPush(match { it.operationId == RUN_ID }, any()) }
    }

    /** #791 — a `lake_references` row binds strictly for types: a string where the integer `version` is declared refuses. */
    @Test
    fun `the promotion push refuses a lake reference row whose version is a string`() {
        val head = PUSH_HEAD.replace(""""lake_references":[]""", """"lake_references":[${lakeRow(""""version":"3",""")}]""")
        val reply = refused(PUSH, """{$head}""")

        reply.at("/error/details/reason").asText() shouldBe "wrong_type"
        reply.at("/error/details/path").asText() shouldBe "lake_references[0].version"
    }

    @Test
    fun `the promotion push refuses null entries in the lake reference array`() {
        val head = PUSH_HEAD.replace(""""lake_references":[]""", """"lake_references":[null]""")
        val reply = refused(PUSH, """{$head}""")

        reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        reply.at("/error/details/reason").asText() shouldBe "missing"
        reply.at("/error/details/path").asText() shouldBe "lake_references[0]"
    }

    @Test
    fun `the promotion push refuses absent and null lake reference versions`() {
        listOf("", """"version":null,""").forEach { version ->
            val head = PUSH_HEAD.replace(""""lake_references":[]""", """"lake_references":[${lakeRow(version)}]""")
            val reply = refused(PUSH, """{$head}""")

            reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
            reply.at("/error/details/path").asText() shouldBe "lake_references[0].version"
        }
    }

    /** #791 — a lake reference row tolerates an unknown member on `LakeReference`. */
    @Test
    fun `the promotion push tolerates an unknown member inside a lake reference row`() {
        every { receiveService.applyPush(any(), any()) } returns JSON.createObjectNode()

        val head =
            PUSH_HEAD.replace(
                """"lake_references":[]""",
                """"lake_references":[${lakeRow(""""version":3,"from_the_future":1,""")}]""",
            )
        val result = mvc.perform(post(PUSH).contentType(MediaType.APPLICATION_JSON).content("""{$head}""")).andReturn()

        result.response.status shouldBe 200
        verify(exactly = 1) { receiveService.applyPush(any(), any()) }
    }

    /**
     * #792 — what the lake question's 400 repeats: the PATH, never the value. A wrong-typed member holding the number
     * 7920792, and 501 rows whose datasource is `zz-value-792`: neither value is anywhere in the serialized body.
     */
    @Test
    fun `the lake question's refusals name the path and never echo the value`() {
        listOf(
            """{"workspace":"acme","rows":[{"datasource":7920792,"written":{"table":"t"}}]}""",
            """{"workspace":"acme","rows":[{"datasource":"d","written":{"schema":7920792,"table":"t"}}]}""",
            """{"workspace":"acme","rows":[${List(501) { ZZ_ROW }.joinToString(",")}]}""",
        ).forEach { body ->
            val reply = refused(LAKE_TABLE_STATES, body)

            reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
            reply.toString() shouldNotContain "7920792"
            reply.toString() shouldNotContain "zz-value-792"
        }
    }

    /**
     * #792 route 4 — an unknown workspace is the inventory's own 404: its message and `details.workspace` carry the asked
     * name, and nothing else of the request.
     */
    @Test
    fun `the lake question's unknown workspace carries the asked name and nothing else of the request`() {
        every { lakeTableStates.answer("zz-missing-792", any()) } throws
            co.datapipelines.auth.WorkspaceNotFoundException("zz-missing-792")

        val result =
            mvc
                .perform(
                    post(LAKE_TABLE_STATES)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"workspace":" zz-missing-792 ","rows":[{"datasource":"zz-ds-792","written":{"table":"zz-t-792"}}]}"""),
                ).andReturn()
        val reply = JSON.readTree(result.response.contentAsString)

        result.response.status shouldBe 404
        reply.at("/error/code").asText() shouldBe "workspace.not_found"
        reply.at("/error/message").asText() shouldContain "zz-missing-792"
        reply.at("/error/details/workspace").asText() shouldBe "zz-missing-792"
        reply.toString() shouldNotContain "zz-ds-792"
        reply.toString() shouldNotContain "zz-t-792"
    }

    private fun lakeRow(extraFields: String) =
        """{"family":"pipeline","name":"acme/p",$extraFields"node_id":"read","datasource":"lake_main",""" +
            """"written":{"catalog":null,"schema":null,"table":"events"},"resolved":{"namespace":["north"],"table":"events"}}"""

    private fun refused(
        route: String,
        body: String,
    ): JsonNode {
        val result = mvc.perform(post(route).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn()

        withClue("status for $route <- $body") { result.response.status shouldBe 400 }
        confirmVerified(
            apiKeyService,
            apiKeyRepository,
            userService,
            endpointKeyService,
            publishing,
            bindings,
            receiveService,
            dashboardKeys,
            lakeTableStates,
        )
        return JSON.readTree(result.response.contentAsString)
    }

    private fun detailKeys(reply: JsonNode): List<String> =
        reply
            .at("/error/details")
            .fieldNames()
            .asSequence()
            .toList()

    private data class StringCase(
        val route: String,
        val path: String,
        val template: String,
    ) {
        /** [template] with the field's JSON value replaced by [scalar] (`%s`). */
        fun bodyWith(scalar: String): String = template.replace("%s", scalar)
    }

    private companion object {
        const val SENTINEL = 987654321
        const val GARBAGE_LENGTH = 2_048
        const val MAX_PATH_ECHO = 161

        const val AUTH_KEYS = "/api/v1/auth/api-keys"
        const val ENDPOINTS = "/api/v1/endpoints"
        const val BINDINGS = "/api/v1/endpoints/bindings"
        const val PUSH = "/api/v1/promotion/push"
        const val DASHBOARD_BINDINGS = "/api/v1/dashboards/bindings"
        const val LAKE_TABLE_STATES = "/api/v1/promotion/lake-table-states"
        const val ZZ_ROW = """{"datasource":"zz-value-792","written":{"table":"t"}}"""

        /** The two scalar shapes a String field must refuse: a number (the sentinel) and a boolean. */
        val SCALARS = listOf(SENTINEL.toString(), "true")

        val GARBAGE = "k".repeat(GARBAGE_LENGTH)

        val ROOT_ROUTES = listOf(AUTH_KEYS, ENDPOINTS, BINDINGS, PUSH, DASHBOARD_BINDINGS, LAKE_TABLE_STATES)

        val UNKNOWN_KEY_CASES =
            listOf(
                AUTH_KEYS to """{"name":"n","kind":"mcp","$GARBAGE":1}""",
                ENDPOINTS to """{"path":"/a","pipeline":"p","$GARBAGE":1}""",
                BINDINGS to """{"path_prefix":"/a","api_key_id":"dpk_1","$GARBAGE":1}""",
                DASHBOARD_BINDINGS to """{"name_prefix":"a","api_key_id":"dpk_1","$GARBAGE":1}""",
            )

        val MISSING_CASES =
            listOf(
                AUTH_KEYS to ("""{"kind":"mcp"}""" to "name"),
                ENDPOINTS to ("""{"pipeline":"p"}""" to "path"),
                BINDINGS to ("""{"api_key_id":"dpk_1"}""" to "path_prefix"),
                DASHBOARD_BINDINGS to ("""{"api_key_id":"dpk_1"}""" to "name_prefix"),
            )

        /** A canonical operation id and zero digest for envelope v1 strict-binding checks. */
        const val RUN_ID = "0b6f8a52-3c1d-4e7a-9f20-5d4c3b2a1908"
        const val ZERO_SHA = "0000000000000000000000000000000000000000000000000000000000000000"

        /** Complete envelope v1 push fields without braces. */
        const val PUSH_HEAD =
            """"envelope_version":1,"workspace":"w","source_env":"s","operation_id":"$RUN_ID","step_id":1,""" +
                """"plan_sha256":"$ZERO_SHA","family":"pipeline","format_version":1,"entries":[],"lake_references":[],""" +
                """"stage_required":false,"payload_sha256":"$ZERO_SHA""""

        val JSON = ObjectMapper()

        /** #792 — a lake question of workspace `w` with ONE row whose members are [row] (without the braces). */
        fun lakeRows(row: String) = """{"workspace":"w","rows":[{$row}]}"""

        /** The whole push with [member]'s declared [value] replaced by the `%s` a case fills in. */
        fun pushWithout(
            member: String,
            value: String,
        ) = "{" + PUSH_HEAD.replace("\"$member\":\"$value\"", "\"$member\":%s") + "}"

        val STRING_CASES =
            listOf(
                StringCase(AUTH_KEYS, "name", """{"name":%s,"kind":"mcp"}"""),
                StringCase(AUTH_KEYS, "role", """{"name":"n","kind":"mcp","role":%s}"""),
                StringCase(AUTH_KEYS, "kind", """{"name":"n","kind":%s}"""),
                StringCase(AUTH_KEYS, "bindings[0]", """{"name":"n","kind":"endpoint","bindings":[%s]}"""),
                StringCase(ENDPOINTS, "path", """{"path":%s,"pipeline":"p"}"""),
                StringCase(ENDPOINTS, "pipeline", """{"path":"/a","pipeline":%s}"""),
                StringCase(ENDPOINTS, "description", """{"path":"/a","pipeline":"p","description":%s}"""),
                StringCase(BINDINGS, "path_prefix", """{"path_prefix":%s}"""),
                StringCase(BINDINGS, "api_key_name", """{"path_prefix":"/a","api_key_name":%s}"""),
                StringCase(BINDINGS, "api_key_id", """{"path_prefix":"/a","api_key_id":%s}"""),
                StringCase(DASHBOARD_BINDINGS, "name_prefix", """{"name_prefix":%s,"api_key_id":"dpk_1"}"""),
                StringCase(DASHBOARD_BINDINGS, "api_key_name", """{"name_prefix":"a","api_key_name":%s}"""),
                StringCase(DASHBOARD_BINDINGS, "api_key_id", """{"name_prefix":"a","api_key_id":%s}"""),
                StringCase(PUSH, "source_env", pushWithout("source_env", "s")),
                StringCase(PUSH, "workspace", pushWithout("workspace", "w")),
                StringCase(PUSH, "operation_id", pushWithout("operation_id", RUN_ID)),
                StringCase(PUSH, "family", pushWithout("family", "pipeline")),
                // #792 — the lake question: a cross-version wire (no unknown-key case), every declared string strict.
                StringCase(LAKE_TABLE_STATES, "workspace", """{"workspace":%s,"rows":[]}"""),
                StringCase(LAKE_TABLE_STATES, "rows[0].datasource", lakeRows(""""datasource":%s,"written":{"table":"t"}""")),
                StringCase(LAKE_TABLE_STATES, "rows[0].written.catalog", lakeRows(""""datasource":"d","written":{"catalog":%s}""")),
                StringCase(LAKE_TABLE_STATES, "rows[0].written.schema", lakeRows(""""datasource":"d","written":{"schema":%s}""")),
                StringCase(LAKE_TABLE_STATES, "rows[0].written.table", lakeRows(""""datasource":"d","written":{"table":%s}""")),
            )
    }
}
