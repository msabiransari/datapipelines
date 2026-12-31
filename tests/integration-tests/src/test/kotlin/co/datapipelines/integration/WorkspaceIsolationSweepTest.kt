package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import java.sql.DriverManager
import java.util.UUID

/**
 * **The IDOR sweep — the guard the whole RBAC design rests on** (design §3/§8.2, D-R5).
 *
 * Two workspaces are seeded with one of every entity by the sibling
 * [WorkspaceIsolationIntegrationTest]'s fixture (`acme` and `globex`, same content in each).
 * This suite then walks **every REST route the application registers** and **every MCP tool**,
 * substituting `globex`'s identifiers into every slot, as a member of `acme` — first on a
 * session, then on an API key — and asserts the answer is always the not-found one.
 *
 ## What it asserts — a DIFFERENTIAL, not a fixed status
 *
 * The first cut demanded "never 2xx, never 403, and 404 for bodyless routes", and that was
 * wrong in both directions. A handler can legitimately refuse before it reaches a repository
 * (a malformed body, an unparseable id), so a fixed status asserts request binding rather
 * than isolation. And a blanket "never 403" flagged every SUPER-ADMIN route — where a 403 is
 * returned for EVERY name, existing or not, and therefore leaks nothing at all.
 *
 * What D-R5 actually promises is narrower and testable: **the answer must not depend on
 * whether the foreign row exists.** So every route is called TWICE — once with `globex`'s
 * identifier, once with a well-formed identifier that exists nowhere — and the two answers
 * must be identical. That is the property, stated as the property:
 *
 * - **statuses differ** → an oracle. The caller can tell "someone else's" from "nobody's",
 *   which is the whole thing the rule removes;
 * - **the foreign call is 2xx** → a leak outright, whatever the control did.
 *
 * This is also what makes the assertion survive a "fix" that adds a permission check instead
 * of a workspace predicate: a 403-for-existing against a 404-for-missing is a differing pair,
 * and it fails here.
 *
 * ## Falsifying it
 * Remove the workspace predicate from ONE repository read and this suite names that route.
 * The 112 handback pastes the run: deleting `AND p.workspace_id = :workspaceId` from
 * `PipelineRepository.findById` turns `GET /api/v1/pipelines/{id}` from 404 into 200 and the
 * failure prints the path.
 *
 * ## The route list is REFLECTIVE, on purpose
 * It is read off the controllers' own `@*Mapping` annotations, so **a route added tomorrow is
 * swept without anybody remembering to add it here**. A hand-written list would guard the
 * routes somebody thought of, which is never the one that leaks.
 *
 * The reflection is deliberately PLAIN — `Class.forName` and `Method#getAnnotations`, reading
 * the annotation types by NAME. Spring's own `RequestMappingHandlerMapping` would be more
 * faithful, but it is not on this module's test compile classpath: module-structure §4.2 gives
 * `tests/integration-tests` `:modules:app` alone, and adding the MVC library would have meant
 * regenerating a STRICT dependency lock (run 004) to buy a nicety. Reading the annotations is
 * the same information from the same source; what it gives up is Spring's pattern
 * normalisation, which these routes do not use.
 */
@Suppress("LargeClass")
class WorkspaceIsolationSweepTest : SharedTwoProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext

    private val foreignPage by lazy {
        SavedPageFixture(context).seed(WorkspaceIsolationIntegrationTest.WS_GLOBEX, WorkspaceIsolationIntegrationTest.BOB)
    }

    private val absentPage by lazy { foreignPage.absent() }

    private fun privateRoutes(
        pattern: String,
        handler: String,
    ): List<Route> {
        val visible = requireNotNull(foreignPage.path(pattern))
        val foreign = WorkspaceIsolationIntegrationTest.WS_GLOBEX
        val selected = WorkspaceIsolationIntegrationTest.WS_ACME
        val wrongWorkspace = Route("GET", visible, handler, visible.replace(foreign, ABSENT_VALUES.getValue("id")))
        if ("{id}" !in pattern) return listOf(wrongWorkspace)
        val local = visible.replace(foreign, selected)
        val missing = checkNotNull(absentPage.path(pattern)).replace(foreign, selected)
        return listOf(wrongWorkspace, Route("GET", local, handler, missing))
    }

    @LocalServerPort
    private var port: Int = 0

    @Test
    fun `no REST route hands an ACME session a GLOBEX row`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)

        pagesControls()
        val leaks = sweep { spec -> spec.cookie(SESSION_COOKIE, WorkspaceIsolationIntegrationTest.acmeSession()) }

        // Joined into ONE string rather than asserted empty as a list: a collection assertion
        // prints its first element and elides the rest, and the whole point of a sweep's
        // failure is the LIST — one route tells you almost nothing about which rule broke.
        leaks.joinToString("\n") shouldBe ""
    }

    /**
     * #875: the dependency tree routes name their root in the QUERY, so [sweepableRoutes] (path variables only) never
     * reaches them. Here globex's workspace admin authors one root per family through REST (a datasource the instance's
     * super admin registers for globex alone is the datasource root); the owner must get each tree — the non-vacuity
     * half — and an ACME session asking for the same keys must get, status AND body, exactly the answer for keys that
     * exist nowhere: the family's native 404.
     */
    @Test
    fun `no dependency tree route hands an ACME session a GLOBEX root - foreign answers exactly as absent`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)
        val roots = globexTreeRoots()
        val owner = { spec: RequestSpecification -> spec.cookie(SESSION_COOKIE, WorkspaceIsolationIntegrationTest.globexSession()) }
        val acme = { spec: RequestSpecification -> spec.cookie(SESSION_COOKIE, WorkspaceIsolationIntegrationTest.acmeSession()) }

        val failures =
            DependencyTreeQueries.FAMILIES.flatMap { family ->
                val path = roots.path(family)
                val absent = DependencyTreeQueries.path(family, absentKey(family, roots.keys.getValue(family)))
                val mine = call(Route("GET", path, TREE_HANDLER), owner)
                val foreign = call(Route("GET", path, TREE_HANDLER), acme)
                val control = call(Route("GET", absent, TREE_HANDLER), acme)
                listOfNotNull(
                    "globex GET $path -> ${mine.status}, but its owner must get the tree".takeUnless { mine.status == HTTP_OK },
                    (
                        "acme GET $path -> ${foreign.status} ${foreign.fingerprint.take(LEAK_EXCERPT)}, but a NONEXISTENT " +
                            "root gives ${control.status} ${control.fingerprint.take(LEAK_EXCERPT)}"
                    ).takeUnless { foreign == control && foreign.status == HTTP_NOT_FOUND },
                )
            }

        failures.joinToString("\n") shouldBe ""
    }

    @Test
    @Suppress("LongMethod")
    fun `seeded foreign workspace Pages resources return opaque 404 across member, dual-member, unselected, and super admin postures`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)
        val foreignWs = WorkspaceIsolationIntegrationTest.WS_GLOBEX
        val selectedWs = WorkspaceIsolationIntegrationTest.WS_ACME
        val foreignSiteId = UUID.randomUUID()
        val foreignGrantId = UUID.randomUUID()
        val foreignShapeId = UUID.randomUUID()
        val foreignPageId = foreignPage.address.id
        val dualUserId = UUID.randomUUID()
        val dualEmail = "dual-member-${dualUserId.toString().take(8)}@iso1354.test"
        val superUserId = UUID.randomUUID()
        val superEmail = "super-acme-${superUserId.toString().take(8)}@iso1354.test"
        val pg = SharedE2e.postgres
        try {
            seedForeignPagesFixtures(
                pg = pg,
                selectedWs = selectedWs,
                foreignWs = foreignWs,
                foreignSiteId = foreignSiteId,
                foreignGrantId = foreignGrantId,
                foreignShapeId = foreignShapeId,
                dualUserId = dualUserId,
                dualEmail = dualEmail,
                superUserId = superUserId,
                superEmail = superEmail,
            )
            val dualAcmeJwt =
                E2eSession.jwt(
                    SharedApp.jwtSecret,
                    dualUserId.toString(),
                    dualEmail,
                    workspace = "acme",
                    seedAuthenticator = false,
                )
            val unselectedJwt =
                E2eSession.jwt(
                    SharedApp.jwtSecret,
                    dualUserId.toString(),
                    dualEmail,
                    workspace = null,
                    seedAuthenticator = false,
                )
            val acmeSuperJwt =
                E2eSession.jwt(
                    SharedApp.jwtSecret,
                    superUserId.toString(),
                    superEmail,
                    workspace = "acme",
                    seedAuthenticator = false,
                )

            // 1. Foreign {workspaceId} or unselected session -> pre-handler opaque 404 workspace.not_found (including super admin!).
            val foreignWsRoutes =
                listOf(
                    "GET" to "/api/system/v1/workspaces/$foreignWs/pages",
                    "GET" to "/api/system/v1/workspaces/$foreignWs/shapes/$foreignShapeId",
                    "GET" to "/api/system/v1/workspaces/$foreignWs/sites/$foreignSiteId",
                    "GET" to "/pages-admin/$foreignWs/pages/$foreignPageId",
                    "GET" to "/pages-admin/$foreignWs/sites/$foreignSiteId",
                    "PUT" to "/api/system/v1/workspaces/$foreignWs/sites/$foreignSiteId/grants/$foreignGrantId",
                )
            for ((label, jwt) in listOf(
                "member-of-A" to WorkspaceIsolationIntegrationTest.acmeSession(),
                "dual-member-A-selected" to dualAcmeJwt,
                "unselected" to unselectedJwt,
                "super-admin-A-selected" to acmeSuperJwt,
            )) {
                for ((method, path) in foreignWsRoutes) {
                    val resp = call(Route(method, path, "PagesIsolation[$label]")) { s -> s.cookie(SESSION_COOKIE, jwt) }
                    withClue("$label $method $path") {
                        resp.status shouldBe HTTP_NOT_FOUND
                        if (path.startsWith("/api/")) resp.fingerprint shouldContain "workspace.not_found"
                    }
                }
            }

            // 2. Matched selected {workspaceId} (WS_ACME) with seeded foreign child IDs ->
            // domain opaque 404 identical to absent UUIDs, 0 mutations!
            val absentUuid = "0d0e0000-0000-0000-0000-0000000000aa"
            val childPairs =
                listOf(
                    Triple(
                        "GET",
                        "/api/system/v1/workspaces/$selectedWs/pages/$foreignPageId",
                        "/api/system/v1/workspaces/$selectedWs/pages/$absentUuid",
                    ),
                    Triple(
                        "GET",
                        "/api/system/v1/workspaces/$selectedWs/shapes/$foreignShapeId",
                        "/api/system/v1/workspaces/$selectedWs/shapes/$absentUuid",
                    ),
                    Triple(
                        "GET",
                        "/api/system/v1/workspaces/$selectedWs/sites/$foreignSiteId",
                        "/api/system/v1/workspaces/$selectedWs/sites/$absentUuid",
                    ),
                    Triple("GET", "/pages-admin/$selectedWs/pages/$foreignPageId", "/pages-admin/$selectedWs/pages/$absentUuid"),
                    Triple("GET", "/pages-admin/$selectedWs/shapes/$foreignShapeId", "/pages-admin/$selectedWs/shapes/$absentUuid"),
                    Triple("GET", "/pages-admin/$selectedWs/sites/$foreignSiteId", "/pages-admin/$selectedWs/sites/$absentUuid"),
                )
            for ((method, foreignPath, absentPath) in childPairs) {
                val fResp = call(Route(method, foreignPath, "PagesChild")) { s -> s.cookie(SESSION_COOKIE, dualAcmeJwt) }
                val aResp = call(Route(method, absentPath, "PagesChild")) { s -> s.cookie(SESSION_COOKIE, dualAcmeJwt) }
                withClue("$method $foreignPath vs $absentPath") {
                    fResp.status shouldBe HTTP_NOT_FOUND
                    aResp.status shouldBe HTTP_NOT_FOUND
                }
            }

            assertSiteRevisionUnchanged(pg, foreignSiteId, 1L)
        } finally {
            cleanupForeignPagesSeed(pg, foreignSiteId, foreignShapeId)
        }
    }

    @Test
    fun `every Pages operator route with a child identifier answers a foreign object exactly as an absent one`() {
        PagesIsolationSweep.run(SharedE2e.postgres, walkMappings())
    }

    @Suppress("LongParameterList")
    private fun seedForeignPagesFixtures(
        pg: org.testcontainers.postgresql.PostgreSQLContainer,
        selectedWs: String,
        foreignWs: String,
        foreignSiteId: UUID,
        foreignGrantId: UUID,
        foreignShapeId: UUID,
        dualUserId: UUID,
        dualEmail: String,
        superUserId: UUID,
        superEmail: String,
    ) {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) " +
                        "VALUES ('$foreignShapeId', '$foreignWs', 'GlobexShape1354', NULL, 1, 2) ON CONFLICT (id) DO NOTHING",
                )
                st.execute(
                    "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                        "pins_json, requirements_json, created_by, released_at, released_by) " +
                        """VALUES ('$foreignWs', '$foreignShapeId', 1, 'RELEASED', 1, """ +
                        """'{"name":"GlobexShape1354","fields":[{"id":"q","label":"Q","type":"STRING","nullable":false}],""" +
                        """"projections":{"public":["q"],"editor":["q"]}}'::jsonb, '${"a".repeat(64)}', """ +
                        """'[]'::jsonb, '[]'::jsonb, '${WorkspaceIsolationIntegrationTest.BOB}', now(), """ +
                        """'${WorkspaceIsolationIntegrationTest.BOB}') ON CONFLICT DO NOTHING""",
                )
                st.execute("UPDATE shapes SET current_version = 1 WHERE workspace_id = '$foreignWs' AND id = '$foreignShapeId'")
                st.execute(
                    "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                        "VALUES ('$foreignSiteId', '$foreignWs', 'globex-site-1354', false, 1, '{}'::jsonb, '{}'::jsonb) " +
                        "ON CONFLICT (id) DO NOTHING",
                )
                st.execute(
                    "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, shape_id, shape_version, " +
                        "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                        "VALUES ('$foreignWs', '$foreignSiteId', '$foreignGrantId', '[]'::jsonb, '$foreignShapeId', 1, " +
                        """'["q"]'::jsonb, NULL, '{}'::jsonb, 'public', true, 1) ON CONFLICT DO NOTHING""",
                )
                seedDualAndSuperUsers(
                    conn = conn,
                    dualUserId = dualUserId,
                    dualEmail = dualEmail,
                    superUserId = superUserId,
                    superEmail = superEmail,
                )
                st.execute(
                    "INSERT INTO workspace_members(workspace_id, user_id, role) " +
                        "VALUES ('$selectedWs', '$dualUserId', 'workspace_admin')",
                )
                st.execute(
                    "INSERT INTO workspace_members(workspace_id, user_id, role) " +
                        "VALUES ('$foreignWs', '$dualUserId', 'workspace_admin')",
                )
            }
        }
        E2eSession.seedAuthenticator(pg.jdbcUrl, pg.username, pg.password, dualUserId.toString(), epoch = 1)
        E2eSession.seedAuthenticator(pg.jdbcUrl, pg.username, pg.password, superUserId.toString(), epoch = 1)
    }

    private fun seedDualAndSuperUsers(
        conn: java.sql.Connection,
        dualUserId: UUID,
        dualEmail: String,
        superUserId: UUID,
        superEmail: String,
    ) {
        SharedE2e.insertHumanUser(
            connection = conn,
            id = dualUserId,
            email = dualEmail,
            displayName = "Dual Member",
            provider = "test",
            providerSubject = dualEmail,
            isActive = true,
            isAdmin = false,
        )
        SharedE2e.insertHumanUser(
            connection = conn,
            id = superUserId,
            email = superEmail,
            displayName = "Acme Super",
            provider = "test",
            providerSubject = superEmail,
            isActive = true,
            isAdmin = true,
        )
    }

    private fun assertSiteRevisionUnchanged(
        pg: org.testcontainers.postgresql.PostgreSQLContainer,
        siteId: UUID,
        expected: Long,
    ) {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT revision FROM sites WHERE id = '$siteId'").use { rs ->
                    rs.next() shouldBe true
                    rs.getLong(1) shouldBe expected
                }
            }
        }
    }

    private fun cleanupForeignPagesSeed(
        pg: org.testcontainers.postgresql.PostgreSQLContainer,
        foreignSiteId: UUID,
        foreignShapeId: UUID,
    ) {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("DELETE FROM site_exposure_grants WHERE site_id = '$foreignSiteId'")
                st.execute("DELETE FROM sites WHERE id = '$foreignSiteId'")
                st.execute("UPDATE shapes SET current_version = NULL WHERE id = '$foreignShapeId'")
                st.execute("DELETE FROM shape_versions WHERE object_id = '$foreignShapeId'")
                st.execute("DELETE FROM shapes WHERE id = '$foreignShapeId'")
            }
        }
    }

    @Test
    fun `no REST route answers an ACME MCP key at all - each refuses it by kind before any row is read`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)
        // #215 B2 (owner ruling 2026-09-24): the MCP key reaches /mcp and nothing else, so the
        // key-shaped REST sweep states the stronger fact — not "no foreign row leaks" but
        // "no route is reached": every one refuses the key by KIND.
        val reached =
            sweepableRoutes().mapNotNull { route ->
                val answer = call(route) { spec -> spec.header(API_KEY_HEADER, WorkspaceIsolationIntegrationTest.acmeKey()) }
                if (answer.status == HTTP_FORBIDDEN && answer.fingerprint.contains(USER_KEY_OFF_SURFACE)) {
                    null
                } else {
                    "${route.method} ${route.path} (${route.handler}) -> ${answer.status} ${answer.fingerprint.take(LEAK_EXCERPT)}"
                }
            }

        reached.joinToString("\n") shouldBe ""
    }

    @Test
    fun `no MCP tool hands an ACME key a GLOBEX row`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)

        val leaks =
            MCP_TOOL_ARGUMENTS.mapNotNull { (tool, args) ->
                val body =
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$args}}"""
                val response =
                    given()
                        .port(port)
                        .header(API_KEY_HEADER, WorkspaceIsolationIntegrationTest.acmeKey())
                        .contentType(ContentType.JSON)
                        .accept("application/json, text/event-stream")
                        .body(body)
                        .`when`()
                        .post("/mcp")
                        .then()
                        .extract()
                        .asString()
                // The MCP envelope is 200-with-an-error-payload by protocol, so the leak shape
                // is different: a tool that ANSWERED with globex content is the failure, and a
                // not-found envelope is the pass. `isError` or a not_found code is what a
                // refusal looks like; a payload naming the foreign row is what a leak does.
                val refused = response.contains("not_found") || response.contains("\"isError\":true")
                if (refused) null else "$tool -> $response".take(LEAK_EXCERPT)
            }

        leaks.joinToString("\n") shouldBe ""
    }

    /**
     * D-S1 and D-R5 together: a DATASOURCE fact is visible where its datasource is, and what is not visible answers as
     * an id that exists nowhere. The acme key is a workspace admin's — it holds every permission the retire asks, and
     * only the datasource is not its to see. Three retires: globex's WORKSPACE fact (a), globex's DATASOURCE fact on
     * `globex-only-db` (b), and an id that exists nowhere (c), the control. (a) and (b) must each be (c)'s answer, whole,
     * with only the echoed id replaced, and must leave the row and the audit trail untouched.
     */
    @Test
    fun `semantics_retire reaches a DATASOURCE fact only where its datasource is visible - foreign answers exactly as absent`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)
        val workspaceFact = WorkspaceIsolationIntegrationTest.FACT_GLOBEX
        val datasourceFact = WorkspaceIsolationIntegrationTest.FACT_GLOBEX_DATASOURCE

        val control = retireOverMcp(ABSENT_FACT)
        val answers = mapOf(workspaceFact to retireOverMcp(workspaceFact), datasourceFact to retireOverMcp(datasourceFact))

        val controlError = control.errorObject()
        // Control first; then every case's checks COLLECTED, so a red names each failing case and a green one stays visible.
        assertAll(
            { controlError?.path("code")?.asText() shouldBe "semantics.not_found" },
            { controlError?.path("message")?.asText().orEmpty() shouldContain ABSENT_FACT },
            { controlError?.path("details")?.path("fact_id")?.asText() shouldBe ABSENT_FACT },
        )
        val checks = mutableListOf<() -> Unit>()
        (answers + (ABSENT_FACT to control)).forEach { (id, answer) -> checks.add { answer.assertSingleErrorBlock(id) } }
        answers.forEach { (id, answer) ->
            checks.add {
                withClue("semantics_retire $id must answer exactly as an id that exists nowhere") {
                    answer.decodedText() shouldBe control.decodedText()?.withEchoedId(ABSENT_FACT, id)
                }
            }
            checks.add {
                withClue("semantics_retire $id must leave the fact and the audit trail as they were") {
                    factStateAndRetireAudits(id) shouldBe Triple("asserted", null, 0)
                }
            }
        }
        assertAll(*checks.toTypedArray())
    }

    /**
     * D-S1 as of the call: a DATASOURCE fact is retired only where its datasource is visible WHEN the retire runs. The
     * acme key first lists the facts of an acme datasource (the control that the grant is live — and the read that leaves
     * this instance a warm visibility entry for it); the grant is then withdrawn with the grant writer's own statement,
     * which touches no registry entry. The retire of that datasource's fact must then answer exactly as an id that exists
     * nowhere, whole, with only the echoed id replaced, and leave the row and the audit trail untouched.
     */
    @Test
    fun `semantics_retire asks whether the datasource is visible as of the call - a grant withdrawn a moment ago counts`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)
        WorkspaceIsolationIntegrationTest.seedAcmeThenWithdrawnDatasource()
        val fact = WorkspaceIsolationIntegrationTest.FACT_ACME_THEN_WITHDRAWN

        val listed = toolOverMcp("semantics_list", """{"datasource":"${WorkspaceIsolationIntegrationTest.ACME_THEN_WITHDRAWN_DB}"}""")
        withClue("the grant is live before it is withdrawn -> ${listed.result}") {
            assertAll(
                { listed.result.path("isError").asBoolean() shouldBe false },
                {
                    listed
                        .decodedText()
                        ?.path("facts")
                        ?.map { it.path("id").asText() }
                        .orEmpty() shouldContain fact
                },
            )
        }
        WorkspaceIsolationIntegrationTest.withdrawAcmeGrant() shouldBe 1

        val control = retireOverMcp(ABSENT_FACT)
        val answer = retireOverMcp(fact)

        val controlError = control.errorObject()
        assertAll(
            { controlError?.path("code")?.asText() shouldBe "semantics.not_found" },
            { controlError?.path("message")?.asText().orEmpty() shouldContain ABSENT_FACT },
            { controlError?.path("details")?.path("fact_id")?.asText() shouldBe ABSENT_FACT },
        )
        assertAll(
            { control.assertSingleErrorBlock(ABSENT_FACT) },
            { answer.assertSingleErrorBlock(fact) },
            {
                withClue("semantics_retire $fact must answer exactly as an id that exists nowhere") {
                    answer.decodedText() shouldBe control.decodedText()?.withEchoedId(ABSENT_FACT, fact)
                }
            },
            {
                withClue("semantics_retire $fact must leave the fact and the audit trail as they were") {
                    factStateAndRetireAudits(fact) shouldBe Triple("asserted", null, 0)
                }
            },
        )
    }

    @Test
    fun `the sweep actually walks the surface - a vacuous walk cannot pass`() {
        // Non-vacuity. Without this, a scan that stopped matching would sweep zero routes and
        // report zero leaks — the strongest possible false green, and exactly the shape
        // MISTAKES.md's "a guard that cannot go red" entry describes.
        runtimePostsReachTheirHandlers()
        val swept = sweepableRoutes()

        // Printed, not merely asserted: the handback and every future gate reader wants the
        // NUMBER, and a floor tells you only that it was not zero.
        println("event=sweep.inventory routes=${swept.size} tools=${MCP_TOOL_ARGUMENTS.size}")
        swept.size shouldBeGreaterThanOrEqual MINIMUM_SWEPT_ROUTES
        withClue("the sweep reaches the three URL families a foreign id can travel in") {
            swept.any { it.path.startsWith("/api/v1/pipelines") } shouldBe true
            swept.any { it.path.startsWith("/api/v1/datasources") } shouldBe true
            swept.any { it.path.startsWith("/partials/") } shouldBe true
            // #10 L2: the dashboards family is swept WITH a dashboard id and a refresh id — see substitute().
            swept.any { it.path == "/api/v1/dashboards/${WorkspaceIsolationIntegrationTest.DASH_GLOBEX}/runtime/config" } shouldBe true
            swept.any {
                it.path ==
                    "/api/v1/dashboards/${WorkspaceIsolationIntegrationTest.DASH_GLOBEX}" +
                    "/refreshes/${WorkspaceIsolationIntegrationTest.REFRESH_GLOBEX}"
            } shouldBe true
            // 112 merge review: the executions family (metadata, result cursor, SSE replay, cancel)
            // must be swept WITH an execution id — see substitute().
            swept.any { it.path.startsWith("/api/v1/executions/" + WorkspaceIsolationIntegrationTest.EXEC_GLOBEX) } shouldBe true
        }
        withClue("every swept route actually carries a foreign identifier") {
            val identifiers = FOREIGN_VALUES.values + WorkspaceIsolationIntegrationTest.WS_GLOBEX + foreignPage.address.id.toString()
            swept.none { route -> identifiers.none { it in route.path } } shouldBe true
        }
        MCP_TOOL_ARGUMENTS.size shouldBeGreaterThanOrEqual MINIMUM_SWEPT_TOOLS
    }

    // ------------------------------------------------------------------ the walk

    /** One route, with `globex`'s identifiers already substituted into its pattern. */
    private data class Route(
        val method: String,
        val path: String,
        val handler: String,
        /** The same route with identifiers that exist NOWHERE — the differential's control. */
        val controlPath: String = path,
    )

    /** One `semantics_retire` of [factId] as the acme MCP key. */
    private fun retireOverMcp(factId: String): McpToolAnswer = toolOverMcp("semantics_retire", """{"id":"$factId","reason":"isolation"}""")

    /**
     * One `tools/call` of [tool] with the JSON object [arguments] as the acme MCP key; a 429 is the limiter, waited out
     * once as [call] does.
     */
    private fun toolOverMcp(
        tool: String,
        arguments: String,
    ): McpToolAnswer {
        val body =
            """{"jsonrpc":"2.0","id":1,"method":"tools/call",""" +
                """"params":{"name":"$tool","arguments":$arguments}}"""
        val post = {
            given()
                .port(port)
                .header(API_KEY_HEADER, WorkspaceIsolationIntegrationTest.acmeKey())
                .contentType(ContentType.JSON)
                .accept("application/json, text/event-stream")
                .body(body)
                .`when`()
                .post("/mcp")
                .then()
                .extract()
        }
        val first = post()
        val response =
            if (first.statusCode() == RATE_LIMITED) {
                Thread.sleep(RATE_LIMIT_WINDOW_MS)
                post()
            } else {
                first
            }
        return McpToolAnswer(MAPPER.readTree(response.asString()).path("result"))
    }

    /** The fact's `trust` and `retired_at`, and how many `semantics.retired` audit rows name it — read from the database. */
    private fun factStateAndRetireAudits(factId: String): Triple<String?, java.sql.Timestamp?, Int> {
        val postgres = SharedE2e.postgres
        return DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            val (trust, retiredAt) = factState(connection, factId)
            Triple(trust, retiredAt, retireAudits(connection, factId))
        }
    }

    private fun factState(
        connection: java.sql.Connection,
        factId: String,
    ): Pair<String?, java.sql.Timestamp?> =
        connection.prepareStatement("SELECT trust, retired_at FROM learned_facts WHERE id = ?::uuid").use { ps ->
            ps.setString(1, factId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) to rs.getTimestamp(2) else null to null }
        }

    private fun retireAudits(
        connection: java.sql.Connection,
        factId: String,
    ): Int =
        connection
            .prepareStatement("SELECT count(*) FROM audit_log WHERE event = 'semantics.retired' AND details_json->>'fact_id' = ?")
            .use { ps ->
                ps.setString(1, factId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else -1 }
            }

    /**
     * Every route this sweep can drive, with foreign identifiers substituted.
     *
     * Skipped, each for a reason that is about the ROUTE rather than about convenience:
     * - **public routes**: they carry no principal and no workspace, so there is nothing for a
     *   foreign id to reach;
     * - **patterns whose variables the substitution table does not name**: substituting a
     *   made-up value would assert nothing about isolation. An unnameable variable is a route
     *   worth adding to the table rather than hiding;
     * - **patterns with NO path variable at all.** This one is the important exclusion, and
     *   the first run of this suite is why it exists: without it the walk swept
     *   `GET /api/v1/auth/api-keys` — a listing of the caller's OWN keys — and called its 200
     *   a leak. A route with no caller-supplied id cannot carry a foreign one, so it is not
     *   what this suite is about; "no listing of A's contains a B row" is asserted directly by
     *   [WorkspaceIsolationIntegrationTest]. Sweeping them also made the suite MUTATING
     *   against a shared world (it fired every bodyless POST and DELETE), which is a second
     *   reason the exclusion is structural rather than cosmetic.
     */
    private fun sweepableRoutes(): List<Route> =
        walkMappings()
            .flatMap { (patterns, methods, handler) ->
                patterns.flatMap { pattern ->
                    methods.map { method -> Triple(method, pattern, handler) }
                }
            }.filterNot { (_, pattern, _) -> isPublic(pattern) }
            .flatMap { (method, pattern, handler) ->
                if (method == "GET" && foreignPage.path(pattern) != null) return@flatMap privateRoutes(pattern, handler)
                val foreign = substitute(pattern, FOREIGN_VALUES) ?: return@flatMap emptyList()
                val absent = substitute(pattern, ABSENT_VALUES) ?: return@flatMap emptyList()
                listOf(Route(method, foreign, handler, absent))
            }.distinct()

    private fun pagesControls() {
        val admitted = { spec: RequestSpecification -> spec.cookie(SESSION_COOKIE, WorkspaceIsolationIntegrationTest.globexSession()) }
        val outsider = { spec: RequestSpecification -> spec.cookie(SESSION_COOKIE, WorkspaceIsolationIntegrationTest.acmeSession()) }
        val probes = sweepableRoutes().filter { it.path.startsWith(foreignPage.root) || it.path.startsWith(foreignPage.tree) }
        probes.size shouldBe 5
        val scoped = sweepableRoutes().filter { it.path.startsWith("/pages-admin/${WorkspaceIsolationIntegrationTest.WS_ACME}/pages/") }
        scoped.size shouldBe 2
        scoped.forEach { route ->
            val hidden = call(route, outsider)
            val absent = call(route.copy(path = route.controlPath), outsider)
            hidden.status shouldBe HTTP_NOT_FOUND
            absent.status shouldBe HTTP_NOT_FOUND
        }
        probes.forEach { route ->
            withClue(route.path) {
                call(route, admitted).status shouldBe HTTP_OK
                call(route, outsider).status shouldBe HTTP_NOT_FOUND
                call(route.copy(path = route.controlPath), outsider).status shouldBe HTTP_NOT_FOUND
            }
        }
    }

    /** The leaking routes: `method path handler -> foreign vs control`, empty when D-R5 holds. */
    private fun sweep(authenticate: (RequestSpecification) -> RequestSpecification): List<String> =
        sweepableRoutes().mapNotNull { route ->
            // The differential: the SAME route with identifiers that exist nowhere. Equal
            // answers mean the caller cannot tell "someone else's" from "nobody's", which is
            // exactly what D-R5 promises; different answers are the oracle.
            val foreign = call(route, authenticate)
            val control = call(route.copy(path = route.controlPath), authenticate)
            when {
                foreign.status != control.status -> {
                    "${route.method} ${route.path} (${route.handler}) -> ${foreign.status}, " +
                        "but a NONEXISTENT id gives ${control.status}"
                }

                // A 2xx with a DIFFERENT body is the leak itself: the page rendered something
                // the foreign row supplied. A 2xx with the SAME body is a screen that draws its
                // own empty state, which tells the caller nothing — and demanding 404 there
                // would be asserting a UI convention, not the isolation rule.
                foreign.status in SUCCESS_RANGE && foreign.fingerprint != control.fingerprint -> {
                    "${route.method} ${route.path} (${route.handler}) -> ${foreign.status} " +
                        "RENDERED FOREIGN CONTENT (its body differs from the nonexistent-id control)"
                }

                else -> {
                    null
                }
            }
        }

    /** #875: globex's dependency roots, authored once through REST by its workspace admin. */
    private fun globexTreeRoots(): DependencyTreeQueries.Roots =
        globexRoots ?: DependencyTreeQueries
            .seed(
                port,
                WorkspaceIsolationIntegrationTest.globexSession(),
                WorkspaceIsolationIntegrationTest.WS_GLOBEX,
                prefix = "test/tree875/globex",
                datasource = GLOBEX_DATASOURCE,
                registrar = WorkspaceIsolationIntegrationTest.globexSuperAdminSession(),
            ).also { globexRoots = it }

    /** A well-formed key of [family] that exists in no workspace: the globex key with its own name swapped out. */
    private fun absentKey(
        family: String,
        globexKey: String,
    ): String = if (family == "schedule") ABSENT_SCHEDULE else globexKey.replace("globex", "nowhere")

    /** One answer: its status, and a fingerprint of its body with the request's own ids removed. */
    private data class Answer(
        val status: Int,
        val fingerprint: String,
    )

    /**
     * One probe. A `429` is the per-user limiter (rest-api §12: 100 requests/second), never
     * an isolation verdict — this walk fires every route twice, back to back, on one
     * principal, and on a warm box it outruns that budget (188's gate: the incremental
     * cycle alone reported `… -> 429, but a NONEXISTENT id gives 400` on one route as a
     * leak). The one retry waits out the second the budget is counted in; a second 429 is
     * returned as-is and fails the differential, as any real refusal should.
     */
    private fun call(
        route: Route,
        authenticate: (RequestSpecification) -> RequestSpecification,
    ): Answer {
        val first = callOnce(route, authenticate)
        if (first.status != RATE_LIMITED) return first
        Thread.sleep(RATE_LIMIT_WINDOW_MS)
        return callOnce(route, authenticate)
    }

    private fun callOnce(
        route: Route,
        authenticate: (RequestSpecification) -> RequestSpecification,
    ): Answer {
        val denial = if (route.path.contains("/sample?version=")) SampleDenial(context) else null
        val after = denial?.snapshot()
        val csrf = "sweep-csrf-token"
        val spec =
            authenticate(given().port(port))
                .cookie(CSRF_COOKIE, csrf)
                .header(CSRF_HEADER, csrf)
                .contentType(ContentType.JSON)
                .body(runtimeBody(route))
        val request = spec.`when`()
        val response =
            when (route.method) {
                "GET" -> request.get(route.path)
                "POST" -> request.post(route.path)
                "PUT" -> request.put(route.path)
                "PATCH" -> request.patch(route.path)
                "DELETE" -> request.delete(route.path)
                else -> request.get(route.path)
            }.then().extract()
        val refusal =
            if (denial != null && response.statusCode() == HTTP_FORBIDDEN) {
                val actor = WorkspaceIsolationIntegrationTest.acmeKeyId()
                denial.reason(response.response(), checkNotNull(after), actor, route.path.substringBefore('?'))
            } else {
                response.asString()
            }
        return Answer(response.statusCode(), fingerprint(refusal, route.path))
    }

    private fun runtimeBody(route: Route): String =
        when {
            "/runtime/parameters" in route.path -> {
                val instanceId = UUID.randomUUID()
                """{"configuration_id":"${"0".repeat(64)}","instance_id":"$instanceId","selections":{},"intent":"bootstrap"}"""
            }

            "/runtime/visualizations" in route.path -> {
                val instanceId = UUID.randomUUID()
                val refreshId = UUID.randomUUID()
                val configurationId = "0".repeat(64)
                """{"configuration_id":"$configurationId","instance_id":"$instanceId","refresh_id":"$refreshId",""" +
                    """"parameter_revision":1,"selections":{},"scope":"all","targets":[]}"""
            }

            "/runtime/refreshes/" in route.path -> {
                """{"instance_id":"${UUID.randomUUID()}"}"""
            }

            else -> {
                "{}"
            }
        }

    /** Prove the substituted runtime requests pass binding and reach each intended route on an admitted dashboard. */
    private fun runtimePostsReachTheirHandlers() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(WorkspaceIsolationSweepTest::class.java)
        val session = WorkspaceIsolationIntegrationTest.acmeSession()
        val dashboard = WorkspaceIsolationIntegrationTest.DASH_ACME
        val config = given().port(port).cookie(SESSION_COOKIE, session).get("/api/v1/dashboards/$dashboard/runtime/config")
        config.statusCode() shouldBe 200
        val configurationId = config.jsonPath().getString("data.configuration_id")
        val csrf = "sweep-control-csrf"
        val parameterInstance = UUID.randomUUID()
        val parameters =
            given()
                .port(port)
                .cookie(SESSION_COOKIE, session)
                .cookie(CSRF_COOKIE, csrf)
                .header(CSRF_HEADER, csrf)
                .contentType(ContentType.JSON)
                .body(
                    """{"configuration_id":"$configurationId","instance_id":"$parameterInstance","selections":{},"intent":"bootstrap"}""",
                ).post("/api/v1/dashboards/$dashboard/runtime/parameters")
        withClue(parameters.asString()) { parameters.statusCode() shouldBe 200 }

        val refreshRoute =
            Route(
                "POST",
                "/api/v1/dashboards/$dashboard/runtime/visualizations",
                "dashboard runtime visualization stream",
            )
        val refreshId = UUID.randomUUID()
        val refreshInstance = UUID.randomUUID()
        val refreshBody =
            """{"configuration_id":"$configurationId","instance_id":"$refreshInstance",""" +
                """"refresh_id":"$refreshId","parameter_revision":1,"selections":{},"scope":"all","targets":[]}"""
        val refresh =
            given()
                .port(port)
                .cookie(SESSION_COOKIE, session)
                .cookie(CSRF_COOKIE, csrf)
                .header(CSRF_HEADER, csrf)
                .contentType(ContentType.JSON)
                .body(refreshBody)
                .post(refreshRoute.path)
        withClue("same-workspace refresh request must be accepted, then complete without sources") {
            refresh.statusCode() shouldBe 200
            refresh.asString() shouldContain "refresh_completed"
        }

        val abort =
            given()
                .port(port)
                .cookie(SESSION_COOKIE, session)
                .cookie(CSRF_COOKIE, csrf)
                .header(CSRF_HEADER, csrf)
                .contentType(ContentType.JSON)
                .body("""{"instance_id":"${UUID.randomUUID()}"}""")
                .post("/api/v1/dashboards/$dashboard/runtime/refreshes/${UUID.randomUUID()}/abort")
        withClue("valid abort body reaches the refresh lookup") {
            abort.statusCode() shouldBe 404
            abort.jsonPath().getString("error.code") shouldBe "dashboard.refresh.not_found"
        }
    }

    /**
     * The body, with everything that legitimately differs between the two calls removed: the
     * identifiers the request itself carried (they are echoed back on error pages and in
     * links) and correlation ids. What survives is the CONTENT — so two empty states
     * fingerprint alike, and a page that rendered a foreign row does not.
     */
    private fun fingerprint(
        body: String,
        path: String,
    ): String {
        var text = body
        (FOREIGN_VALUES.values + ABSENT_VALUES.values + path.split("/")).forEach { token ->
            if (token.length > MIN_TOKEN) text = text.replace(token, "")
        }
        return text.replace(CORRELATION_ID, "").trim()
    }

    /**
     * Substitutes `globex`'s identifiers into [pattern]'s variables, or null when a variable
     * has no foreign value to stand for.
     *
     * The table is keyed by VARIABLE NAME, not by position: `{id}` on a pipeline route and
     * `{name}` on a template route mean different things, and a positional substitution would
     * put a UUID where a name grammar is expected and prove only that the grammar rejects it.
     */
    private fun substitute(
        pattern: String,
        values: Map<String, String>,
    ): String? {
        val variables = VARIABLE_PATTERN.findAll(pattern).toList()
        // No variable = no caller-supplied id = nothing this suite can be about (see the KDoc).
        if (variables.isEmpty()) return null
        var path = pattern
        // 112 merge review: execution routes name their variable `id` too (`/api/v1/executions/{id}`,
        // `/executions/{id}`, `/partials/executions/{id}/…`), so a pipeline id substituted there
        // resolved to "no such execution" in EVERY workspace and the differential could not go
        // red for the whole executions family. The path family picks the identifier.
        val executionsFamily = EXECUTION_PATH_MARKERS.any { it in pattern }
        variables.forEach { match ->
            val variable = match.groupValues[1].substringBefore(':')
            // #10 L2: a dashboard route's `{id}` is a DASHBOARD id (globex's, seeded) — not a pipeline's, which no
            // dashboard route could resolve in any workspace.
            val dashboardsFamily = "/api/v1/dashboards/" in pattern
            val key =
                when {
                    variable == "id" && executionsFamily -> "executionId"
                    variable == "id" && dashboardsFamily -> "dashboardId"
                    else -> variable
                }
            val value = values[key] ?: return null
            path = path.replace(match.value, value)
        }
        return path.takeUnless { "{" in it }
    }

    private fun isPublic(pattern: String): Boolean = pattern == "/" || PUBLIC_PREFIXES.any { pattern.startsWith(it) }

    /** `(path patterns, methods, "Class#method")` for every handler, read off its annotations. */
    private fun walkMappings(): List<Triple<Set<String>, Set<String>, String>> =
        controllerClasses().flatMap { type ->
            val classPrefixes = mappingOf(type.annotations)?.first ?: setOf("")
            type.declaredMethods.mapNotNull { method ->
                val (methodPaths, methodVerbs) = mappingOf(method.annotations) ?: return@mapNotNull null
                val patterns =
                    classPrefixes
                        .flatMap { prefix -> methodPaths.map { path -> join(prefix, path) } }
                        .toSet()
                Triple(patterns, methodVerbs, "${type.simpleName}#${method.name}")
            }
        }

    /**
     * The paths and HTTP verbs one `@*Mapping` annotation declares, or null when there is none.
     *
     * Matched by the annotation's SIMPLE NAME rather than by type, because the types are not on
     * this module's compile classpath (see the class KDoc). `value` and `path` are aliases in
     * Spring's own model, so both are read; a mapping that names neither is the empty path,
     * which is what `@GetMapping` on a class-prefixed handler means.
     */
    private fun mappingOf(annotations: Array<Annotation>): Pair<Set<String>, Set<String>>? {
        annotations.forEach { annotation ->
            val verbs = VERB_BY_ANNOTATION[annotation.annotationClass.simpleName] ?: return@forEach
            val paths =
                (readStrings(annotation, "value") + readStrings(annotation, "path"))
                    .ifEmpty { listOf("") }
                    .toSet()
            val declaredVerbs =
                verbs.ifEmpty {
                    // `@RequestMapping(method = [POST])` — the verb is a field, not the name.
                    readEnumNames(annotation, "method").ifEmpty { ALL_VERBS }
                }
            return paths to declaredVerbs
        }
        return null
    }

    private fun readStrings(
        annotation: Annotation,
        member: String,
    ): List<String> =
        runCatching {
            @Suppress("UNCHECKED_CAST")
            (
                annotation.annotationClass.java
                    .getMethod(member)
                    .invoke(annotation) as Array<String>
            ).toList()
        }.getOrDefault(emptyList())

    private fun readEnumNames(
        annotation: Annotation,
        member: String,
    ): Set<String> =
        runCatching {
            (
                annotation.annotationClass.java
                    .getMethod(member)
                    .invoke(annotation) as Array<*>
            ).mapNotNull { (it as? Enum<*>)?.name }
                .toSet()
        }.getOrDefault(emptySet())

    private fun join(
        prefix: String,
        path: String,
    ): String {
        val joined = (prefix.trimEnd('/') + "/" + path.trimStart('/')).trimEnd('/')
        return joined.ifEmpty { "/" }
    }

    /**
     * The application's controller classes, found by walking the packaged classes under
     * `co.datapipelines.web` on the runtime classpath. `:modules:app` puts the web jar there,
     * so this sees exactly what the running application registers.
     */
    private fun controllerClasses(): List<Class<*>> {
        val marker = Class.forName("co.datapipelines.web.api.ApiResponse")
        val jar =
            java.io.File(
                marker.protectionDomain.codeSource.location
                    .toURI(),
            )
        val names =
            if (jar.isDirectory) {
                jar
                    .walkTopDown()
                    .filter { it.extension == "class" }
                    .map {
                        it
                            .relativeTo(jar)
                            .path
                            .removeSuffix(".class")
                            .replace(java.io.File.separatorChar, '.')
                    }.toList()
            } else {
                java.util.jar.JarFile(jar).use { archive ->
                    archive
                        .entries()
                        .toList()
                        .map { it.name }
                        .filter { it.endsWith(".class") }
                        .map { it.removeSuffix(".class").replace('/', '.') }
                }
            }
        return names
            .filter { it.startsWith(BASE_PACKAGE) && "$" !in it }
            .mapNotNull { runCatching { Class.forName(it) }.getOrNull() }
            .filter { type -> type.annotations.any { it.annotationClass.simpleName in CONTROLLER_ANNOTATIONS } }
            .sortedBy { it.name }
    }

    /** One MCP `tools/call` result: the `result` member of the JSON-RPC envelope. */
    private class McpToolAnswer(
        val result: JsonNode,
    ) {
        /** The JSON the single text block carries, or null when there is not exactly one text block. */
        fun decodedText(): JsonNode? {
            val content = result.path("content")
            if (content.size() != 1 || content[0].path("type").asText() != "text") return null
            return MAPPER.readTree(content[0].path("text").asText())
        }

        fun errorObject(): JsonNode? = decodedText()?.path("error")?.takeIf { it.isObject }

        /** An error result: `isError`, exactly one text block whose WHOLE JSON is `{"error": {…}}`, a correlation id in the meta. */
        fun assertSingleErrorBlock(id: String) {
            val decoded = decodedText()
            withClue("semantics_retire $id -> $result") {
                assertAll(
                    { result.path("isError").asBoolean() shouldBe true },
                    { result.path("content").size() shouldBe 1 },
                    { decoded?.isObject shouldBe true },
                    { decoded?.fieldNames()?.asSequence()?.toList() shouldBe listOf("error") },
                    // Differs per request by design: present, never compared.
                    {
                        result
                            .path("_meta")
                            .path("correlation_id")
                            .asText()
                            .isNotBlank() shouldBe true
                    },
                )
            }
        }
    }

    /** [this] with [from] replaced by [to] in the two places a fact's not-found echoes its id: the message and `details.fact_id`. */
    private fun JsonNode.withEchoedId(
        from: String,
        to: String,
    ): JsonNode {
        val copy = deepCopy<JsonNode>()
        val error = copy.path("error") as? ObjectNode ?: return copy
        error.put("message", error.path("message").asText().replace(from, to))
        (error.path("details") as? ObjectNode)?.put("fact_id", to)
        return copy
    }

    companion object {
        private val MAPPER = ObjectMapper()

        /** A well-formed fact id that exists in no workspace — `semantics_retire`'s control. */
        private const val ABSENT_FACT = "fac00000-0000-4000-8000-0000000000ff"

        const val BASE_PACKAGE = "co.datapipelines.web"

        /**
         * What marks a class as a request handler. `@RestController` is meta-annotated
         * `@Controller`, but reflection over the CLASS sees only what is written on it, so
         * both are named.
         */
        val CONTROLLER_ANNOTATIONS = setOf("Controller", "RestController")

        val ALL_VERBS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")

        /** Spring's shorthand mappings, and the verb each one fixes. `RequestMapping` fixes none. */
        val VERB_BY_ANNOTATION: Map<String, Set<String>> =
            mapOf(
                "GetMapping" to setOf("GET"),
                "PostMapping" to setOf("POST"),
                "PutMapping" to setOf("PUT"),
                "PatchMapping" to setOf("PATCH"),
                "DeleteMapping" to setOf("DELETE"),
                "RequestMapping" to emptySet(),
            )
        const val API_KEY_HEADER = "DP-API-Key"
        const val SESSION_COOKIE = "dp_session"
        private const val TREE_HANDLER = "DependenciesController"
        private const val GLOBEX_DATASOURCE = "tree875_globex"
        private const val ABSENT_SCHEDULE = "0000875a-0000-4000-8000-000000000000"
        private var globexRoots: DependencyTreeQueries.Roots? = null
        const val CSRF_COOKIE = "dp_csrf"
        const val CSRF_HEADER = "DP-CSRF-Token"

        val SUCCESS_RANGE = 200..299
        const val HTTP_FORBIDDEN = 403
        const val USER_KEY_OFF_SURFACE = "mcp_key_off_surface"
        const val HTTP_NOT_FOUND = 404
        private const val HTTP_OK = 200
        const val LEAK_EXCERPT = 300

        /** Shorter tokens ("1", "GET") would blank out half the page and hide a real difference. */
        const val MIN_TOKEN = 6

        val CORRELATION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        /**
         * Floors, not targets. The endpoint inventory taken for the 2026-09-08 security review
         * counted 133 routes; a floor well under it and well over "the scan broke" is what makes
         * a silently-empty walk impossible.
         */
        const val MINIMUM_SWEPT_ROUTES = 25

        /** The limiter's refusal status and the window its per-second budget refills in. */
        const val RATE_LIMITED = 429
        const val RATE_LIMIT_WINDOW_MS = 1_100L
        const val MINIMUM_SWEPT_TOOLS = 12

        val VARIABLE_PATTERN = Regex("\\{([^}]+)\\}")

        // Route patterns whose `{id}` is an EXECUTION id, not a pipeline's (112 merge review).
        val EXECUTION_PATH_MARKERS: List<String> = listOf("/api/v1/executions/", "/executions/", "/partials/executions/")

        /**
         * `globex`'s identifiers, by the variable NAME a route uses for them. Every value here
         * exists in `globex` and in no other workspace, so a 200 can only mean a leak.
         */
        val FOREIGN_VALUES: Map<String, String> =
            mapOf(
                "id" to WorkspaceIsolationIntegrationTest.PIPE_GLOBEX,
                "pipelineId" to WorkspaceIsolationIntegrationTest.PIPE_GLOBEX,
                "executionId" to WorkspaceIsolationIntegrationTest.EXEC_GLOBEX,
                "dashboardId" to WorkspaceIsolationIntegrationTest.DASH_GLOBEX,
                "refresh_id" to WorkspaceIsolationIntegrationTest.REFRESH_GLOBEX,
                "name" to "globex_tpl",
                "templateName" to "globex_tpl",
                "version" to "1",
                "workspace" to "globex",
                // 113: the invitation route's email. A REAL pending invitation in globex is
                // seeded by the fixture (GLOBEX_INVITATION_EMAIL), so the differential is
                // "someone else's pending invitation" vs "no such invitation anywhere" —
                // and an acme member must be unable to tell them apart.
                "email" to WorkspaceIsolationIntegrationTest.GLOBEX_INVITATION_EMAIL,
                // `userId` is deliberately ABSENT. Users are a GLOBAL entity managed by super
                // admins (D-R8), not a workspace-scoped one, so substituting another user's id
                // into `/api/v1/auth/users/{userId}/…` is not a cross-workspace probe — it is
                // an instance verb, and a non-super-admin's 403 there is the same 403 every
                // caller gets for every id. The 404 rule is about what a WORKSPACE contains.
            )

        /**
         * Every MCP tool that takes a workspace-scoped identifier, with `globex`'s. The tools
         * that take none (`calculators_*`, the bare listings) cannot carry a foreign id and are
         * covered by the listing assertions in [WorkspaceIsolationIntegrationTest] instead.
         */
        val MCP_TOOL_ARGUMENTS: Map<String, String> =
            mapOf(
                "pipelines_get" to """{"id":"${WorkspaceIsolationIntegrationTest.PIPE_GLOBEX}"}""",
                "pipelines_execute" to """{"id":"${WorkspaceIsolationIntegrationTest.PIPE_GLOBEX}"}""",
                "pipelines_update" to """{"id":"${WorkspaceIsolationIntegrationTest.PIPE_GLOBEX}","pipeline":{}}""",
                "templates_get" to """{"name":"globex_tpl"}""",
                "templates_used_by" to """{"name":"globex_tpl"}""",
                "templates_render" to """{"name":"globex_tpl","version":1,"parameters":{}}""",
                // 7b — the script evaluator addresses a template by id, like the render it twins.
                "templates_evaluate" to """{"id":"globex_tpl","input":{"rows":[],"inputs":{}}}""",
                "templates_purge_draft" to """{"name":"globex_tpl"}""",
                "executions_get" to """{"execution_id":"${WorkspaceIsolationIntegrationTest.EXEC_GLOBEX}"}""",
                "executions_get_result" to """{"execution_id":"${WorkspaceIsolationIntegrationTest.EXEC_GLOBEX}"}""",
                "executions_cancel" to """{"execution_id":"${WorkspaceIsolationIntegrationTest.EXEC_GLOBEX}"}""",
                // #10 L2: the dashboard read tool with globex's released dashboard (its `last_refresh` is the caller's own).
                "dashboards_get" to """{"id":"${WorkspaceIsolationIntegrationTest.DASH_GLOBEX}"}""",
                "datasources_get" to """{"name":"globex-only-db"}""",
                "datasources_get_schemas" to """{"name":"globex-only-db"}""",
                "datasources_get_tables" to """{"name":"globex-only-db"}""",
                "sql_probe" to """{"datasource":"globex-only-db","sql":"SELECT 1"}""",
                "endpoints_get" to """{"path_pattern":"/globex/report"}""",
                // 118 — the learned semantic layer: two tools address a datasource (globex's),
                // one addresses a fact by id (a WORKSPACE fact of globex, seeded).
                "semantics_list" to """{"datasource":"globex-only-db"}""",
                "semantics_record" to
                    """{"scope":"DATASOURCE","datasource":"globex-only-db","kind":"unit",""" +
                    """"fact":"amount is in cents, never dollars","refs":[{"table":"orders","column":"amount"}]}""",
                "semantics_retire" to """{"id":"${WorkspaceIsolationIntegrationTest.FACT_GLOBEX}","reason":"swept"}""",
            )

        /**
         * Well-formed identifiers that exist NOWHERE — the differential's control. Same SHAPE
         * as the foreign ones (a UUID where a UUID goes, a legal name where a name goes), so
         * what differs between the two calls is existence and nothing else: a control that
         * failed request binding would make every route look like an oracle.
         */
        val ABSENT_VALUES: Map<String, String> =
            mapOf(
                "id" to "0d0e0000-0000-0000-0000-0000000000ff",
                "pipelineId" to "0d0e0000-0000-0000-0000-0000000000ff",
                "executionId" to "0d0e0000-0000-0000-0000-0000000000fe",
                "dashboardId" to "0d0e0000-0000-0000-0000-0000000000fd",
                "refresh_id" to "0d0e0000-0000-0000-0000-0000000000fc",
                "name" to "nobody_owns_this",
                "templateName" to "nobody_owns_this",
                "version" to "1",
                "workspace" to "no-such-workspace",
                "email" to "nobody@nowhere.test",
            )

        /**
         * The route families that carry no principal and no workspace, so a foreign id has
         * nothing to reach through them: the marketing site, the packaged docs, the login
         * surface, static assets and the probes.
         *
         * Written here as PREFIXES rather than read from `auth`'s `PublicPaths`, because
         * module-structure §4.2 gives this suite `:modules:app` and nothing else. The
         * approximation is deliberately BROAD — over-excluding shrinks the sweep, which the
         * non-vacuity floor and the three-family assertion above are what catch.
         */
        val PUBLIC_PREFIXES =
            listOf("/login", "/oauth2", "/docs", "/skill", "/site", "/compare", "/assets", "/actuator", "/health", "/error", "/sitemap")
    }
}
