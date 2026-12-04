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
    fun `a number or a boolean where a string is declared is refused with its path on all five routes, never bound as text`() {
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

    /** The batch is a cross-version wire: an unknown key stays tolerated (`ignoreUnknown` on the class). */
    @Test
    fun `the promotion batch still tolerates an unknown key`() {
        every { receiveService.apply(any(), any()) } returns PromotionWire.Applied("w", "s", 0, 0)

        val result =
            mvc
                .perform(post(PUSH).contentType(MediaType.APPLICATION_JSON).content("""{$PUSH_HEAD,"from_the_future":1}"""))
                .andReturn()

        result.response.status shouldBe 200
        verify(exactly = 1) { receiveService.apply(any(), any()) }
    }

    /**
     * #1153 — an older sender's `bindings` and `grants` on an endpoint entry are never refused as a wrong type, whatever
     * their content. level 2: the `endpoints` arm is read the way the five arms are (one JSON node per entry), so the
     * members reach the receiver's step check, which reads only the level-2 members and stores nothing of the others.
     */
    @Test
    fun `an older sender's key members on an endpoint entry are dropped whatever they hold`() {
        every { receiveService.apply(any(), any()) } returns PromotionWire.Applied("w", "s", 0, 0)

        val result =
            mvc
                .perform(
                    post(PUSH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{$PUSH_HEAD,"endpoints":[{"path":"/a","pipeline":"p","bindings":[1,true,"k"],"grants":[7]}]}"""),
                ).andReturn()

        result.response.status shouldBe 200
        verify(exactly = 1) {
            receiveService.apply(
                match {
                    it.endpoints
                        .single()
                        .path("path")
                        .asText() == "/a" && it.endpoints
                        .single()
                        .path("pipeline")
                        .asText() == "p"
                },
                any(),
            )
        }
    }

    /**
     * The coercion half still applies to the batch, an unknown key beside the bad value changing nothing. level 2: on a
     * declared string of the batch itself, since an entry of any arm is a JSON node the step check reads.
     */
    @Test
    fun `the promotion batch refuses a number where a string is declared even beside an unknown key`() {
        val head = PUSH_HEAD.replace(""""workspace":"w"""", """"workspace":$SENTINEL""")
        val reply = refused(PUSH, """{$head,"from_the_future":1,"endpoints":[{"path":"/a","pipeline":"p"}]}""")

        reply.at("/error/details/reason").asText() shouldBe "wrong_type"
        reply.at("/error/details/path").asText() shouldBe "workspace"
    }

    /**
     * #523 — `run_id` is declared a string: a number, a boolean, an array or an object there is refused at the binder with
     * its path, never coerced to text and never handed to the receiver (whose own check, `run_id_invalid`, judges only a
     * string's form).
     */
    @Test
    fun `the promotion step refuses a run_id of any JSON type but a string, with its path`() {
        listOf(SENTINEL.toString(), "true", "[\"$RUN_ID\"]", "{\"id\":\"$RUN_ID\"}").forEach { value ->
            withClue("run_id = $value") {
                val reply = refused(PUSH, """{"source_env":"s","key_fingerprint":"f","workspace":"w","run_id":$value}""")

                reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
                reply.at("/error/details/reason").asText() shouldBe "wrong_type"
                reply.at("/error/details/path").asText() shouldBe "run_id"
                reply.at("/error/details/expected").asText() shouldBe "a string"
            }
        }
    }

    /** #523 — the binder hands a string `run_id` through as it is; its form is the receiver's row 4. */
    @Test
    fun `the promotion step binds a string run_id and hands it to the receiver unchanged`() {
        every { receiveService.apply(any(), any()) } returns PromotionWire.Applied("w", "s", 0, 0)

        val result = mvc.perform(post(PUSH).contentType(MediaType.APPLICATION_JSON).content("""{$PUSH_HEAD}""")).andReturn()

        result.response.status shouldBe 200
        verify(exactly = 1) { receiveService.apply(match { it.runId == RUN_ID }, any()) }
    }

    /** #791 — a `lake_references` row binds strictly for types: a string where the integer `version` is declared refuses. */
    @Test
    fun `the promotion batch refuses a lake reference row whose version is a string`() {
        val reply = refused(PUSH, """{$PUSH_HEAD,"lake_references":[${lakeRow(""""version":"3",""")}]}""")

        reply.at("/error/details/reason").asText() shouldBe "wrong_type"
        reply.at("/error/details/path").asText() shouldBe "lake_references[0].version"
    }

    @Test
    fun `the promotion batch refuses null entries in the lake reference array`() {
        val reply = refused(PUSH, """{$PUSH_HEAD,"lake_references":[null]}""")

        reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        reply.at("/error/details/reason").asText() shouldBe "missing"
        reply.at("/error/details/path").asText() shouldBe "lake_references[0]"
    }

    @Test
    fun `the promotion batch refuses absent and null lake reference versions`() {
        listOf("", """"version":null,""").forEach { version ->
            val reply = refused(PUSH, """{$PUSH_HEAD,"lake_references":[${lakeRow(version)}]}""")

            reply.at("/error/code").asText() shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
            reply.at("/error/details/path").asText() shouldBe "lake_references[0].version"
        }
    }

    /** #791 — the row type is a cross-version wire too: one unknown member inside a row is tolerated. */
    @Test
    fun `the promotion batch tolerates an unknown member inside a lake reference row`() {
        every { receiveService.apply(any(), any()) } returns PromotionWire.Applied("w", "s", 0, 0)

        val body = """{$PUSH_HEAD,"lake_references":[${lakeRow(""""version":3,"from_the_future":1,""")}]}"""
        val result = mvc.perform(post(PUSH).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn()

        result.response.status shouldBe 200
        verify(exactly = 1) { receiveService.apply(any(), any()) }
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

        /** A canonical run id: since #523 every step carries one, so the batch cases carry one too. */
        const val RUN_ID = "0b6f8a52-3c1d-4e7a-9f20-5d4c3b2a1908"

        /** The three required keys of a well-typed batch and the step's `run_id`, without the braces. */
        const val PUSH_HEAD = """"source_env":"s","key_fingerprint":"f","workspace":"w","run_id":"$RUN_ID""""

        val JSON = ObjectMapper()

        /** #792 — a lake question of workspace `w` with ONE row whose members are [row] (without the braces). */
        fun lakeRows(row: String) = """{"workspace":"w","rows":[{$row}]}"""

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
                StringCase(PUSH, "source_env", """{"source_env":%s,"key_fingerprint":"f","workspace":"w","run_id":"$RUN_ID"}"""),
                StringCase(PUSH, "key_fingerprint", """{"source_env":"s","key_fingerprint":%s,"workspace":"w","run_id":"$RUN_ID"}"""),
                StringCase(PUSH, "workspace", """{"source_env":"s","key_fingerprint":"f","workspace":%s,"run_id":"$RUN_ID"}"""),
                // Level 2: an `endpoints` entry is one JSON node, as an entry of the five arms is; a number at its `path`
                // is the step check's row 8 (`PromotionReceiveStepShapeTest`), not the binder's.
                StringCase(PUSH, "run_id", """{"source_env":"s","key_fingerprint":"f","workspace":"w","run_id":%s}"""),
                // #792 — the lake question: a cross-version wire (no unknown-key case), every declared string strict.
                StringCase(LAKE_TABLE_STATES, "workspace", """{"workspace":%s,"rows":[]}"""),
                StringCase(LAKE_TABLE_STATES, "rows[0].datasource", lakeRows(""""datasource":%s,"written":{"table":"t"}""")),
                StringCase(LAKE_TABLE_STATES, "rows[0].written.catalog", lakeRows(""""datasource":"d","written":{"catalog":%s}""")),
                StringCase(LAKE_TABLE_STATES, "rows[0].written.schema", lakeRows(""""datasource":"d","written":{"schema":%s}""")),
                StringCase(LAKE_TABLE_STATES, "rows[0].written.table", lakeRows(""""datasource":"d","written":{"table":%s}""")),
            )
    }
}
