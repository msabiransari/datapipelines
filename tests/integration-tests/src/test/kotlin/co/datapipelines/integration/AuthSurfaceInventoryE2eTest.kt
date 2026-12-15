package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * Independent runtime and source observations, compared with the reviewed base in the contract module.
 * EntryInventoryE2eTest's packaged-process check owns the listening-port and actuator observations.
 */
class AuthSurfaceInventoryE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext

    @LocalServerPort
    private var port: Int = 0

    private val baseline by lazy {
        requireNotNull(javaClass.getResourceAsStream("/auth-contracts/v1/system-baseline.json")).use(MAPPER::readTree)
    }

    @Test
    fun `the current System inventory is equal in both directions and has no Business mappings`() {
        val handlerRows = AuthRuntimeInventory.handlers(context)
        val registered = AuthRuntimeInventory.entries(context) + handlerRows + AuthRuntimeInventory.keys(context)
        val observed = registered + AuthSurfaceSourceInventory.discover(repoRoot()) + toolRows()
        val expected = baseline.path("rows").map(::baselineRow)
        compareInventory(expected, observed)
        assertTrue(handlerRows.none { row -> BUSINESS_ROUTE_PREFIXES.any { it in row.id } }, "Business registrations appeared")
        assertTrue(expected.none { it.id.startsWith("business|") }, "Business grants appeared in the System baseline")
    }

    @Test
    fun `workspace and key role grants match the literal System matrix`() {
        val baselinePermissions = baseline.path("permissions")
        val documented = RoleMatrixDocE2e.permissionRows(RoleMatrixDocE2e.read())
        val runtime = AuthRuntimeInventory.permissions()
        assertEquals(baselinePermissions.properties().map { it.key }.toSet(), runtime.keys, "permission IDs")
        assertEquals(runtime.keys, documented.keys, "auth.md permission IDs")
        for ((permission, grants) in runtime) {
            val row = baselinePermissions.path(permission)
            val expected =
                (row.path("member_roles").properties() + row.path("key_roles").properties()).associate { (role, cell) ->
                    role to (cell.asText() in ALLOWED_CELLS)
                }
            assertEquals(expected, grants, permission)
            assertEquals(expected, documented.getValue(permission).byRole, permission)
        }
    }

    @Test
    fun `a missing expected row is detected by ID in every family`() {
        val all = baseline.path("rows").map(::baselineRow)
        for ((family, rows) in all.groupBy(SurfaceRow::family)) {
            val removed = rows.first()
            assertEquals(listOf("extra ${removed.id}"), differences(all - removed, all), family)
            assertEquals(listOf("missing ${removed.id}"), differences(all, all - removed), family)
        }
    }

    private fun toolRows(): List<SurfaceRow> {
        val fixture = issueMcpKey()
        return try {
            val response =
                given()
                    .port(port)
                    .header("DP-API-Key", fixture.key)
                    .contentType(ContentType.JSON)
                    .accept("application/json, text/event-stream")
                    .body("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
                    .post("/mcp")
            assertEquals(200, response.statusCode(), "tools/list response")
            val body = response.asString()
            val json = MAPPER.readTree(body.substringAfter("data:").trim())
            AuthRuntimeInventory.tools(json.path("result").path("tools").map { it.path("name").asText() })
        } finally {
            fixture
                .sessionRequest()
                .delete("/api/v1/auth/api-keys/${fixture.id}")
                .then()
                .statusCode(204)
        }
    }

    private fun issueMcpKey(): FixtureKey {
        val name = "inventory-${UUID.randomUUID()}"
        val email = "$name@inventory.test"
        val userService = AuthRuntimeInventory.bean(context, "UserService")
        val operator =
            userService.javaClass
                .getMethod("createLocalAccount", String::class.java, String::class.java)
                .invoke(userService, email, "Inventory reviewer")
        val id = operator.javaClass.getMethod("getId").invoke(operator) as UUID
        val users = AuthRuntimeInventory.bean(context, "UserRepository")
        val granted = users.javaClass.getMethod("grantAdmin", UUID::class.java).invoke(users, id)
        assertEquals(true, granted, "fixture administrator")
        val session = E2eSession.jwt(SharedApp.jwtSecret, id.toString(), email, workspace = "demo")
        val request = FixtureKey(port, session, "", "").sessionRequest()
        val expires = Instant.now().plusSeconds(600).toString()
        val body = mapOf("name" to name, "kind" to "mcp", "role" to "workspace_admin", "expires_at" to expires)
        val minted = request.contentType(ContentType.JSON).body(MAPPER.writeValueAsString(body)).post("/api/v1/auth/api-keys")
        assertEquals(201, minted.statusCode(), "create inventory MCP fixture")
        val data = MAPPER.readTree(minted.asString()).path("data")
        return FixtureKey(port, session, data.path("id").asText(), data.path("key").asText())
    }

    private fun baselineRow(node: JsonNode) =
        SurfaceRow(
            node.path("family").asText(),
            node.path("id").asText(),
            node.path("permission").takeUnless(JsonNode::isNull)?.asText(),
            node.path("access").asText().takeIf { node.path("family").asText() == "tool" },
        )

    private fun compareInventory(
        expected: List<SurfaceRow>,
        observed: List<SurfaceRow>,
    ) {
        val counts = observed.groupingBy(SurfaceRow::family).eachCount()
        val expectedCounts = expected.groupingBy(SurfaceRow::family).eachCount()
        println("event=auth.surface.inventory ${counts.toSortedMap()}")
        assertEquals(emptyList<String>(), differences(expected, observed), "System inventory")
        assertEquals(expectedCounts, counts)
        for ((family, minimum) in FLOORS) {
            assertTrue(counts.getOrDefault(family, 0) >= minimum, "$family needs at least $minimum observations")
        }
    }

    private fun differences(
        expected: List<SurfaceRow>,
        observed: List<SurfaceRow>,
    ): List<String> {
        val baselineById = expected.associateBy(SurfaceRow::id)
        val observedById = observed.associateBy(SurfaceRow::id)
        return buildList {
            (baselineById.keys - observedById.keys).sorted().forEach { add("missing $it") }
            (observedById.keys - baselineById.keys).sorted().forEach { add("extra $it") }
            (observedById.keys intersect baselineById.keys).sorted().forEach {
                if (baselineById.getValue(it) != observedById.getValue(it)) {
                    add("changed $it: expected ${baselineById.getValue(it)}, observed ${observedById.getValue(it)}")
                }
            }
        }
    }

    private fun repoRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("docs/auth.md")) }

    private class FixtureKey(
        private val port: Int,
        private val session: String,
        val id: String,
        val key: String,
    ) {
        fun sessionRequest() =
            given()
                .port(port)
                .cookie(E2eSession.COOKIE, session)
                .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
    }

    private companion object {
        val MAPPER = ObjectMapper()
        val ALLOWED_CELLS = setOf("✓", "own", "all", "lens", "bound")
        val BUSINESS_ROUTE_PREFIXES = setOf("/api/business/v1", "/internal/business/", "/oauth2/business/", "/.well-known/business-jwks")
        val FLOORS =
            mapOf(
                "handler" to 441,
                "public-boundary" to 54,
                "tool" to 63,
                "ui" to 109,
                "key" to 4,
                "promotion-config" to 4,
                "servlet" to 2,
                "filter" to 13,
                "security-chain" to 21,
                "handler-mapping" to 7,
                "scheduled" to 6,
                "scheduler-task" to 4,
                "stream" to 4,
                "internal" to 11,
                "pre-role" to 12,
                "port" to 2,
                "actuator" to 2,
            )
    }
}
