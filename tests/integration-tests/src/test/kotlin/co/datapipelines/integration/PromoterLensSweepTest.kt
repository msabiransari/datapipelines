package co.datapipelines.integration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.DatapipelinesApplication
import co.datapipelines.logcapture.SnapshotListAppender
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.ExtractableResponse
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.AntPathMatcher
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * **The promoter lens sweep — gate 5 of the roles design (§4; 178).**
 *
 * A promoter sees ONLY released pipelines and templates newer than the higher environment's
 * inventory entry (versioning §10.2's rule, everywhere — §3.1). This suite boots the sender
 * against a STUB higher environment (`/api/v1/promotion/inventory` on a loopback port, every
 * request logged), seeds one of each kind the rule distinguishes — draft-only, released and
 * already on the target at the same hash, released but behind the target, released and newer,
 * released and absent there — for pipelines AND templates, plus an endpoint on a hidden and on
 * a visible pipeline, and then walks, as the promoter on a session and on a key:
 *
 * 1. **the differential** ([WorkspaceIsolationSweepTest]'s shape): every GET route the promoter
 *    reaches is called with a HIDDEN identifier and with one that exists nowhere, and the two
 *    answers must be identical — status and fingerprint. A hidden object is an absent object;
 * 2. **no leak**: no 2xx body anywhere in the walk names a hidden pipeline, template, endpoint
 *    or id — the reverse arrows (usage, used-by, endpoints, search, the rail) included;
 * 3. **exactness**: every list, level, count and MCP read tool answers EXACTLY the newer set;
 * 4. **the viewer control**: the same walk as a viewer sees everything, and the stub's request
 *    log did not grow — a non-lensed principal never triggers the target call;
 * 5. **the bundle is the artifact's pins (#344)**: the export of a VISIBLE pipeline carries the
 *    HIDDEN template it pins, while that template's direct read stays the absent 404 — the owner's
 *    ruling of 2026-10-02 (auth §11A.1's lens clause): the lens governs direct reads, never a bundle;
 * 6. **fail closed**: with the target stopped, the promoter's lists are empty, the gets are
 *    not-found, `pipeline.promotion.lens_unavailable` is logged ONCE for the whole walk (once per
 *    cache window, by construction) and the counter's `unreachable` outcome moved;
 * 7. **the homes (#599)**: every family's overview — pipelines, templates and the seeded parameter sets,
 *    visualizations and dashboards — counts only the admitted releases, and the viewer's counts the drafts.
 *
 * ## The route list is the server's own
 * Read off `RequestMappingHandlerMapping` by reflection ([RoleWalkE2eTest]'s way), GET routes
 * only (this suite reads; the promoter's one verb, `POST /promotion/promote`, has its own
 * suite), so a read route added tomorrow is swept without anybody remembering to add it.
 *
 * ## Falsifying it
 * Remove the lens from ONE seam — `PipelineService.findRecord`'s `takeIf` — and test 1 names
 * `GET /api/v1/pipelines/{id}` (200 for a hidden id against 404 for an absent one) and test 2
 * names the hidden name the body carried. The 178 handback pastes both runs.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Suppress("LargeClass") // one sweep fixture per role; splitting it would scatter the per-role comparison the record's §8 relies on
class PromoterLensSweepTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    /**
     * `web`'s client and the meter registry, reached by NAME and by reflection: this module
     * compiles against `:modules:app` alone (module-structure §4.2), so `PromotionTargetClient`
     * and micrometer are runtime-only here, exactly as `SampleDataBootstrapE2eTest` reaches
     * `userService`.
     */
    private val client: Any by lazy { context.getBean("promotionTargetClient") }

    @Test
    @Order(1)
    fun `as the promoter every reachable GET answers a hidden id exactly as an absent one, and no body leaks a hidden name`() {
        ensureSeeded()
        val walk = reachableGetRoutes()
        val privateGets = walk.filter { hiddenPage.path(it.pattern) != null }
        privateGets.size shouldBe 5
        privateGets.forEach { route ->
            withClue(route.pattern) { call(route.path, sessionFor(VIEWER)).status shouldBe HTTP_OK }
        }
        println("event=lens.sweep.inventory routes=${walk.size}")
        walk.size shouldBeGreaterThanOrEqual MINIMUM_ROUTES

        // #215 B2, keys v2: REST is the session's surface alone — the promoter's MCP key is refused
        // on every route by KIND before the lens is ever asked (pinned here, so the walk below is
        // not the key's), and the key's lens is walked over /mcp in test 2.
        val keyOnRest = call("/api/v1/pipelines", keyHeaderFor(PROMOTER))
        keyOnRest.status shouldBe HTTP_FORBIDDEN
        keyOnRest.body.contains("mcp_key_off_surface") shouldBe true
        listOf("session" to sessionFor(PROMOTER)).forEach { (credential, auth) ->
            val findings = Findings()
            walk.forEach { route -> sweep(route, credential, auth, findings) }
            println("event=lens.sweep.differential credential=$credential pairs=${findings.pairs}")
            withClue("hidden vs absent must be indistinguishable") { findings.differential.joinToString("\n") shouldBe "" }
            withClue("no promoter-reachable body may name a hidden object") { findings.leaks.joinToString("\n") shouldBe "" }
            findings.pairs shouldBeGreaterThanOrEqual MINIMUM_PAIRS
        }
    }

    /** One credential's walk: the differential mismatches, the leaks, and how many pairs were compared. */
    private class Findings {
        val differential = mutableListOf<String>()
        val leaks = mutableListOf<String>()
        var pairs = 0
    }

    /** One route: each hidden/absent pair compared, then every 2xx body scanned for a hidden token it did not request. */
    private fun sweep(
        route: Route,
        credential: String,
        auth: (RequestSpecification) -> RequestSpecification,
        findings: Findings,
    ) {
        val answers = mutableListOf<Pair<String, Answer>>()
        identifierPairs(route).forEach { (hidden, absent) ->
            findings.pairs++
            val a = call(hidden, auth)
            val b = call(absent, auth)
            answers += hidden to a
            differ(route, credential, hidden, a, b)?.let { findings.differential += it }
        }
        if (identifierPairs(route).isEmpty()) answers += route.path to call(route.path, auth)
        // A body may ECHO the identifier the request itself carried (a detail pane titles itself
        // with the requested name, absent or not — the differential proved the echo identical for
        // an absent one); every OTHER hidden token is a leak.
        answers.filter { (_, answer) -> answer.status in SUCCESS }.forEach { (requested, answer) ->
            HIDDEN_TOKENS
                .filter { it !in requested && it in answer.body }
                .forEach { token -> findings.leaks += "$credential GET $requested (${route.handler}) leaks $token" }
        }
    }

    /** The differential's verdict for one pair, or null when hidden and absent are indistinguishable. */
    private fun differ(
        route: Route,
        credential: String,
        hidden: String,
        a: Answer,
        b: Answer,
    ): String? =
        when {
            a.status != b.status -> {
                "$credential GET $hidden (${route.handler}) -> ${a.status}, but the NONEXISTENT id gives ${b.status}"
            }

            a.status in SUCCESS && a.fingerprint != b.fingerprint -> {
                "$credential GET $hidden (${route.handler}) -> ${a.status} " +
                    "RENDERED HIDDEN CONTENT (body differs from the absent-id control)"
            }

            else -> {
                null
            }
        }

    @Test
    @Order(2)
    fun `as the promoter every list, level, count and read tool is exactly the newer set`() {
        ensureSeeded()
        val auth = sessionFor(PROMOTER)
        restIsTheNewerSet(auth)
        screensAreTheNewerSet(auth)
        mcpIsTheNewerSet(keyFor(PROMOTER))
    }

    /**
     * #599 — every family's home counts only what the lens admits. As the promoter, the summary strip and its
     * foot, the maturity rows and the twelve weeks' columns are the admitted RELEASES alone: every hidden object
     * and every visible object's pending DRAFT moves no metric, no column and no bin, Actively developed is 0, the
     * drafts task row finds none waiting, the activity table is on the page, Recently updated lists the visible
     * objects with no draft badge, no hidden name reaches the page, and the Released filter the strip links lists
     * the visible objects only. As the viewer — the control — the same page counts the drafts, so the promoter's
     * zeros are the lens and not missing rows. Each family seeds its own root ([Home]) and the dashboards'
     * admitted names differ from the visualizations', so a home that read another family's lens arm goes red.
     */
    @ParameterizedTest
    @EnumSource(Home::class)
    @Order(3)
    fun `each family's home counts only what the lens admits, and the viewer's counts the drafts`(home: Home) {
        ensureSeeded()
        withClue("#599: the promoter's ${home.route} home") {
            val page = call("/overview/${home.route}", sessionFor(PROMOTER))
            page.status shouldBe HTTP_OK
            val numbers = overviewNumbers(page.body)
            println("event=lens.sweep.home family=${home.route} principal=promoter numbers=${numbers.filterValues { it != 0 }}")
            numbers shouldBe home.promoter
            page.body.contains("data-chart-table=\"activity\"") shouldBe true
            draftsTask(page.body) shouldBe "No ${home.singular} is waiting for its first release."
            val recent = page.body.substringAfter("data-overview-recent", "").substringBefore("</section>")
            home.visible.forEach { recent.contains(it) shouldBe true }
            recent.contains("ds-badge-warning") shouldBe false
            (home.hidden + HIDDEN_TOKENS).filter { it in page.body } shouldBe emptyList()
            val released = call("/${home.route}?lifecycle=released", sessionFor(PROMOTER))
            released.status shouldBe HTTP_OK
            home.visible.forEach { released.body.contains(it) shouldBe true }
            home.hidden.filter { it in released.body } shouldBe emptyList()
        }
        withClue("#599: the viewer's ${home.route} home, the control") {
            val page = call("/overview/${home.route}", sessionFor(VIEWER))
            val numbers = overviewNumbers(page.body)
            println("event=lens.sweep.home family=${home.route} principal=viewer numbers=${numbers.filterValues { it != 0 }}")
            numbers shouldBe home.viewer
            draftsTask(page.body) shouldBe "1 ${home.singular} is working toward its first release."
        }
    }

    /** #599 — Continue your work's drafts row: the In development count, worded. */
    private fun draftsTask(html: String): String = DRAFTS_TASK.find(html)?.groupValues?.get(1) ?: error("no drafts task row on the page")

    /**
     * #599 — one family home the sweep reads: its overview route and singular, its seeded objects the
     * promoter's lens admits ([visible]) and hides ([hidden]), and the home's numbers for each principal.
     */
    enum class Home(
        val route: String,
        val singular: String,
        val visible: List<String>,
        val hidden: List<String>,
        val promoter: Map<String, Int>,
        val viewer: Map<String, Int>,
    ) {
        /** #556/#598: three Live pipelines with one release each; the viewer adds `draft_only` and `newer`'s DRAFT. */
        PIPELINES(
            "pipelines",
            "pipeline",
            VISIBLE_PIPELINES,
            HIDDEN_PIPELINES,
            releasesOnly(VISIBLE_PIPELINES.size),
            lifecycleCharts(
                "total" to 6,
                "in-development" to 1,
                "live" to 4,
                "live-changes" to 1,
                "r0:draft-open" to 1,
                "r1:no-draft" to 4,
                "r1:draft-open" to 1,
                "activity:released" to 5,
                "activity:created" to 6,
                "active" to 2,
            ),
        ),

        /** #579: the two visible templates; the viewer counts all five, `draft_only` and `newer.sql`'s DRAFT among them. */
        TEMPLATES(
            "templates",
            "template",
            VISIBLE_TEMPLATES,
            HIDDEN_TEMPLATES,
            releasesOnly(VISIBLE_TEMPLATES.size),
            lifecycleCharts(
                "total" to 5,
                "in-development" to 1,
                "live" to 3,
                "live-changes" to 1,
                "r0:draft-open" to 1,
                "r1:no-draft" to 3,
                "r1:draft-open" to 1,
                "activity:released" to 4,
                "activity:created" to 5,
                "active" to 2,
            ),
        ),
        DASHBOARDS("dashboards", "dashboard", VISIBLE_DASHBOARDS, HIDDEN_DASHBOARDS, releasesOnly(2), FOUR_SEEDED),
        VISUALIZATIONS("visualizations", "visualization", VISIBLE_VISUALIZATIONS, HIDDEN_VISUALIZATIONS, releasesOnly(3), FOUR_SEEDED),
        PARAMETER_SETS("parameter-sets", "parameter set", VISIBLE_SETS, HIDDEN_SETS, releasesOnly(2), FOUR_SEEDED),
    }

    private fun restIsTheNewerSet(auth: (RequestSpecification) -> RequestSpecification) {
        withClue("REST pipelines: the flat list, the folder level, the root's folder count") {
            names(getJson("/api/v1/pipelines", auth).path("data").path("items"), "name") shouldContainExactlyInAnyOrder VISIBLE_PIPELINES
            val level = getJson("/api/v1/pipelines?prefix=$P", auth).path("data")
            names(level.path("pipelines"), "name") shouldContainExactlyInAnyOrder VISIBLE_PIPELINES
            level.path("total").asInt() shouldBe VISIBLE_PIPELINES.size
            val root = getJson("/api/v1/pipelines?prefix=", auth).path("data").path("folders")
            root.map { it.path("path").asText() to it.path("pipeline_count").asInt() } shouldContainExactly
                listOf(P to VISIBLE_PIPELINES.size)
        }
        withClue("REST templates: the flat list, the folder level, the root's folder count") {
            names(getJson("/api/v1/templates", auth).path("data").path("items"), "id") shouldContainExactlyInAnyOrder VISIBLE_TEMPLATES
            val level = getJson("/api/v1/templates?prefix=$T", auth).path("data")
            names(level.path("templates"), "id") shouldContainExactlyInAnyOrder VISIBLE_TEMPLATES
            level.path("total").asInt() shouldBe VISIBLE_TEMPLATES.size
            val root = getJson("/api/v1/templates?prefix=", auth).path("data").path("folders")
            root.map { it.path("path").asText() to it.path("template_count").asInt() } shouldContainExactly
                listOf(T to VISIBLE_TEMPLATES.size)
        }
        withClue("REST: a visible object's pending DRAFT is invisible — the working version is the release") {
            getJson("/api/v1/pipelines/$PIPE_NEWER", auth).path("data").path("version").asInt() shouldBe 3
            names(getJson("/api/v1/pipelines/$PIPE_NEWER/versions", auth).path("data"), "status") shouldContainExactly listOf("RELEASED")
            call("/api/v1/pipelines/$PIPE_NEWER/versions/4", auth).status shouldBe HTTP_NOT_FOUND
            getJson("/api/v1/templates?name=$T/newer.sql", auth).path("data").path("version").asInt() shouldBe 3
            call("/api/v1/templates/versions?name=$T/newer.sql&version=4", auth).status shouldBe HTTP_NOT_FOUND
        }
        withClue("REST endpoints: visible iff the API is a row") {
            names(getJson("/api/v1/endpoints", auth).path("data"), "path") shouldContainExactly listOf(VISIBLE_ENDPOINT)
        }
    }

    private fun screensAreTheNewerSet(auth: (RequestSpecification) -> RequestSpecification) {
        withClue("the catalogs, the search palette, the dashboard tile and the browser header counts") {
            val pipelinesCatalog = call("/partials/pipelines", auth).body
            VISIBLE_PIPELINES.forEach { pipelinesCatalog.contains(it) shouldBe true }
            val templatesCatalog = call("/partials/templates", auth).body
            VISIBLE_TEMPLATES.forEach { templatesCatalog.contains(it) shouldBe true }
            val search = call("/partials/search?q=$P/", auth).body
            VISIBLE_PIPELINES.forEach { search.contains(it) shouldBe true }
            statNumber(call("/partials/dashboard-stats", auth).body) shouldBe VISIBLE_PIPELINES.size
            browserCounts(call("/pipelines", auth).body).filterKeys { it in TREE_FAMILIES } shouldBe
                mapOf("pipelines" to VISIBLE_PIPELINES.size, "templates" to VISIBLE_TEMPLATES.size)
        }
        treesAreTheNewerSet("pipelines", P, VISIBLE_PIPELINES, auth)
        treesAreTheNewerSet("templates", T, VISIBLE_TEMPLATES, auth)
        pipelinesCatalogIsTheNewerSet(auth)
        templatesCatalogIsTheNewerSet(auth)
        staleSidebarParametersAreIgnored("pipelines", "pipeline-list-wrapper", VISIBLE_PIPELINES, auth)
        staleSidebarParametersAreIgnored("templates", "template-list-wrapper", VISIBLE_TEMPLATES, auth)
    }

    /**
     * #556 — the Pipelines home's lifecycle-filtered catalog is the admitted set: `lp/newer`'s pending
     * DRAFT is hidden, so it classifies as released only and the With drafts filter is empty. The home's
     * own numbers are [each family's home counts only what the lens admits].
     */
    private fun pipelinesCatalogIsTheNewerSet(auth: (RequestSpecification) -> RequestSpecification) {
        withClue("#556: the promoter's Pipelines catalog filters only the admitted versions") {
            val withDrafts = call("/partials/pipelines?lifecycle=with-drafts", auth).body
            (VISIBLE_PIPELINES + HIDDEN_PIPELINES).filter { it in withDrafts } shouldBe emptyList()
            val released = call("/partials/pipelines?lifecycle=released", auth).body
            VISIBLE_PIPELINES.forEach { released.contains(it) shouldBe true }
            HIDDEN_PIPELINES.filter { it in released } shouldBe emptyList()
        }
    }

    /**
     * #579 — the Templates catalog's filters are the admitted set, exactly as the Pipelines catalog's:
     * `lt/newer.sql`'s pending DRAFT is hidden, so the With drafts filter is empty and Released lists
     * the two visible templates only.
     */
    private fun templatesCatalogIsTheNewerSet(auth: (RequestSpecification) -> RequestSpecification) {
        withClue("#579: the promoter's Templates catalog filters only the admitted versions") {
            val withDrafts = call("/partials/templates?lifecycle=with-drafts", auth).body
            (VISIBLE_TEMPLATES + HIDDEN_TEMPLATES).filter { it in withDrafts } shouldBe emptyList()
            val released = call("/partials/templates?lifecycle=released", auth).body
            VISIBLE_TEMPLATES.forEach { released.contains(it) shouldBe true }
            HIDDEN_TEMPLATES.filter { it in released } shouldBe emptyList()
            Regex("data-leaf-id=").findAll(released).count() shouldBe 2
        }
    }

    private fun viewerCatalogsSeeEverything(auth: (RequestSpecification) -> RequestSpecification) {
        withClue("#556: the viewer's catalog lists the drafts the promoter's does not") {
            val withDrafts = call("/partials/pipelines?lifecycle=with-drafts", auth).body
            listOf("$P/draft_only", "$P/newer").forEach { withDrafts.contains(it) shouldBe true }
        }
        withClue("#556: /overview/templates reaches the overview, never the template capture-everything route") {
            val templates = call("/overview/templates", auth)
            templates.status shouldBe HTTP_OK
            templates.body.contains("data-overview=\"templates\"") shouldBe true
        }
        withClue("#579: each offered Templates filter lists exactly its lifecycle group's templates") {
            fun rows(body: String): Int = Regex("data-leaf-id=").findAll(body).count()
            val draftRows = call("/partials/templates?lifecycle=draft", auth).body
            rows(draftRows) shouldBe 1
            draftRows.contains("$T/draft_only.sql") shouldBe true
            val releasedRows = call("/partials/templates?lifecycle=released", auth).body
            rows(releasedRows) shouldBe 3
            listOf("$T/absent_there.sql", "$T/on_target_same.sql", "$T/behind.sql").forEach { releasedRows.contains(it) shouldBe true }
            val rwdRows = call("/partials/templates?lifecycle=released-with-draft", auth).body
            rows(rwdRows) shouldBe 1
            rwdRows.contains("$T/newer.sql") shouldBe true
            val withDraftRows = call("/partials/templates?lifecycle=with-drafts", auth).body
            rows(withDraftRows) shouldBe 2
            listOf("$T/newer.sql", "$T/draft_only.sql").forEach { withDraftRows.contains(it) shouldBe true }
            val withReleaseRows = call("/partials/templates?lifecycle=with-releases", auth).body
            rows(withReleaseRows) shouldBe 4
            withReleaseRows.contains("$T/draft_only.sql") shouldBe false
        }
        withClue("#556: a lifecycle value the catalog does not offer is a 400 before any SQL") {
            listOf("bogus", "discarded", "DRAFT").forEach { value ->
                call("/pipelines?lifecycle=$value", auth).status shouldBe HTTP_BAD_REQUEST
                call("/partials/pipelines?lifecycle=$value", auth).status shouldBe HTTP_BAD_REQUEST
                call("/partials/templates?lifecycle=$value", auth).status shouldBe HTTP_BAD_REQUEST
            }
        }
    }

    /**
     * The overview's four counts and the bars' values, by key (the discarded bar's key is its count's);
     * #598a: and the charts' hidden-table cells, a maturity row's as `row:part` (`r1:no-draft`); #598b:
     * the week rows' cells summed by part (`activity:created`). #638: the Pipelines strip and
     * its foot are counts too (`total`, `live`, …; Actively developed as `active`), only the four
     * lifecycle bars are read as bars, and the derived cells are skipped: a row's `total` is its parts'
     * sum and a bars table's `value` repeats its bar, both pinned by `OverviewRenderTest`.
     */
    private fun overviewNumbers(html: String): Map<String, Int> {
        val cells =
            STACKED_ROW.findAll(html).flatMap { row ->
                STACKED_CELL.findAll(row.groupValues[2]).filter { it.groupValues[1] !in DERIVED_CELLS }.map { cell ->
                    val key =
                        when {
                            row.groupValues[1].startsWith("week-") -> "activity:${cell.groupValues[1]}"
                            else -> "${row.groupValues[1]}:${cell.groupValues[1]}"
                        }
                    key to cell.groupValues[2].toInt()
                }
            }
        return OVERVIEW_COUNT.findAll(html).associate {
            (if (it.groupValues[1] == "actively-developed") "active" else it.groupValues[1]) to it.groupValues[2].toInt()
        } +
            OVERVIEW_BAR.findAll(html).filter { it.groupValues[1] != "discarded" }.associate {
                it.groupValues[1] to
                    it.groupValues[2].toInt()
            } + cells.groupBy({ it.first }, { it.second }).mapValues { (_, values) -> values.sum() }
    }

    /**
     * #466 — the catalog partials lost their sidebar presentation (the tree levels, the nav search and the
     * nav-stamp header). A stale client's `scope=nav&prefix=…` is IGNORED, never a 400: the answer is the
     * catalog's own flat list under its own root, still through the lens, and carries no stamp header. The
     * decision and its reason are the partial controllers' KDoc ("The catalog's list").
     */
    private fun staleSidebarParametersAreIgnored(
        family: String,
        catalogRootId: String,
        visible: List<String>,
        auth: (RequestSpecification) -> RequestSpecification,
    ) {
        withClue("#466: a stale scope/prefix on /partials/$family is ignored - the catalog answers, with no stamp") {
            val stale = call("/partials/$family?scope=nav&prefix=", auth)
            stale.status shouldBe HTTP_OK
            stale.body.contains("id=\"$catalogRootId\"") shouldBe true
            stale.body.contains("-nav-root") shouldBe false
            stale.body.contains("role=\"listbox\"") shouldBe false
            visible.forEach { stale.body.contains(it) shouldBe true }
            stale.headerNames.filter { it.startsWith("dp-nav") } shouldBe emptyList()
        }
    }

    /**
     * #460 — the sidebar's REST tree through the real lens: the root names only the visible folder, the
     * folder level and the name search list exactly the visible artifacts, and no artifact carries the
     * pending draft a narrowing view must not reveal.
     */
    private fun treesAreTheNewerSet(
        family: String,
        folder: String,
        visible: List<String>,
        auth: (RequestSpecification) -> RequestSpecification,
    ) {
        withClue("REST $family tree: root, folder level and name search") {
            val root = getJson("/api/v1/$family/tree", auth).path("data").path("nodes")
            names(root, "path") shouldContainExactly listOf(folder)
            val level = getJson("/api/v1/$family/tree?parent=$folder", auth).path("data").path("nodes")
            level.filter { it.path("kind").asText() == "artifact" }.map { it.path("path").asText() } shouldContainExactlyInAnyOrder visible
            level.mapNotNull { it.get("draft_version")?.takeUnless(JsonNode::isNull) } shouldBe emptyList()
            val search = getJson("/api/v1/$family/tree/search?q=$folder/", auth).path("data").path("nodes")
            search.filter { it.path("match").asBoolean() }.map { it.path("path").asText() } shouldContainExactlyInAnyOrder visible
        }
    }

    private fun mcpIsTheNewerSet(key: String) {
        withClue("MCP: the read tools and the resource catalogue") {
            names(toolResult(tool("pipelines_list", "{}", key)), "name") shouldContainExactlyInAnyOrder VISIBLE_PIPELINES
            names(toolResult(tool("pipelines_list", """{"prefix":"$P"}""", key)).path("pipelines"), "name") shouldContainExactlyInAnyOrder
                VISIBLE_PIPELINES
            names(toolResult(tool("templates_list", "{}", key)), "id") shouldContainExactlyInAnyOrder VISIBLE_TEMPLATES
            names(toolResult(tool("templates_list", """{"prefix":"$T"}""", key)).path("templates"), "id") shouldContainExactlyInAnyOrder
                VISIBLE_TEMPLATES
            names(toolResult(tool("endpoints_list", "{}", key)).path("endpoints"), "path") shouldContainExactly listOf(VISIBLE_ENDPOINT)
            HIDDEN_PIPELINE_IDS.forEach { id -> refused(tool("pipelines_get", """{"id":"$id"}""", key)) shouldBe true }
            HIDDEN_TEMPLATES.forEach { id ->
                refused(tool("templates_get", """{"id":"$id"}""", key)) shouldBe true
                refused(tool("templates_used_by", """{"id":"$id","version":1}""", key)) shouldBe true
            }
            refused(tool("endpoints_get", """{"path":"$HIDDEN_ENDPOINT"}""", key)) shouldBe true
            withClue("the visible ones still answer, so the not-founds above are the lens and not a broken key") {
                refused(tool("pipelines_get", """{"id":"$PIPE_NEWER"}""", key)) shouldBe false
                refused(tool("templates_get", """{"id":"$T/newer.sql"}""", key)) shouldBe false
            }
            withClue("a visible object's pending DRAFT is invisible: the get serves the release, the draft version is not-found") {
                val got = toolResult(tool("pipelines_get", """{"id":"$PIPE_NEWER"}""", key))
                got.path("version").asInt() shouldBe 3
                got.path("status").asText() shouldBe "RELEASED"
                got.path("draft").size() shouldBe 0
                refused(tool("pipelines_get", """{"id":"$PIPE_NEWER","version":4}""", key)) shouldBe true
                toolResult(tool("templates_get", """{"id":"$T/newer.sql"}""", key)).path("version").asInt() shouldBe 3
                refused(tool("templates_get", """{"id":"$T/newer.sql","version":4}""", key)) shouldBe true
            }
            val catalogue = mcp("""{"jsonrpc":"2.0","id":1,"method":"resources/list","params":{}}""", key)
            HIDDEN_TOKENS.filter { it in catalogue } shouldBe emptyList()
            catalogue.contains(PIPE_NEWER.toString()) shouldBe true
            HIDDEN_PIPELINE_IDS.forEach { id ->
                mcp("""{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"datapipelines://pipelines/$id"}}""", key)
                    .contains("not found") shouldBe true
            }
            mcp("""{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"datapipelines://templates/$T/behind.sql"}}""", key)
                .contains("not found") shouldBe true
        }
    }

    /**
     * 178b — the orchestrator's finding: three reads passed the name check and then read draft
     * CONTENT of a visible object. The visible pipeline `lp/newer` carries a DRAFT v4 whose `n1`
     * pins the DRAFT template v4 (its SQL is the marker); the checks partial takes a
     * caller-chosen version; `used_by` lists working-version pins. As the promoter, none of it
     * shows — and the viewer sees all of it, so the promoter's not seeing it is the lens.
     */
    @Test
    @Order(4)
    fun `as the promoter a visible object's DRAFT content is invisible on the node SQL, the checks and the used-by reads`() {
        ensureSeeded()
        val promoter = sessionFor(PROMOTER)
        val viewer = sessionFor(VIEWER)
        val nodeSql = "/partials/pipelines/$PIPE_NEWER/nodes/n1/sql"

        withClue("fix 1: the node-SQL partial renders the RELEASED n1, never the draft's (which pins the DRAFT template)") {
            val asPromoter = call(nodeSql, promoter)
            asPromoter.status shouldBe HTTP_OK
            withClue(asPromoter.body.take(LEAK_EXCERPT * 4)) {
                asPromoter.body.contains(DRAFT_MARKER) shouldBe false
                asPromoter.body.contains("SELECT 1") shouldBe true
            }
            val asViewer = call(nodeSql, viewer)
            withClue("non-vacuity: the viewer's same partial IS the draft's SQL — " + asViewer.body.take(LEAK_EXCERPT * 4)) {
                asViewer.body.contains(DRAFT_MARKER) shouldBe true
            }
        }
        withClue("fix 2: the checks partial and the REST checks read answer the DRAFT version exactly as an absent one") {
            val checksRoutes =
                listOf("/partials/pipelines/$PIPE_NEWER/versions/%d/checks", "/api/v1/pipelines/$PIPE_NEWER/versions/%d/checks")
            checksRoutes.forEach { route ->
                val draft = call(route.format(4), promoter)
                val absent = call(route.format(ABSENT_VERSION), promoter)
                withClue(route) {
                    draft.status shouldBe absent.status
                    draft.fingerprint shouldBe absent.fingerprint
                    draft.status shouldBe HTTP_NOT_FOUND
                    call(route.format(4), viewer).status shouldBe HTTP_OK
                }
            }
        }
        withClue("184: the node-SQL partial answers a hidden pipeline id exactly as an absent one — the house 404, never the 500") {
            nodeSqlPartialIsTheHouse404(promoter)
        }
        withClue("fix 3: used_by shows no DRAFT pin and no draft version, and the DRAFT template version is not-found") {
            val used = toolResult(tool("templates_used_by", """{"id":"$T/newer.sql","version":3}""", keyFor(PROMOTER)))
            val references = used.path("references")
            references.size() shouldBeGreaterThanOrEqual 1
            references.map { it.path("pipeline_version_status").asText() }.toSet() shouldBe setOf("RELEASED")
            references.map { it.path("pipeline_version").asInt() }.contains(4) shouldBe false
            refused(tool("templates_used_by", """{"id":"$T/newer.sql","version":4}""", keyFor(PROMOTER))) shouldBe true
            withClue("non-vacuity: the author-role key's (not lensed) used_by v3 carries the DRAFT pin") {
                toolResult(tool("templates_used_by", """{"id":"$T/newer.sql","version":3}""", keyFor(AUTHOR)))
                    .path("references")
                    .map { it.path("pipeline_version_status").asText() }
                    .contains("DRAFT") shouldBe true
            }
            // #398: the Versions tab is the template workspace's (the explorer's versions
            // partial is gone), a row per admitted version — `data-version-row`.
            val versionsPage = call("/templates/$T/newer.sql?tab=versions", promoter)
            versionsPage.status shouldBe 200
            versionsPage.body.contains("data-version-row=\"3\"") shouldBe true // non-vacuity: the page lists versions
            versionsPage.body.contains("data-version-row=\"4\"") shouldBe false
            call("/templates/$T/newer.sql?tab=versions", viewer).body.contains("data-version-row=\"4\"") shouldBe true
        }
    }

    /** 184 — every hidden pipeline id on the node-SQL partial: the 404 an absent id gets, byte-identical. */
    private fun nodeSqlPartialIsTheHouse404(promoter: (RequestSpecification) -> RequestSpecification) {
        HIDDEN_PIPELINE_IDS.forEach { hidden ->
            val asPromoter = call("/partials/pipelines/$hidden/nodes/n1/sql", promoter)
            val absent = call("/partials/pipelines/$ABSENT_UUID/nodes/n1/sql", promoter)
            withClue("hidden $hidden") {
                asPromoter.status shouldBe HTTP_NOT_FOUND
                asPromoter.fingerprint shouldBe absent.fingerprint
            }
        }
    }

    @Test
    @Order(5)
    fun `as a viewer the same walk sees everything, and the target is never called`() {
        ensureSeeded()
        val before = stubRequests.size
        val auth = sessionFor(VIEWER)

        names(getJson("/api/v1/pipelines", auth).path("data").path("items"), "name") shouldContainExactlyInAnyOrder
            VISIBLE_PIPELINES + HIDDEN_PIPELINES
        names(getJson("/api/v1/templates", auth).path("data").path("items"), "id") shouldContainExactlyInAnyOrder
            VISIBLE_TEMPLATES + HIDDEN_TEMPLATES
        names(getJson("/api/v1/endpoints", auth).path("data"), "path") shouldContainExactlyInAnyOrder
            listOf(VISIBLE_ENDPOINT, HIDDEN_ENDPOINT)
        HIDDEN_PIPELINE_IDS.forEach { id -> call("/api/v1/pipelines/$id", auth).status shouldBe HTTP_OK }
        withClue("the viewer sees the visible object's DRAFT — so the promoter's not seeing it is the lens, not a missing row") {
            call("/api/v1/pipelines/$PIPE_NEWER", auth).body.contains(DRAFT_MARKER) shouldBe true
            call("/api/v1/templates?name=$T/newer.sql", auth).body.contains(DRAFT_MARKER) shouldBe true
        }
        reachableGetRoutes().forEach { route -> identifierPairs(route).forEach { (hidden, _) -> call(hidden, auth) } }
        viewerCatalogsSeeEverything(auth)
        names(toolResult(tool("pipelines_list", "{}", keyFor(AUTHOR))), "name") shouldContainExactlyInAnyOrder
            VISIBLE_PIPELINES + HIDDEN_PIPELINES
        browserCounts(call("/pipelines", auth).body).filterKeys { it in TREE_FAMILIES } shouldBe
            mapOf(
                "pipelines" to VISIBLE_PIPELINES.size + HIDDEN_PIPELINES.size,
                "templates" to VISIBLE_TEMPLATES.size + HIDDEN_TEMPLATES.size,
            )

        withClue("a non-lensed principal never triggers the inventory call — the stub's request log must not grow") {
            stubRequests.size shouldBe before
        }
        withClue("and the promoter's walk DID reach the stub, so the log can tell the two apart") { before shouldBeGreaterThanOrEqual 1 }
    }

    /**
     * #344, the owner's ruling of 2026-10-02: an export carries what the artifact PINS, read without the template
     * lens. `lp/pins_hidden` is VISIBLE (released, absent on the target) and pins `lt/behind.sql@1`, which the lens
     * HIDES (the target serves it at v5). The export carries the hidden pin, and the direct read of that template
     * stays the absent 404 — both answers in ONE case, so neither passes by a lens that is simply off. The walk in
     * test 1 never exports a visible id (it pairs HIDDEN ids with absent ones), so this case is the bundle rule's
     * end-to-end witness. The promoter's key is an MCP key, refused on REST by KIND before any lens, and no MCP tool
     * exports: its half is that refusal and the lensed `templates_get`.
     */
    @Test
    @Order(6)
    fun `as the promoter the export of a visible pipeline carries the hidden template it pins, and its direct read stays absent`() {
        ensureSeeded()
        val auth = sessionFor(PROMOTER)
        val export = getJson("/api/v1/pipelines/$PIPE_PINS_HIDDEN/export", auth).path("data")
        withClue("the bundle is exactly the pinned closure — the hidden pin rides") {
            names(export.path("templates"), "id") shouldContainExactly listOf("$T/behind.sql")
            export.path("manifest").path("template_count").asInt() shouldBe 1
        }
        withClue("the direct read of the hidden pin is the absent 404, identical to a name that exists nowhere") {
            val hidden = call("/api/v1/templates?name=$T/behind.sql", auth)
            val absent = call("/api/v1/templates?name=$ABSENT_NAME", auth)
            hidden.status shouldBe HTTP_NOT_FOUND
            hidden.fingerprint shouldBe absent.fingerprint
        }
        withClue("the key: the export route refuses it by kind before any lens; its direct read is lensed") {
            val keyExport = call("/api/v1/pipelines/$PIPE_PINS_HIDDEN/export", keyHeaderFor(PROMOTER))
            keyExport.status shouldBe HTTP_FORBIDDEN
            keyExport.body.contains("mcp_key_off_surface") shouldBe true
            refused(tool("templates_get", """{"id":"$T/behind.sql"}""", keyFor(PROMOTER))) shouldBe true
        }
    }

    /**
     * #875 (record erratum (8)(b)): the lens decides the tree's ROOT only. Each lensed family's admitted root answers its
     * tree; the visible `lp/pins_hidden` answers a COMPLETE tree that carries the hidden `lt/behind.sql` it pins (kept out
     * of test 1's leak scan for exactly that reason); a visible API's older version pinning a hidden pipeline answers
     * exactly as an absent API (the version read decides, not the entity read); a schedule on a hidden pipeline answers
     * exactly as an absent id while one on a visible pipeline answers; and the datasource route has no lens — the
     * promoter's answer is the author's.
     */
    @Test
    @Order(7)
    fun `as the promoter a tree route admits the root its family's read admits, and the admitted tree is whole`() {
        ensureSeeded()
        val promoter = sessionFor(PROMOTER)
        DependencyTreeQueries.LENSED.contains("datasource") shouldBe false
        VISIBLE_TREE_ROOTS.forEach { (family, root) ->
            val path = DependencyTreeQueries.path(family, root.first, root.second)
            withClue("GET $path") { call(path, promoter).status shouldBe HTTP_OK }
        }
        hiddenTreeRootsAnswerAsAbsent(promoter)
        val pins = getJson(DependencyTreeQueries.path("pipeline", "$P/pins_hidden", 1), promoter).path("data")
        withClue("the admitted root's tree is whole: the hidden template it pins rides, resolved") {
            pins.path("complete").asBoolean() shouldBe true
            pins.path("nodes").any {
                it.path("family").asText() == "template" && it.path("name").asText() == "$T/behind.sql" &&
                    it.path("resolution").asText() == "resolved"
            } shouldBe true
        }

        apiTreesAsThePromoter(promoter)

        val hiddenSchedule = authorSchedule("lsch/hidden_behind", "$P/behind", 1)
        val visibleSchedule = authorSchedule("lsch/visible_newer", "$P/newer", 3)
        val hidden = call(DependencyTreeQueries.path("schedule", hiddenSchedule), promoter)
        val absent = call(DependencyTreeQueries.path("schedule", ABSENT_UUID), promoter)
        withClue("a schedule on a hidden pipeline is the absent id's 404, byte for byte") {
            hidden.status shouldBe HTTP_NOT_FOUND
            hidden.fingerprint.replace(hiddenSchedule, "") shouldBe absent.fingerprint
        }
        withClue("a schedule on a visible pipeline answers its tree") {
            call(DependencyTreeQueries.path("schedule", visibleSchedule), promoter).status shouldBe HTTP_OK
        }
        withClue("the author, who is not lensed, gets the hidden schedule's tree — the pair above was not vacuous") {
            call(DependencyTreeQueries.path("schedule", hiddenSchedule), sessionFor(AUTHOR)).status shouldBe HTTP_OK
        }

        val datasource = DependencyTreeQueries.path("datasource", "tempdb")
        withClue("GET $datasource: no lens, so the promoter's answer is the author's") {
            val mine = call(datasource, promoter)
            val authors = call(datasource, sessionFor(AUTHOR))
            mine.status shouldBe authors.status
            // A tree carries its own observed_at; the nodes are what a lens would have changed.
            if (mine.status == HTTP_OK) {
                MAPPER.readTree(mine.body).path("data").path("nodes") shouldBe MAPPER.readTree(authors.body).path("data").path("nodes")
            } else {
                mine.fingerprint shouldBe authors.fingerprint
            }
        }
    }

    /**
     * A listed API's released version 2 pinning a pipeline the lens hides: a released version of a listed API is read
     * whatever it pins (level 2, R2a), so its tree answers, whole, with the pin resolved; an absent API root and a
     * hidden one answer the same 404.
     */
    private fun apiTreesAsThePromoter(promoter: (RequestSpecification) -> RequestSpecification) {
        addEndpointVersion(VISIBLE_ENDPOINT, version = 2, pipeline = "$P/behind", pipelineVersion = 1)
        val olderApi = call(DependencyTreeQueries.path("api_endpoint", "/api$VISIBLE_ENDPOINT", 2), promoter)
        withClue("a listed API's released version pinning a hidden pipeline answers its tree, whole") {
            olderApi.status shouldBe HTTP_OK
            val tree = MAPPER.readTree(olderApi.body).path("data")
            tree.path("complete").asBoolean() shouldBe true
            tree.path("nodes").any {
                it.path("family").asText() == "pipeline" && it.path("name").asText() == "$P/behind" &&
                    it.path("version").path("number").asInt() == 1 && it.path("resolution").asText() == "resolved"
            } shouldBe true
        }
        val absentApi = call(DependencyTreeQueries.path("api_endpoint", "/api/lens/v1/nobody_owns_this", 1), promoter)
        val hiddenApi = call(DependencyTreeQueries.path("api_endpoint", "/api$HIDDEN_ENDPOINT", 1), promoter)
        withClue("the absent API root is 404, byte for byte the hidden API's tree") {
            absentApi.status shouldBe HTTP_NOT_FOUND
            hiddenApi.body.replace(CORRELATION_ID, "") shouldBe absentApi.body.replace(CORRELATION_ID, "")
        }
        withClue("the author reads that version's tree — the pair above was not vacuous") {
            call(DependencyTreeQueries.path("api_endpoint", "/api$VISIBLE_ENDPOINT", 2), sessionFor(AUTHOR)).status shouldBe HTTP_OK
        }
    }

    /**
     * #875 §12, no oracle: the sweep's differential compares a 404 by status only (other routes' refusals may echo the
     * id); a tree route's not-found names nothing, so each lensed family's hidden root answers the absent root's WHOLE
     * body, byte for byte but the correlation id.
     */
    private fun hiddenTreeRootsAnswerAsAbsent(promoter: (RequestSpecification) -> RequestSpecification) {
        HIDDEN_TREE_ROOTS.forEach { (family, roots) ->
            roots.forEach { (key, version) ->
                val hidden = call(DependencyTreeQueries.path(family, key, version), promoter)
                val absent = call(DependencyTreeQueries.path(family, absentTreeKey(family), version), promoter)
                withClue("$family $key@$version: the hidden root's 404 is the absent root's, byte for byte") {
                    hidden.status shouldBe HTTP_NOT_FOUND
                    hidden.body.replace(CORRELATION_ID, "") shouldBe absent.body.replace(CORRELATION_ID, "")
                }
            }
        }
        withClue("the author reads a hidden root's tree — the pairs above were not vacuous") {
            call(DependencyTreeQueries.path("pipeline", "$P/behind", 1), sessionFor(AUTHOR)).status shouldBe HTTP_OK
        }
    }

    /** #875: a RELEASED, non-current version of [path]'s API pinning [pipeline] — the current pointer does not move. */
    private fun addEndpointVersion(
        path: String,
        version: Int,
        pipeline: String,
        pipelineVersion: Int,
    ) {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, " +
                        "timeout_seconds, description, body_hash, released_at, released_by, created_by) " +
                        "SELECT e.id, $version, 'RELEASED', '$pipeline', $pipelineVersion, e.timeout_seconds, e.description, " +
                        "'lens-older-$version', NOW(), e.created_by, e.created_by FROM published_endpoints e " +
                        "WHERE e.workspace_id = '$WS_ID' AND e.path_pattern = '$path'",
                )
            }
        }
    }

    /** #875: a schedule authored through REST as the lens walk's author, on a released pipeline; its id. */
    private fun authorSchedule(
        name: String,
        pipeline: String,
        version: Int,
    ): String {
        val response =
            sessionFor(AUTHOR)(given().port(port))
                .cookie(CSRF_COOKIE, CSRF)
                .header(CSRF_HEADER, CSRF)
                .contentType(ContentType.JSON)
                .body(
                    """{"name": "$name", "payload": {"pipeline": "$pipeline", "version": $version},
                       "cron": "0 3 * * *", "timezone": "UTC"}""",
                ).`when`()
                .post("/api/v1/schedules")
                .then()
                .extract()
        withClue("create schedule $name: ${response.asString().take(LEAK_EXCERPT)}") { response.statusCode() shouldBe HTTP_CREATED }
        return response.jsonPath().getString("data.id")
    }

    /**
     * #523 §E (R2a) — the listing rule, per family, on the surfaces a promoter reads. Seeded here, after every test that
     * counts the fixture: per family a row (`r2a_sibling`: a release the target lacks, its pointer set) and its twin with
     * the pointer set to NULL by SQL after the release (`r2a_pointerless`; no route does that); a visualization the
     * target stores at its newest release (N = T, not a row) and a dashboard whose source pipeline is NOT a row (the
     * dashboard IS one: the old condition is deleted). Each family's list expects that family's rows and nothing else.
     */
    @Test
    @Order(8)
    fun `the listing rule - a pointerless release is on no surface, its sibling on all three, each family its own rows`() {
        ensureSeeded()
        seedListingRule()
        client.javaClass.getMethod("invalidate", String::class.java).invoke(client, WS_NAME)
        val auth = sessionFor(PROMOTER)
        val listing = listing()

        LISTED_FAMILIES.forEach { (family, surface) ->
            val sibling = surface.name("r2a_sibling")
            val pointerless = surface.name("r2a_pointerless")
            val (names, total) = promoterList(surface, auth)
            withClue("$family: the listing ${listing.getValue(family)}, the promoter's list $names, its total $total") {
                listing.getValue(family) shouldContain sibling
                names shouldContain sibling
                listing.getValue(family).contains(pointerless) shouldBe false
                names.contains(pointerless) shouldBe false
                total shouldBe names.size
                // The promoter's list IS the listing: one rule, no surface computes a second copy of it.
                names.toSet() shouldBe listing.getValue(family).toSet()
                // A list of one family never shows another family's rows.
                LISTED_FAMILIES.filter { it.first != family }.forEach { (_, other) ->
                    names.contains(other.name("r2a_sibling")) shouldBe
                        false
                }
            }
        }
        withClue("the visualization at N = T is not a row; the dashboard over a hidden pipeline is") {
            listing.getValue("visualization").contains("$V/r2a_on_target") shouldBe false
            promoterList(LISTED_FAMILIES.toMap().getValue("visualization"), auth).first.contains("$V/r2a_on_target") shouldBe false
            listing.getValue("dashboard") shouldContain "$D/r2a_sources_hidden"
            promoterList(LISTED_FAMILIES.toMap().getValue("dashboard"), auth).first shouldContain "$D/r2a_sources_hidden"
            listing.getValue("visualization") shouldContain "$V/only_hidden_pin"
        }
        withClue("a pipeline switched back below its newest release, the target at 1: a row on the listing and the list") {
            listing.getValue("pipeline") shouldContain "$P/r2a_switched_back"
            promoterList(LISTED_FAMILIES.toMap().getValue("pipeline"), auth).first shouldContain "$P/r2a_switched_back"
        }
    }

    /** The lens service's rows, per family: `PromotionService.plan` — the promotion page's own listing — by reflection. */
    private fun listing(): Map<String, List<String>> {
        val service = context.getBean(Class.forName("co.datapipelines.web.pipelines.PromotionService"))
        val plan =
            service.javaClass
                .getMethod(
                    "plan",
                    UUID::class.java,
                    String::class.java,
                ).invoke(service, UUID.fromString(WS_ID), WS_NAME)

        fun names(getter: String) =
            (plan.javaClass.getMethod(getter).invoke(plan) as List<*>).map { row ->
                checkNotNull(row).javaClass.getMethod("getName").invoke(row) as String
            }
        return mapOf(
            "pipeline" to names("getPromotable"),
            "template" to names("getPromotableTemplates"),
            "parameter_set" to names("getPromotableParameterSets"),
            "visualization" to names("getPromotableVisualizations"),
            "dashboard" to names("getPromotableDashboards"),
        )
    }

    /** One family's REST list as the promoter: the names on it (every page) and its `pagination.total`. */
    private fun promoterList(
        surface: ListSurface,
        auth: (RequestSpecification) -> RequestSpecification,
    ): Pair<List<String>, Int> {
        val data = getJson("${surface.route}?limit=200", auth).path("data")
        return names(data.path("items"), surface.key) to data.path("pagination").path("total").asInt()
    }

    /** A family's REST list route, the member its items are named by, and the folder its seeded names live in. */
    class ListSurface(
        val route: String,
        val key: String,
        private val root: String,
        private val suffix: String = "",
    ) {
        fun name(leaf: String): String = "$root/$leaf$suffix"
    }

    // ------------------------------------------------------------------ level 2: the API arm, by method

    /**
     * The first isolated pair (R2a at level 2): an API of its own whose only release pins a pipeline the lens HIDES and
     * that the target does not store. A row of the API arm, so the promoter lists it, reads it by key and reads its
     * version, as the author does. Asked of the pipeline arm instead, it would vanish.
     */
    @Test
    @Order(9)
    fun `an admitted API whose only release pins a hidden pipeline - listed, read by key, its version read`() {
        ensureSeeded()
        val id = seedApi(ISO_ADMITTED, "$P/behind", 1)
        client.javaClass.getMethod("invalidate", String::class.java).invoke(client, WS_NAME)
        val promoter = sessionFor(PROMOTER)
        val key = keyFor(PROMOTER)
        assertSoftly {
            withClue("the pipeline it pins is one the lens hides") {
                names(getJson("/api/v1/pipelines", promoter).path("data").path("items"), "name").contains("$P/behind") shouldBe false
            }
            withClue("the promoter's list holds it") {
                names(getJson("/api/v1/endpoints", promoter).path("data"), "path") shouldContain ISO_ADMITTED
            }
            withClue("read by key") {
                toolResult(tool("endpoints_get", """{"path":"$ISO_ADMITTED"}""", key)).path("path").asText() shouldBe ISO_ADMITTED
            }
            withClue("its released version read") {
                names(getJson("/api/v1/endpoints/$id/versions", promoter).path("data"), "version") shouldContainExactly listOf("1")
                call("/api/v1/endpoints/$id/versions/1", promoter).status shouldBe HTTP_OK
            }
            withClue("the exempted read's positive assertion: the released version's body DOES name the pipeline it pins") {
                call("/api/v1/endpoints/$id/versions/1", promoter).body shouldContain "$P/behind"
            }
            withClue("the author lists it too - the pair is not vacuous") {
                names(getJson("/api/v1/endpoints", sessionFor(AUTHOR)).path("data"), "path") shouldContain ISO_ADMITTED
            }
        }
    }

    /**
     * The second isolated pair: an API of its own that the target stores at its newest number (N = T), over a pipeline
     * the promoter SEES. Not a row of the API arm, so the promoter's list omits it and its key and every version answer
     * as absent; the author reads it. Asked of the pipeline arm instead, it would appear.
     */
    @Test
    @Order(10)
    fun `an API the target stores at its newest, over a pipeline the promoter sees - absent from the list, by key and for every version`() {
        ensureSeeded()
        val id = seedApi(ISO_STORED, "$P/newer", 3)
        client.javaClass.getMethod("invalidate", String::class.java).invoke(client, WS_NAME)
        val promoter = sessionFor(PROMOTER)
        val key = keyFor(PROMOTER)
        assertSoftly {
            withClue("the pipeline it pins is one the promoter sees") {
                names(getJson("/api/v1/pipelines", promoter).path("data").path("items"), "name") shouldContain "$P/newer"
            }
            withClue("the promoter's list omits it") {
                names(getJson("/api/v1/endpoints", promoter).path("data"), "path").contains(ISO_STORED) shouldBe false
            }
            withClue("by key it is the absent path's answer") {
                refused(tool("endpoints_get", """{"path":"$ISO_STORED"}""", key)) shouldBe true
            }
            withClue("every version answers 404") {
                call("/api/v1/endpoints/$id/versions", promoter).status shouldBe HTTP_NOT_FOUND
                call("/api/v1/endpoints/$id/versions/1", promoter).status shouldBe HTTP_NOT_FOUND
            }
            withClue("its tree answers as the absent API root does, byte for byte") {
                val hiddenTree = call(DependencyTreeQueries.path("api_endpoint", "/api$ISO_STORED", 1), promoter)
                val absentTree = call(DependencyTreeQueries.path("api_endpoint", "/api/lens/v1/nobody_owns_this", 1), promoter)
                hiddenTree.status shouldBe HTTP_NOT_FOUND
                hiddenTree.body.replace(CORRELATION_ID, "") shouldBe absentTree.body.replace(CORRELATION_ID, "")
            }
            withClue("the author lists it - the pair is not vacuous") {
                names(getJson("/api/v1/endpoints", sessionFor(AUTHOR)).path("data"), "path") shouldContain ISO_STORED
            }
        }
    }

    /**
     * The Usage panel, on what the partial RENDERS (one route row per API, the cell `/api` + its path): an admitted
     * pipeline that a listed API and a hidden API both pin shows the promoter the listed one alone and the author both;
     * an admitted pipeline that ONLY a hidden API pins, with no schedule, is the promoter's empty state and the author's row.
     */
    @Test
    @Order(11)
    fun `the Usage panel - the promoter's rows are the listed APIs alone, and a pipeline only a hidden API pins is empty`() {
        ensureSeeded()
        seedApi(USAGE_LISTED, "$P/absent_there", 1)
        seedApi(USAGE_HIDDEN, "$P/absent_there", 1)
        seedApi(USAGE_ONLY_HIDDEN, "$P/pins_hidden", 1)
        client.javaClass.getMethod("invalidate", String::class.java).invoke(client, WS_NAME)
        val promoter = sessionFor(PROMOTER)
        val author = sessionFor(AUTHOR)
        val shared = call("/partials/pipelines/$PIPE_ABSENT/usage", promoter).body
        val sharedAuthor = call("/partials/pipelines/$PIPE_ABSENT/usage", author).body
        val only = call("/partials/pipelines/$PIPE_PINS_HIDDEN/usage", promoter).body
        val onlyAuthor = call("/partials/pipelines/$PIPE_PINS_HIDDEN/usage", author).body
        assertSoftly {
            withClue("the promoter's rows of the shared pipeline: the listed API alone") {
                usageRows(shared) shouldContainExactly listOf("/api$USAGE_LISTED")
                shared.contains(USAGE_HIDDEN) shouldBe false
            }
            withClue("the author's rows of the shared pipeline: both") {
                usageRows(sharedAuthor) shouldContainExactlyInAnyOrder listOf("/api$USAGE_LISTED", "/api$USAGE_HIDDEN")
            }
            withClue("the promoter's partial of the pipeline only a hidden API pins: the empty state") {
                only.contains(NOTHING_DEPENDS) shouldBe true
                usageRows(only) shouldBe emptyList()
                only.contains(USAGE_ONLY_HIDDEN) shouldBe false
            }
            withClue("the author's partial of the same pipeline: the row") {
                usageRows(onlyAuthor) shouldContainExactly listOf("/api$USAGE_ONLY_HIDDEN")
                onlyAuthor.contains(NOTHING_DEPENDS) shouldBe false
            }
        }
    }

    /** The `/api` paths of a Usage partial's route rows, in the rendered order. */
    private fun usageRows(html: String): List<String> = USAGE_ROW.findAll(html).map { it.groupValues[1] }.toList()

    /**
     * An API of its own, seeded after boot: the GET route [path] in the walk's workspace, its version 1 RELEASED pinning
     * [pipeline] at [version], and served. Its id.
     */
    private fun seedApi(
        path: String,
        pipeline: String,
        version: Int,
    ): UUID {
        val id = UUID.randomUUID()
        val owner = USERS.getValue(VIEWER)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    "INSERT INTO published_endpoints (id, workspace_id, path_pattern, pipeline_id, timeout_seconds, description, " +
                        "created_by) SELECT '$id', '$WS_ID', '$path', p.id, 30, 'isolated', '$owner' FROM pipelines p " +
                        "WHERE p.workspace_id = '$WS_ID' AND p.name = '$pipeline'",
                )
                statement.execute(
                    "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, " +
                        "timeout_seconds, description, body_hash, released_at, released_by, created_by) VALUES " +
                        "('$id', 1, 'RELEASED', '$pipeline', $version, 30, 'isolated', 'iso-$path', NOW(), '$owner', '$owner')",
                )
                statement.execute("UPDATE published_endpoints SET current_version = 1 WHERE id = '$id'")
            }
        }
        return id
    }

    @Test
    @Order(12)
    @Suppress("LongMethod")
    fun `with the target unreachable the promoter sees nothing, is told once per window, and the counter moved`() {
        ensureSeeded()
        // A snapshot (#484): the booted application's threads log while the capture is attached.
        val warnings = SnapshotListAppender()
        val logger = LoggerFactory.getLogger(CLIENT_CLASS) as Logger
        logger.addAppender(warnings)
        val unreachableBefore = unreachableCount()
        try {
            stub.stop(0)
            client.javaClass.getMethod("invalidate", String::class.java).invoke(client, WS_NAME)
            val auth = sessionFor(PROMOTER)

            getJson("/api/v1/pipelines", auth).path("data").path("items").size() shouldBe 0
            getJson("/api/v1/templates", auth).path("data").path("items").size() shouldBe 0
            getJson("/api/v1/endpoints", auth).path("data").size() shouldBe 0
            call("/api/v1/pipelines/$PIPE_NEWER", auth).status shouldBe HTTP_NOT_FOUND
            call("/api/v1/templates?name=$T/newer.sql", auth).status shouldBe HTTP_NOT_FOUND
            withClue("the explorer says why, in the promotion page's words") {
                call("/partials/pipelines", auth).body.contains("Could not read the target") shouldBe true
                call("/partials/templates", auth).body.contains("Could not read the target") shouldBe true
            }
            // #554: an unreadable target has no admitted size, so the browser header shows no count at all
            // (before #554 the rail badges read 0 and 0 — a number the reader could not tell from an empty set).
            browserCounts(call("/pipelines", auth).body) shouldBe emptyMap()
            val key = keyFor(PROMOTER)
            toolResult(tool("pipelines_list", "{}", key)).size() shouldBe 0
            refused(tool("pipelines_get", """{"id":"$PIPE_NEWER"}""", key)) shouldBe true
            withClue("never a 502 to a promoter's read: the promotion page is the one place the target's state is an error") {
                call("/promotion", auth).body.contains("Could not read the target") shouldBe true
            }

            // #1354-r2.3 / B:437,487-488: Pages unreachable-target outcomes (after target cache is warm, catalog makes 0 target calls).
            val unreachableBeforePagesCatalog = unreachableCount()
            val sysCatalog = call("/api/system/v1/workspaces/$WS_ID/pages/catalog", auth)
            sysCatalog.status shouldBe HTTP_OK
            sysCatalog.body.contains("single-column@1") shouldBe true
            val uiCatalog = call("/pages-admin/$WS_ID/pages/catalog", auth)
            uiCatalog.status shouldBe HTTP_OK
            unreachableCount() shouldBe unreachableBeforePagesCatalog

            val sysPagesList = getJson("/api/system/v1/workspaces/$WS_ID/pages", auth).path("data")
            sysPagesList.path("items").size() shouldBe 0
            sysPagesList.path("next_cursor").let { it.isMissingNode || it.isNull } shouldBe true
            val sysShapesList = getJson("/api/system/v1/workspaces/$WS_ID/shapes", auth).path("data")
            sysShapesList.path("items").size() shouldBe 0
            sysShapesList.path("next_cursor").let { it.isMissingNode || it.isNull } shouldBe true

            val uiPagesList = call("/pages-admin/$WS_ID/pages", auth)
            uiPagesList.status shouldBe HTTP_OK
            uiPagesList.body.contains("unavailable", ignoreCase = true) shouldBe true
            val uiShapesList = call("/pages-admin/$WS_ID/shapes", auth)
            uiShapesList.status shouldBe HTTP_OK
            uiShapesList.body.contains("unavailable", ignoreCase = true) shouldBe true

            val seededPageId = hiddenPage.address.id
            call("/api/system/v1/workspaces/$WS_ID/pages/$seededPageId", auth).status shouldBe HTTP_NOT_FOUND
            call("/api/system/v1/workspaces/$WS_ID/shapes/$ABSENT_UUID", auth).status shouldBe HTTP_NOT_FOUND
            call("/pages-admin/$WS_ID/pages/$seededPageId", auth).status shouldBe HTTP_NOT_FOUND
            call("/pages-admin/$WS_ID/shapes/$ABSENT_UUID", auth).status shouldBe HTTP_NOT_FOUND
            call(hiddenPage.sample, auth).status shouldBe HTTP_NOT_FOUND

            val treeResp =
                auth(given().port(port))
                    .redirects()
                    .follow(false)
                    .get("/api/system/v1/workspaces/$WS_ID/pages/tree")
                    .then()
                    .extract()
            treeResp.statusCode() shouldBe 503
            treeResp.header("Retry-After") shouldBe "5"
            treeResp.asString().contains("navigation.view.unavailable") shouldBe true
            val searchResp =
                auth(given().port(port))
                    .redirects()
                    .follow(false)
                    .get("/api/system/v1/workspaces/$WS_ID/pages/tree/search?q=a")
                    .then()
                    .extract()
            searchResp.statusCode() shouldBe 503
            searchResp.header("Retry-After") shouldBe "5"
            searchResp.asString().contains("navigation.view.unavailable") shouldBe true

            val warns =
                warnings.events().filter {
                    it.level == Level.WARN &&
                        it.formattedMessage.contains("event=pipeline.promotion.lens_unavailable")
                }
            withClue("one WARN for the whole walk — the failure is cached for the window") { warns.size shouldBe 1 }
            warns.single().formattedMessage.contains("workspace=$WS_NAME") shouldBe true
            withClue("outcome=unreachable moved exactly once") { unreachableCount() shouldBe unreachableBefore + 1 }
        } finally {
            logger.detachAppender(warnings)
        }
    }

    // ------------------------------------------------------------------ the walk

    private data class Route(
        val pattern: String,
        val path: String,
        val handler: String,
    )

    private data class Answer(
        val status: Int,
        val body: String,
        val fingerprint: String,
        /** The response's header names, lower-cased — what #466's no-stamp pin reads. */
        val headerNames: Set<String> = emptySet(),
    )

    /**
     * Every GET route the PROMOTER reaches — the non-public handlers, with well-formed
     * identifiers substituted, minus the promotion RECEIVER family (a server-key route) and
     * minus the routes the interceptor refuses the role (a 403 for every id tells the lens
     * nothing). Read once; the refusal probe is the role walk's job, not this suite's.
     */
    private val hiddenPage by lazy { SavedPageFixture(context).seed(WS_ID, USERS.getValue(AUTHOR)) }
    private val absentPage by lazy { hiddenPage.absent() }

    private fun reachableGetRoutes(): List<Route> =
        handlerPatterns()
            .filterNot { isPublic(it.first) }
            .filterNot { it.first.startsWith(PROMOTION_RECEIVER_PREFIX) }
            .map { (pattern, handler) ->
                Route(pattern, hiddenPage.path(pattern) ?: substitute(pattern, ABSENT_UUID, ABSENT_NAME), handler)
            }.distinct()
            .filter { call(it.path, sessionFor(PROMOTER)).status != HTTP_FORBIDDEN }
            .sortedBy { it.pattern }

    /**
     * The (hidden, absent) path pairs one route yields: for a pipeline route with an `{id}`,
     * one pair per hidden pipeline; for a template route (names travel as `?name=`), one pair
     * per hidden template; for a route with neither, none — it is walked once for the leak
     * check only.
     */
    private fun identifierPairs(route: Route): List<Pair<String, String>> =
        when {
            "{id}" in route.pattern && hiddenPage.path(route.pattern) != null -> {
                listOf(route.path to requireNotNull(absentPage.path(route.pattern)))
            }

            // #875: a tree route names its root in the query; each hidden root of its family against an absent one.
            DependencyTreeQueries.familyOf(route.pattern) != null -> {
                val family = requireNotNull(DependencyTreeQueries.familyOf(route.pattern))
                HIDDEN_TREE_ROOTS[family].orEmpty().map { (key, version) ->
                    DependencyTreeQueries.path(family, key, version) to DependencyTreeQueries.path(family, absentTreeKey(family))
                }
            }

            "{id}" in route.pattern && "pipelines" in route.pattern -> {
                HIDDEN_PIPELINE_IDS.map { substitute(route.pattern, it.toString(), ABSENT_NAME) to route.path }
            }

            "templates" in route.pattern && "{" !in route.pattern -> {
                HIDDEN_TEMPLATES.map { "${route.path}?name=$it&version=1" to "${route.path}?name=$ABSENT_NAME&version=1" }
            }

            else -> {
                emptyList()
            }
        }

    /** #875: a well-formed root of [family] that exists nowhere — the tree differential's control. */
    private fun absentTreeKey(family: String): String =
        when (family) {
            "template" -> "$ABSENT_NAME.sql"
            "api_endpoint" -> "/api/lens/v1/nobody_owns_this"
            "schedule" -> ABSENT_UUID
            else -> ABSENT_NAME
        }

    /** `(pattern, "Class#method")` for every GET handler, off `RequestMappingHandlerMapping` by reflection. */
    private fun handlerPatterns(): List<Pair<String, String>> {
        val mapping = context.getBean("requestMappingHandlerMapping")
        val methods = mapping.javaClass.getMethod("getHandlerMethods").invoke(mapping) as Map<*, *>
        return methods.entries.flatMap { (info, handlerMethod) ->
            val condition = info!!.javaClass.getMethod("getPathPatternsCondition").invoke(info)

            @Suppress("UNCHECKED_CAST")
            val patterns = condition.javaClass.getMethod("getPatternValues").invoke(condition) as Set<String>
            val verbs =
                info.javaClass.getMethod("getMethodsCondition").invoke(info).let { c ->
                    c.javaClass.getMethod("getMethods").invoke(c) as Set<*>
                }
            val isGet = verbs.isEmpty() || verbs.any { (it as Enum<*>).name == "GET" }
            val method = handlerMethod!!.javaClass.getMethod("getMethod").invoke(handlerMethod) as java.lang.reflect.Method
            val beanType = handlerMethod.javaClass.getMethod("getBeanType").invoke(handlerMethod) as Class<*>
            if (isGet) patterns.map { it to "${beanType.simpleName}#${method.name}" } else emptyList()
        }
    }

    private val publicPatterns: List<String> by lazy {
        val type = Class.forName("co.datapipelines.auth.PublicPaths")
        val instance = type.getField("INSTANCE").get(null)

        @Suppress("UNCHECKED_CAST")
        type.getMethod("getPATTERNS").invoke(instance) as List<String>
    }

    private val antMatcher = AntPathMatcher()

    private fun isPublic(pattern: String): Boolean =
        pattern == "/" || publicPatterns.any { antMatcher.match(it, substitute(pattern, ABSENT_UUID, ABSENT_NAME)) }

    private fun substitute(
        pattern: String,
        id: String,
        name: String,
    ): String =
        VARIABLE_PATTERN
            .replace(pattern) { match ->
                when (val variable = match.groupValues[1].substringBefore(':')) {
                    "version" -> "1"
                    "nodeId" -> "n1"
                    "name", "templateName" -> name
                    "workspaceId" -> WS_ID
                    "workspace" -> "no-such-workspace"
                    else -> if (variable.lowercase().endsWith("id")) id else "nobody-owns-this"
                }
            }.replace("/**", "/x")
            .replace("*", "x")

    /**
     * One probe. A `429` is the per-user limiter (rest-api §12: 100 requests/second), never a
     * lens verdict — this walk fires every route twice, back to back, on one principal, and a
     * runner with the JVM to itself outruns that budget (CI on `77ed6a4a`, one fork: `GET
     * /api/v1/templates?name=… -> 404, but the NONEXISTENT id gives 429`, the one failure of
     * 390). The one retry waits out the second the budget is counted in, exactly as
     * `WorkspaceIsolationSweepTest.call` does since 188's gate saw the same shape; a second
     * `429` is returned as-is and fails the differential, as any real refusal should.
     */
    private fun call(
        path: String,
        authenticate: (RequestSpecification) -> RequestSpecification,
    ): Answer {
        val first = callOnce(path, authenticate)
        if (first.status != RATE_LIMITED) return first
        Thread.sleep(RATE_LIMIT_WINDOW_MS)
        return callOnce(path, authenticate)
    }

    private fun callOnce(
        path: String,
        authenticate: (RequestSpecification) -> RequestSpecification,
    ): Answer {
        val response =
            authenticate(given().port(port))
                .redirects()
                .follow(false)
                .cookie(CSRF_COOKIE, CSRF)
                .header(CSRF_HEADER, CSRF)
                .`when`()
                .get(path)
                .then()
                .extract()
        val body = response.asString()
        val headerNames = response.headers().asList().mapTo(HashSet()) { it.name.lowercase() }
        return Answer(response.statusCode(), body, fingerprint(body, path), headerNames)
    }

    /**
     * The body with the identifiers the request carried and the correlation id removed — what
     * is left is CONTENT. Only the whole identifiers are stripped, never the path's segments:
     * a page that ignores the identifier (the templates page ignores `?name=`) still renders
     * the visible tree, and stripping `lt` from one side would make two identical pages differ.
     */
    private fun fingerprint(
        body: String,
        @Suppress("UNUSED_PARAMETER") path: String,
    ): String {
        var text = body
        (HIDDEN_TOKENS + ABSENT_UUID + ABSENT_NAME).forEach { token -> text = text.replace(token, "") }
        return text.replace(CORRELATION_ID, "").trim()
    }

    private fun getJson(
        path: String,
        authenticate: (RequestSpecification) -> RequestSpecification,
    ): JsonNode {
        val answer = call(path, authenticate)
        withClue("GET $path -> ${answer.status} ${answer.body.take(LEAK_EXCERPT)}") { answer.status shouldBe HTTP_OK }
        return MAPPER.readTree(answer.body)
    }

    private fun names(
        node: JsonNode,
        field: String,
    ): List<String> = node.map { it.path(field).asText() }

    private fun statNumber(html: String): Int =
        checkNotNull(STAT.find(html)) {
            "no stat tile in: ${html.take(LEAK_EXCERPT)}"
        }.groupValues[1].toInt()

    /** #554: the resource browser header's admitted count per family (one span per family, the inactive ones hidden). */
    private fun browserCounts(html: String): Map<String, Int> =
        BROWSER_COUNT.findAll(html).associate { match -> match.groupValues[1] to match.groupValues[2].toInt() }

    private fun tool(
        tool: String,
        arguments: String,
        key: String,
    ): String = mcp("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""", key)

    private fun mcp(
        request: String,
        key: String,
    ): String =
        given()
            .port(port)
            .header(API_KEY_HEADER, key)
            .contentType(ContentType.JSON)
            .accept("application/json, text/event-stream")
            .body(request)
            .`when`()
            .post("/mcp")
            .then()
            .extract()
            .asString()

    /** The tool's structured result, parsed out of the SSE-or-JSON envelope's first text content. */
    private fun toolResult(body: String): JsonNode {
        val json = MAPPER.readTree(body.substringAfter("data:").trim().ifEmpty { body })
        val text =
            json
                .path("result")
                .path("content")
                .firstOrNull()
                ?.path("text")
                ?.asText()
        checkNotNull(text) { "no tool result in: ${body.take(LEAK_EXCERPT)}" }
        return MAPPER.readTree(text)
    }

    private fun refused(body: String): Boolean = body.contains("not_found") || body.contains("\"isError\":true")

    /** `datapipelines.promotion.lens.inventory{outcome=unreachable}` off the context's registry, by reflection (see [client]). */
    private fun unreachableCount(): Double {
        val registry = context.getBean(Class.forName("io.micrometer.core.instrument.MeterRegistry"))
        val search = registry.javaClass.getMethod("find", String::class.java).invoke(registry, LENS_INVENTORY_METRIC)
        val tagged = search.javaClass.getMethod("tag", String::class.java, String::class.java).invoke(search, "outcome", "unreachable")
        val counter = tagged.javaClass.getMethod("counter").invoke(tagged) ?: return 0.0
        return counter.javaClass.getMethod("count").invoke(counter) as Double
    }

    private fun sessionFor(role: String): (RequestSpecification) -> RequestSpecification =
        { spec -> spec.cookie(SESSION_COOKIE, sessionJwt(USERS.getValue(role), "$role@lenswalk.test")) }

    private fun keyHeaderFor(role: String): (RequestSpecification) -> RequestSpecification =
        { spec -> spec.header(API_KEY_HEADER, keyFor(role)) }

    private fun keyFor(role: String): String = KEYS.getValue(role).plaintext

    companion object {
        /**
         * #598a — a family home's numbers as `overviewNumbers` reads them (#599: every family's): the total, the
         * four lifecycle parts and every maturity cell ("bin:part"), each 0 unless named, so a cell the page adds or
         * drops is a difference. #598b: and the activity chart's — the actively developed headline (`active`) and
         * each part summed over the twelve weeks (`activity:released`), sums because the seed's week is whatever
         * week the suite runs in.
         */
        private fun lifecycleCharts(vararg nonZero: Pair<String, Int>): Map<String, Int> =
            (
                listOf("total", "in-development", "live", "live-changes", "retired", "active", "activity:released", "activity:created") +
                    listOf("r0", "r1", "r2-3", "r4-9", "r10").flatMap { bin -> listOf("$bin:no-draft", "$bin:draft-open") }
            ).associateWith { 0 } + nonZero

        /** #599 — a home through the promoter's lens: [count] Live objects with one release each, created in the twelve weeks, no draft. */
        private fun releasesOnly(count: Int): Map<String, Int> =
            lifecycleCharts(
                "total" to count,
                "live" to count,
                "r1:no-draft" to count,
                "activity:released" to count,
                "activity:created" to count,
            )

        /**
         * #599 — a seeded object family's home for the viewer: `draft_only` In development, two Live (one hidden
         * from the promoter), `newer` Live with changes; three releases, four objects, two drafts written now.
         */
        private val FOUR_SEEDED: Map<String, Int> =
            lifecycleCharts(
                "total" to 4,
                "in-development" to 1,
                "live" to 2,
                "live-changes" to 1,
                "r0:draft-open" to 1,
                "r1:no-draft" to 2,
                "r1:draft-open" to 1,
                "activity:released" to 3,
                "activity:created" to 4,
                "active" to 2,
            )

        private const val SESSION_COOKIE = "dp_session"
        private const val CSRF_COOKIE = "dp_csrf"
        private const val CSRF_HEADER = "DP-CSRF-Token"
        private const val CSRF = "lenswalk-csrf"
        private const val API_KEY_HEADER = "DP-API-Key"
        private const val SECRET_BYTES = 32
        private const val HTTP_OK = 200
        private const val HTTP_CREATED = 201
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val LEAK_EXCERPT = 240
        private const val PROMOTION_RECEIVER_PREFIX = "/api/v1/promotion/"
        private const val CLIENT_CLASS = "co.datapipelines.web.pipelines.PromotionTargetClient"
        private const val LENS_INVENTORY_METRIC = "datapipelines.promotion.lens.inventory"
        private const val ABSENT_UUID = "0d0e0000-0000-0000-0000-0000000000ff"
        private const val ABSENT_VERSION = 9
        private const val ABSENT_NAME = "nobody/owns_this"
        private val SUCCESS = 200..299
        private val MAPPER = ObjectMapper()
        private val VARIABLE_PATTERN = Regex("\\{([^}]+)\\}")
        private val CORRELATION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val STAT = Regex("app-stat-v\">(\\d+)<")
        private val BROWSER_COUNT = Regex("class=\"app-browser-count\" data-browser-family=\"([a-z-]+)\"[^>]*><span>(\\d+)</span>")
        private val TREE_FAMILIES = setOf("pipelines", "templates")

        /**
         * #556 — one overview count (`data-count`) and one lifecycle bar (`data-bar`) with its number;
         * #638: a count is a strip cell (`dd`) or a foot cell (`b`, Retired's carries a title).
         */
        private val OVERVIEW_COUNT =
            Regex(
                """data-count="([a-z-]+)"[^>]*>.*?<(?:dd|b) class="app-overview-count-v">(\d+)</(?:dd|b)>""",
                RegexOption.DOT_MATCHES_ALL,
            )
        private val OVERVIEW_BAR =
            Regex(
                """data-bar="(draft|released|released-with-draft|discarded)" data-tone="[a-z]+">.*?""" +
                    """<span class="app-overview-bar-v">(\d+)</span>""",
                RegexOption.DOT_MATCHES_ALL,
            )

        /** #598a — one hidden-table row and one part's cell in it; #638: the cells no chart states on its own. */
        private val DERIVED_CELLS = setOf("total", "value")
        private val STACKED_ROW = Regex("""<tr data-row="([a-z0-9-]+)"[^>]*>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
        private val STACKED_CELL = Regex("""data-part="([a-z-]+)"[^>]*>(\d+)</td>""")

        /** #599 — Continue your work's drafts row and its sentence. */
        private val DRAFTS_TASK = Regex("""data-task="drafts">.*?<small>([^<]*)</small>""", RegexOption.DOT_MATCHES_ALL)

        /**
         * Floors, not targets — the 2026-09-21 walk: 57 promoter-reachable GET routes, 57
         * hidden/absent pairs per credential. A walk well under these is a broken scan.
         */
        private const val MINIMUM_ROUTES = 30
        private const val RATE_LIMITED = 429

        /** The limiter counts per epoch second; a little past one second is always a fresh window. */
        private const val RATE_LIMIT_WINDOW_MS = 1_100L
        private const val MINIMUM_PAIRS = 15

        private const val PROMOTER = "promoter"
        private const val AUTHOR = "author"
        private const val VIEWER = "viewer"
        private const val WS_ID = "abc00000-0000-0000-0000-000000000178"
        private const val WS_NAME = "lenswalk"

        /** Pipeline names under one folder, template ids under another, so a leak check on either family cannot match the other. */
        private const val P = "lp"
        private const val T = "lt"
        private val SERVER_KEY = "lens-sweep-" + UUID.randomUUID()

        private val PIPE_DRAFT_ONLY: UUID = UUID.fromString("1a000000-0000-0000-0000-000000000178")
        private val PIPE_ON_TARGET: UUID = UUID.fromString("1b000000-0000-0000-0000-000000000178")
        private val PIPE_BEHIND: UUID = UUID.fromString("1c000000-0000-0000-0000-000000000178")
        private val PIPE_NEWER: UUID = UUID.fromString("1d000000-0000-0000-0000-000000000178")
        private val PIPE_ABSENT: UUID = UUID.fromString("1e000000-0000-0000-0000-000000000178")

        /** #344 — VISIBLE (released, absent on the target), pinning the HIDDEN `lt/behind.sql@1`. */
        private val PIPE_PINS_HIDDEN: UUID = UUID.fromString("1f000000-0000-0000-0000-000000000178")

        /** #523 §E test 8 — released 1 and 2 on the source, its pointer switched back to 1; the stub target stores 1. */
        private val PIPE_SWITCHED_BACK: UUID = UUID.fromString("2a000000-0000-0000-0000-000000000523")
        private val HIDDEN_PIPELINE_IDS = listOf(PIPE_DRAFT_ONLY, PIPE_ON_TARGET, PIPE_BEHIND)
        private val HIDDEN_PIPELINES = listOf("$P/draft_only", "$P/on_target_same", "$P/behind")
        private val VISIBLE_PIPELINES = listOf("$P/absent_there", "$P/newer", "$P/pins_hidden")
        private val HIDDEN_TEMPLATES = listOf("$T/draft_only.sql", "$T/on_target_same.sql", "$T/behind.sql")
        private val VISIBLE_TEMPLATES = listOf("$T/absent_there.sql", "$T/newer.sql")

        /**
         * #599 — the three object families the homes read, one root each. Two of each family are visible (released,
         * absent on the target, one with a pending DRAFT); `draft_only` is hidden by having no release; the fourth by
         * the target holding it at the same hash (`on_target_same`), or — a visualization — by being pinned only by a
         * hidden dashboard (`only_hidden_pin`). The dashboards' admitted names are not the visualizations'.
         */
        private const val S = "ls"
        private const val D = "ld"
        private const val V = "lv"
        private val VISIBLE_SETS = listOf("$S/absent_there", "$S/newer")
        private val HIDDEN_SETS = listOf("$S/draft_only", "$S/on_target_same")
        private val VISIBLE_DASHBOARDS = listOf("$D/absent_there", "$D/newer")
        private val HIDDEN_DASHBOARDS = listOf("$D/draft_only", "$D/on_target_same")
        private val VISIBLE_VISUALIZATIONS = listOf("$V/absent_there", "$V/newer", "$V/only_hidden_pin")
        private val HIDDEN_VISUALIZATIONS = listOf("$V/draft_only")
        private const val HIDDEN_ENDPOINT = "/lens/v1/hidden_behind"
        private const val VISIBLE_ENDPOINT = "/lens/v1/visible_newer"

        /** The API arm's isolated pairs and the Usage panel's APIs (Orders 9 to 11): objects no other method reads. */
        private const val ISO_ADMITTED = "/lens/v1/iso_admitted"
        private const val ISO_STORED = "/lens/v1/iso_stored"
        private const val USAGE_LISTED = "/lens/v1/usage_listed"
        private const val USAGE_HIDDEN = "/lens/v1/usage_hidden"
        private const val USAGE_ONLY_HIDDEN = "/lens/v1/usage_only_hidden"
        private const val NOTHING_DEPENDS = "Nothing depends on this pipeline"

        /** One route row of the Usage partial: its `/api` path cell. */
        private val USAGE_ROW = Regex("<td class=\"u-mono\">(/api/[^<]*)</td>")

        /**
         * #875: every seeded root the lens hides, by tree family, at the version its row holds — test 1 pairs each with an
         * absent root. Schedules are authored by test 7 (no SQL seed carries one); a datasource has no lens.
         */
        private val HIDDEN_TREE_ROOTS: Map<String, List<Pair<String, Int>>> =
            mapOf(
                "pipeline" to listOf("$P/draft_only" to 1, "$P/on_target_same" to 2, "$P/behind" to 1),
                "template" to listOf("$T/draft_only.sql" to 1, "$T/on_target_same.sql" to 2, "$T/behind.sql" to 1),
                "parameter_set" to listOf("$S/draft_only" to 1, "$S/on_target_same" to 1),
                "visualization" to listOf("$V/draft_only" to 1),
                "dashboard" to listOf("$D/draft_only" to 1, "$D/on_target_same" to 1),
                "api_endpoint" to listOf("/api$HIDDEN_ENDPOINT" to 1),
            )

        /** #875: one admitted root per lensed artifact family, at its released version — each must answer its tree. */
        private val VISIBLE_TREE_ROOTS: Map<String, Pair<String, Int>> =
            mapOf(
                "pipeline" to ("$P/newer" to 3),
                "template" to ("$T/newer.sql" to 3),
                "parameter_set" to ("$S/absent_there" to 1),
                "visualization" to ("$V/absent_there" to 1),
                "dashboard" to ("$D/absent_there" to 1),
                "api_endpoint" to ("/api$VISIBLE_ENDPOINT" to 1),
            )

        /** Everything a promoter's answer must never carry: the hidden names, ids and the hidden endpoint's path. */
        private val HIDDEN_TOKENS: List<String> =
            HIDDEN_PIPELINES + HIDDEN_TEMPLATES + HIDDEN_PIPELINE_IDS.map { it.toString() } + HIDDEN_ENDPOINT + DRAFT_MARKER

        private val USERS: Map<String, String> =
            mapOf(
                VIEWER to "0a000000-0000-0000-0000-000000000178",
                AUTHOR to "0b000000-0000-0000-0000-000000000178",
                PROMOTER to "0c000000-0000-0000-0000-000000000178",
            )

        /** The keys' own `service` identities (keys v2 A13). */
        private const val PROMOTER_KEY_IDENTITY = "5e000000-0000-0000-0000-000000000178"
        private const val AUTHOR_KEY_IDENTITY = "5e000000-0000-0000-0000-000000000179"

        /**
         * Keys v2 (A13/A15): no viewer key exists — the lens CONTRAST key is an author-role key
         * (author is not lensed), and the lens key is a promoter-role key, the one lensed role.
         */
        private val KEYS: Map<String, E2eAuth.SeededKey> =
            mapOf(
                PROMOTER to E2eAuth.generateKey("promoter-lens-key", ownerId = PROMOTER_KEY_IDENTITY),
                AUTHOR to E2eAuth.generateKey("author-lens-key", ownerId = AUTHOR_KEY_IDENTITY),
            )

        private val random = SecureRandom()
        private val jwtSecret: String = Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

        /** The stub higher environment: §18.1's inventory for the seeded workspace, every request logged. */
        private val stubRequests = CopyOnWriteArrayList<String>()
        private val stub: HttpServer by lazy {
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server ->
                server.createContext("/api/v1/promotion/inventory") { exchange ->
                    stubRequests += exchange.requestURI.toString()
                    val bytes = inventory().toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                server.start()
            }
        }

        /** One leaf of [seedListingRule] in every family, each released at 1 with its pointer set. */
        private fun seedListingLeaf(
            statement: java.sql.Statement,
            owner: String,
            leaf: String,
        ) {
            val pipeline = UUID.randomUUID()
            statement.execute(
                "INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version) VALUES " +
                    "('$pipeline', '$P/$leaf', '$leaf', '', '$owner', '$WS_ID', 1)",
            )
            statement.execute(
                "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, " +
                    "released_at) VALUES ('$pipeline', 1, '$PIPELINE_BODY'::jsonb, 'hash-$leaf', 'RELEASED', " +
                    "'$owner', '$owner', NOW())",
            )
            val template = UUID.randomUUID()
            statement.execute(
                "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                    "VALUES ('$template', '$T/$leaf.sql', '$leaf', '', 1, '$WS_ID', '$owner')",
            )
            statement.execute(
                "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, " +
                    "body_hash, status, created_by, released_by, released_at) VALUES ('$template', 1, 'freemarker', " +
                    "'POSTGRES', FALSE, '[]'::jsonb, 'SELECT 1', 'thash-$leaf', 'RELEASED', '$owner', '$owner', NOW())",
            )
            seedObjects(statement, owner, "parameter_set", listOf(Seeded("$S/$leaf", 1, mapOf(1 to "RELEASED"), SET_BODY)))
            seedObjects(
                statement,
                owner,
                "visualization",
                listOf(Seeded("$V/$leaf", 1, mapOf(1 to "RELEASED"), VISUALIZATION_BODY)),
            )
            seedObjects(
                statement,
                owner,
                "dashboard",
                listOf(Seeded("$D/$leaf", 1, mapOf(1 to "RELEASED"), dashboardBody(listOf("$V/absent_there")))),
            )
        }

        /**
         * #523 §E — the listing rule's objects (test 8): per family `r2a_sibling` (released, pointer set) and
         * `r2a_pointerless` (released, then its pointer set to NULL by SQL — no route does that), a visualization the stub
         * stores at its newest release, and a dashboard sourcing the hidden `lp/on_target_same`.
         */
        fun seedListingRule() {
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                // Closing the connection closes the statement.
                val statement = connection.createStatement()
                val owner = USERS.getValue(VIEWER)
                listOf("r2a_sibling", "r2a_pointerless").forEach { leaf -> seedListingLeaf(statement, owner, leaf) }
                // A pipeline whose pointer was switched back to 1 after 2 was released; the target stores 1 (T = 1, its
                // pointer 1): N 2 > T 1 lists it, though its pointer is not above the target's.
                statement.execute(
                    "INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version) VALUES " +
                        "('$PIPE_SWITCHED_BACK', '$P/r2a_switched_back', 'r2a_switched_back', '', '$owner', '$WS_ID', 1)",
                )
                listOf(1, 2).forEach { version ->
                    statement.execute(
                        "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, " +
                            "released_at) VALUES ('$PIPE_SWITCHED_BACK', $version, '$PIPELINE_BODY'::jsonb, " +
                            "'hash-r2a_switched_back-$version', 'RELEASED', '$owner', '$owner', NOW())",
                    )
                }
                seedObjects(
                    statement,
                    owner,
                    "visualization",
                    listOf(Seeded("$V/r2a_on_target", 1, mapOf(1 to "RELEASED"), VISUALIZATION_BODY)),
                )
                val overHidden = dashboardBody(listOf("$V/absent_there")).replace("$P/absent_there", "$P/on_target_same")
                seedObjects(
                    statement,
                    owner,
                    "dashboard",
                    listOf(Seeded("$D/r2a_sources_hidden", 1, mapOf(1 to "RELEASED"), overHidden)),
                )
                // The pointer, set to NULL AFTER the release: the release stays, nothing names it as served.
                val pointerless =
                    listOf("pipelines" to P, "templates" to T, "parameter_sets" to S, "visualizations" to V, "dashboards" to D)
                pointerless.forEach { (table, root) ->
                    val name = if (table == "templates") "$root/r2a_pointerless.sql" else "$root/r2a_pointerless"
                    statement.execute("UPDATE $table SET current_version = NULL WHERE workspace_id = '$WS_ID' AND name = '$name'")
                }
            }
        }

        /** Test 8's families: the wire word, then its REST list, the member naming an item, and its root. */
        private val LISTED_FAMILIES: List<Pair<String, ListSurface>> =
            listOf(
                "pipeline" to ListSurface("/api/v1/pipelines", "name", P),
                "template" to ListSurface("/api/v1/templates", "id", T, ".sql"),
                "parameter_set" to ListSurface("/api/v1/parameter-sets", "name", S),
                "visualization" to ListSurface("/api/v1/visualizations", "name", V),
                "dashboard" to ListSurface("/api/v1/dashboards", "name", D),
            )

        /**
         * What the stub target stores (§A's `stored_releases`): `on_target_same` at its newest release (N = T), `behind`
         * AHEAD of us, `newer` behind us — pipelines and templates; the parameter set, the dashboard and test 8's
         * visualization at N = T, read from the source once they exist. `draft_only` and `absent_there` are unknown to it.
         */
        private fun stubRows(): List<PromotionStubInventory.Row> {
            val fixed =
                listOf(
                    PromotionStubInventory.Row("pipeline", PIPE_ON_TARGET.toString(), "$P/on_target_same", 2, "hash-same"),
                    PromotionStubInventory.Row("pipeline", PIPE_BEHIND.toString(), "$P/behind", 5, "hash-theirs"),
                    PromotionStubInventory.Row("pipeline", PIPE_NEWER.toString(), "$P/newer", 2, "hash-old"),
                    PromotionStubInventory.Row("template", "$T/on_target_same.sql", "$T/on_target_same.sql", 2, "thash-same"),
                    PromotionStubInventory.Row("template", "$T/behind.sql", "$T/behind.sql", 5, "thash-theirs"),
                    PromotionStubInventory.Row("template", "$T/newer.sql", "$T/newer.sql", 2, "thash-old"),
                    PromotionStubInventory.Row(
                        "pipeline",
                        PIPE_SWITCHED_BACK.toString(),
                        "$P/r2a_switched_back",
                        1,
                        "hash-r2a_switched_back-1",
                    ),
                )
            val connect = { DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password) }
            val atNewest =
                listOf("parameter_set" to "$S/on_target_same", "dashboard" to "$D/on_target_same", "visualization" to "$V/r2a_on_target")
                    .mapNotNull { (family, name) ->
                        runCatching { PromotionStubInventory.rowOf(connect, WS_NAME, family, name) }.getOrNull()
                    }
            return fixed + atNewest
        }

        /**
         * The stub's answer: the lists it answered before #523, then `promotion_steps` 2, [stubRows] and [stubEndpoints] —
         * a level-2 target, so an API is a row by the same rule as the five families.
         */
        private fun inventory(): String =
            PromotionStubInventory.document(WS_NAME, OLDER_LISTS, stubRows(), promotionSteps = 2, endpoints = stubEndpoints())

        /**
         * The APIs the stub stores: the hidden API at its newest released number and hash (N = T, so it is not a row). The
         * visible API has no stub row (T = 0), so its released version is newer than what the target stores.
         */
        private fun stubEndpoints(): List<PromotionStubInventory.EndpointRow> {
            val connect = { DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password) }
            // The APIs of the later methods are stored once those methods seed them; before that they have no row.
            return listOf(HIDDEN_ENDPOINT, ISO_STORED, USAGE_HIDDEN, USAGE_ONLY_HIDDEN).mapNotNull { path ->
                runCatching { PromotionStubInventory.endpointRowOf(connect, WS_NAME, path) }.getOrNull()
            }
        }

        /** The lists the stub answered before #523 (§18.1's level-0 inventory), kept as they were. */
        private val OLDER_LISTS =
            """"pipelines":[{"name":"$P/on_target_same","current_version":2,"body_hash":"hash-same"},""" +
                """{"name":"$P/behind","current_version":5,"body_hash":"hash-theirs"},""" +
                """{"name":"$P/newer","current_version":2,"body_hash":"hash-old"}],""" +
                """"templates":[{"name":"$T/on_target_same.sql","current_version":2,"body_hash":"thash-same"},""" +
                """{"name":"$T/behind.sql","current_version":5,"body_hash":"thash-theirs"},""" +
                """{"name":"$T/newer.sql","current_version":2,"body_hash":"thash-old"}],"datasources":[],""" +
                """"parameter_sets":[{"name":"$S/on_target_same","current_version":1,"body_hash":"$S/on_target_same@1"}],""" +
                """"dashboards":[{"name":"$D/on_target_same","current_version":1,"body_hash":"$D/on_target_same@1"}]"""

        private const val PIPELINE_BODY =
            """{"schema_version":1,"name":"lens","display_name":"Lens","description":"",""" +
                """"nodes":[{"id":"n1","type":"DQL","source":"tempdb","template":{"id":"lt/newer.sql","version":3}}]}"""

        /** #344 — the visible `lp/pins_hidden`'s release: its one node pins the HIDDEN `lt/behind.sql@1`. */
        private const val PINS_HIDDEN_BODY =
            """{"schema_version":1,"name":"lens","display_name":"Lens","description":"",""" +
                """"nodes":[{"id":"n1","type":"DQL","source":"tempdb","template":{"id":"lt/behind.sql","version":1}}]}"""

        /** A visible object's pending DRAFT: its body carries this marker, which no promoter answer may contain. */
        private const val DRAFT_MARKER = "draft_marker_178_never_shown"

        /**
         * The visible pipeline's DRAFT (v4): `n1` pins the DRAFT template version (v4, whose SQL
         * is the marker — the node-SQL partial must render the RELEASE's `n1` instead), and `n2`
         * pins the released template v3, so `templates_used_by v3` carries a DRAFT pipeline pin
         * the lens must drop (178b).
         */
        private const val DRAFT_BODY =
            """{"schema_version":1,"name":"lens","display_name":"$DRAFT_MARKER","description":"$DRAFT_MARKER",""" +
                """"nodes":[{"id":"n1","type":"DQL","source":"tempdb","template":{"id":"lt/newer.sql","version":4}},""" +
                """{"id":"n2","type":"DQL","source":"tempdb","template":{"id":"lt/newer.sql","version":3},"depends_on":["n1"]}]}"""

        private fun sessionJwt(
            userId: String,
            email: String,
        ): String = E2eSession.jwt(jwtSecret, userId, email, workspace = WS_NAME)

        private var seeded = false

        fun ensureSeeded() {
            if (seeded) return
            seeded = true
            E2eClean.beforeSeeding()
            DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
                connection.createStatement().use { statement ->
                    seedPrincipals(statement)
                    val owner = USERS.getValue(VIEWER)
                    seedPipelines(statement, owner)
                    seedTemplates(statement, owner)
                    seedEndpoints(statement, owner)
                    seedObjectFamilies(statement, owner)
                }
                seedKeys(connection)
            }
        }

        private fun seedPrincipals(statement: java.sql.Statement) {
            statement.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$WS_ID', '$WS_NAME', 'Lens Walk')")
            USERS.forEach { (role, id) ->
                statement.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                            "('$id', '$role@lenswalk.test', '$role', 'test', '$role-lens-sub', TRUE, FALSE)",
                    ),
                )
                statement.execute("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WS_ID', '$id', '$role')")
            }
        }

        /** Pipelines: one row per clause of §10.2. `current_version` is the pointer; NULL for the draft-only one (D55). */
        private fun seedPipelines(
            statement: java.sql.Statement,
            owner: String,
        ) {
            statement.execute(
                """
                INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version) VALUES
                    ('$PIPE_DRAFT_ONLY', '$P/draft_only', 'Draft only', '', '$owner', '$WS_ID', NULL),
                    ('$PIPE_ON_TARGET', '$P/on_target_same', 'On target', '', '$owner', '$WS_ID', 2),
                    ('$PIPE_BEHIND', '$P/behind', 'Behind', '', '$owner', '$WS_ID', 1),
                    ('$PIPE_NEWER', '$P/newer', 'Newer', '', '$owner', '$WS_ID', 3),
                    ('$PIPE_ABSENT', '$P/absent_there', 'Absent there', '', '$owner', '$WS_ID', 1),
                    ('$PIPE_PINS_HIDDEN', '$P/pins_hidden', 'Pins hidden', '', '$owner', '$WS_ID', 1)
                """.trimIndent(),
            )
            statement.execute(
                """
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at) VALUES
                    ('$PIPE_DRAFT_ONLY', 1, '$PIPELINE_BODY'::jsonb, 'hash-draft', 'DRAFT', '$owner', NULL, NULL),
                    ('$PIPE_ON_TARGET', 2, '$PIPELINE_BODY'::jsonb, 'hash-same', 'RELEASED', '$owner', '$owner', NOW()),
                    ('$PIPE_BEHIND', 1, '$PIPELINE_BODY'::jsonb, 'hash-ours', 'RELEASED', '$owner', '$owner', NOW()),
                    ('$PIPE_NEWER', 3, '$PIPELINE_BODY'::jsonb, 'hash-new', 'RELEASED', '$owner', '$owner', NOW()),
                    ('$PIPE_ABSENT', 1, '$PIPELINE_BODY'::jsonb, 'hash-absent', 'RELEASED', '$owner', '$owner', NOW()),
                    ('$PIPE_NEWER', 4, '$DRAFT_BODY'::jsonb, 'hash-new-draft', 'DRAFT', '$owner', NULL, NULL),
                    ('$PIPE_PINS_HIDDEN', 1, '$PINS_HIDDEN_BODY'::jsonb, 'hash-pins-hidden', 'RELEASED', '$owner', '$owner', NOW())
                """.trimIndent(),
            )
        }

        /** Templates: the same five clauses. `templates.id` is the surrogate, `name` the human id. */
        private fun seedTemplates(
            statement: java.sql.Statement,
            owner: String,
        ) {
            val templateIds = (HIDDEN_TEMPLATES + VISIBLE_TEMPLATES).associateWith { UUID.randomUUID() }
            val currentVersions =
                mapOf(
                    "$T/draft_only.sql" to null,
                    "$T/on_target_same.sql" to 2,
                    "$T/behind.sql" to 1,
                    "$T/newer.sql" to 3,
                    "$T/absent_there.sql" to 1,
                )
            val hashes =
                mapOf(
                    "$T/draft_only.sql" to "thash-draft",
                    "$T/on_target_same.sql" to "thash-same",
                    "$T/behind.sql" to "thash-ours",
                    "$T/newer.sql" to "thash-new",
                    "$T/absent_there.sql" to "thash-absent",
                )
            templateIds.forEach { (name, id) ->
                val current = currentVersions.getValue(name)
                statement.execute(
                    "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                        "VALUES ('$id', '$name', '$name', '', ${current ?: "NULL"}, '$WS_ID', '$owner')",
                )
                val version = current ?: 1
                val status = if (current == null) "DRAFT" else "RELEASED"
                val released = if (current == null) "NULL, NULL" else "'$owner', NOW()"
                val hash = hashes.getValue(name)
                statement.execute(
                    "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, " +
                        "body_hash, status, created_by, released_by, released_at) VALUES " +
                        "('$id', $version, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, 'SELECT 1', '$hash', " +
                        "'$status', '$owner', $released)",
                )
                // The visible `newer` template also carries a pending DRAFT (v4) — a promoter must
                // never see its body, its pointer or its version row.
                if (name == "$T/newer.sql") {
                    statement.execute(
                        "INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json, body, " +
                            "body_hash, status, created_by, released_by, released_at) VALUES " +
                            "('$id', 4, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, 'SELECT $DRAFT_MARKER', 'thash-new-draft', " +
                            "'DRAFT', '$owner', NULL, NULL)",
                    )
                }
            }
        }

        /** #599 — one seeded object: its released pointer, its version rows (version to status) and the body each carries. */
        private class Seeded(
            val name: String,
            val current: Int?,
            val versions: Map<Int, String>,
            val body: String,
        )

        /**
         * #599 — the parameter sets, visualizations and dashboards the homes read ([S], [V], [D]). Every row's hash
         * is `name@version`, which is what the stub target holds for the `on_target_same` objects. The visible
         * dashboards source the visible `lp/absent_there` and pin the visible visualizations; the hidden one pins
         * `lv/only_hidden_pin`, which nothing admitted pins.
         */
        private fun seedObjectFamilies(
            statement: java.sql.Statement,
            owner: String,
        ) {
            seedObjects(statement, owner, "parameter_set", fourOf(S, "on_target_same") { SET_BODY })
            seedObjects(statement, owner, "visualization", fourOf(V, "only_hidden_pin") { VISUALIZATION_BODY })
            val pins =
                mapOf(
                    "$D/draft_only" to listOf("$V/draft_only"),
                    "$D/absent_there" to listOf("$V/absent_there", "$V/newer"),
                    "$D/newer" to listOf("$V/absent_there"),
                    "$D/on_target_same" to listOf("$V/only_hidden_pin"),
                )
            seedObjects(statement, owner, "dashboard", fourOf(D, "on_target_same") { name -> dashboardBody(pins.getValue(name)) })
        }

        /** `draft_only` (no release), `absent_there` (released), `newer` (released, a DRAFT pending) and one more released. */
        private fun fourOf(
            root: String,
            fourth: String,
            body: (String) -> String,
        ): List<Seeded> =
            listOf(
                Seeded("$root/draft_only", null, mapOf(1 to "DRAFT"), body("$root/draft_only")),
                Seeded("$root/absent_there", 1, mapOf(1 to "RELEASED"), body("$root/absent_there")),
                Seeded("$root/newer", 1, mapOf(1 to "RELEASED", 2 to "DRAFT"), body("$root/newer")),
                Seeded("$root/$fourth", 1, mapOf(1 to "RELEASED"), body("$root/$fourth")),
            )

        private fun seedObjects(
            statement: java.sql.Statement,
            owner: String,
            table: String,
            seeds: List<Seeded>,
        ) {
            seeds.forEach { seed ->
                val id = UUID.randomUUID()
                statement.execute(
                    "INSERT INTO ${table}s (id, workspace_id, name, display_name, description, current_version, created_by) " +
                        "VALUES ('$id', '$WS_ID', '${seed.name}', '${seed.name}', '', ${seed.current ?: "NULL"}, '$owner')",
                )
                seed.versions.forEach { (version, status) ->
                    val released = if (status == "RELEASED") "'$owner', NOW()" else "NULL, NULL"
                    statement.execute(
                        "INSERT INTO ${table}_versions " +
                            "(${table}_id, version, body_json, body_hash, status, created_by, released_by, released_at) VALUES " +
                            "('$id', $version, '${seed.body}'::jsonb, '${seed.name}@$version', '$status', '$owner', $released)",
                    )
                }
            }
        }

        /** A stored dashboard body (no `name`, V42): one source on the visible `lp/absent_there`, one tile per pin. */
        private fun dashboardBody(pins: List<String>): String =
            MAPPER.writeValueAsString(
                mapOf(
                    "display_name" to "Lens",
                    "description" to "",
                    "sources" to listOf(mapOf("name" to "src", "pipeline" to mapOf("name" to "$P/absent_there", "version" to 1))),
                    "visualizations" to
                        pins.mapIndexed { i, pin ->
                            mapOf(
                                "name" to "chart_$i",
                                "type" to "visualization",
                                "visualization" to mapOf("name" to pin, "version" to 1),
                                "inputs" to mapOf("revenue" to mapOf("source" to "src")),
                            )
                        },
                    "layout" to
                        mapOf(
                            "grid" to pins.indices.map { mapOf("name" to "chart_$it", "x" to 0, "y" to it * 4, "w" to 6, "h" to 4) },
                        ),
                ),
            )

        /** A stored visualization body (no `name`, V42): #563's revenue chart. */
        private const val VISUALIZATION_BODY =
            """{"display_name":"Lens","description":"","renderer":{"kind":"chart","version":"1"},""" +
                """"inputs":{"revenue":{"columns":[{"name":"month","type":"DATE","nullable":false},""" +
                """{"name":"amount","type":"DECIMAL","nullable":false}]}},""" +
                """"config":{"mark":{"type":"bar"},"encoding":{"x":{"field":"month","type":"temporal","sort":"ascending"},""" +
                """"y":{"field":"amount","type":"quantitative","aggregate":"sum"}}},"bindings":{"amount":"amount","month":"month"},""" +
                """"tests":{"cases":[{"name":"one month","fixtures":{"revenue":[{"month":"2026-01-01","amount":10.5}]},""" +
                """"assertions":[{"kind":"rendered"}]}]}}"""

        /** A stored parameter-set body (no `name`, V39): one constant select. */
        private const val SET_BODY =
            """{"display_name":"Lens","description":"","parameters":[{"name":"mode","label":"Mode","type":"STRING",""" +
                """"kind":"SELECT","cardinality":"SINGLE","source":{"constants":[""" +
                """{"value":"fast","display_value":"FAST","is_default":true},""" +
                """{"value":"slow","display_value":"SLOW","is_default":false}]}}]}"""

        /** Endpoints: one over a hidden pipeline, one over a visible one. */
        private fun seedEndpoints(
            statement: java.sql.Statement,
            owner: String,
        ) {
            statement.execute(
                "INSERT INTO published_endpoints " +
                    "(id, workspace_id, path_pattern, pipeline_id, timeout_seconds, description, created_by) VALUES " +
                    "('${UUID.randomUUID()}', '$WS_ID', '$HIDDEN_ENDPOINT', '$PIPE_BEHIND', 30, 'hidden', '$owner'), " +
                    "('${UUID.randomUUID()}', '$WS_ID', '$VISIBLE_ENDPOINT', '$PIPE_NEWER', 30, 'visible', '$owner')",
            )
            // #879: an API is visible to the promoter iff it is a promotion row (the API arm): the stub stores no
            // row for VISIBLE and stores HIDDEN at its newest (stubEndpoints). These rows are seeded after boot, so
            // the startup conversion never saw them: write the v1 the conversion would have written (RELEASED,
            // pinning the pipeline's current version, the V58 hash expression) and point at it.
            statement.execute(
                "INSERT INTO published_endpoint_versions (endpoint_id, version, status, pipeline_name, pipeline_version, " +
                    "timeout_seconds, description, body_hash, released_at, released_by, created_by) " +
                    "SELECT e.id, 1, 'RELEASED', p.name, p.current_version, e.timeout_seconds, e.description, " +
                    "encode(sha256(convert_to((jsonb_build_object('pipeline', p.name, 'pipeline_version', p.current_version, " +
                    "'timeout_seconds', e.timeout_seconds, 'description', e.description))::text, 'UTF8')), 'hex'), " +
                    "NOW(), e.created_by, e.created_by FROM published_endpoints e JOIN pipelines p ON p.id = e.pipeline_id " +
                    "WHERE e.workspace_id = '$WS_ID'",
            )
            statement.execute("UPDATE published_endpoints SET current_version = 1 WHERE workspace_id = '$WS_ID'")
        }

        private fun seedKeys(connection: java.sql.Connection) {
            // The identities FIRST (the key rows FK to them) — keys v2 A13.
            connection.createStatement().use { statement ->
                KEYS.values.forEach { key ->
                    statement.execute(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject," +
                            " is_active, is_admin, kind) VALUES " +
                            "('${key.ownerId}', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}'," +
                            " TRUE, FALSE, 'service')",
                    )
                }
            }
            connection
                .prepareStatement(
                    "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)" +
                        " VALUES (?, ?, ?, ?, ?, ?, 'mcp', ?)",
                ).use { ps ->
                    mapOf(PROMOTER to PROMOTER, AUTHOR to AUTHOR).forEach { (roleName, role) ->
                        val key = KEYS.getValue(roleName)
                        ps.setString(1, key.id)
                        ps.setObject(2, UUID.fromString(key.ownerId))
                        ps.setObject(3, UUID.fromString(USERS.getValue(role)))
                        ps.setString(4, key.name)
                        ps.setString(5, key.hash)
                        ps.setObject(6, UUID.fromString(WS_ID))
                        ps.setString(7, role)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
        }

        private val postgres get() = SharedE2e.postgres
        private val redis get() = SharedE2e.redis

        private fun randomSecret(): String = Base64.getEncoder().encodeToString(ByteArray(SECRET_BYTES).also { random.nextBytes(it) })

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("management.server.port") { "0" }
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { SharedE2e.redisPort }
            registry.add("datapipelines.jwt.secret") { jwtSecret }
            registry.add("datapipelines.db.encryption-key") { randomSecret() }
            // The sender half: the stub is the higher environment. One long window, so the
            // whole walk is one probe and the unreachable test's invalidate is what re-probes.
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://127.0.0.1:${stub.address.port}" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { SERVER_KEY }
            registry.add("datapipelines.deployment.promotion.inventory-cache-ttl-seconds") { "600" }
            listOf("google", "microsoft").forEachIndexed { index, name ->
                registry.add("datapipelines.auth.oidc.providers[$index].name") { name }
                registry.add("datapipelines.auth.oidc.providers[$index].client-id") { "test-$name-client-id" }
                registry.add("datapipelines.auth.oidc.providers[$index].client-secret") { "test-$name-client-secret" }
                registry.add("datapipelines.auth.oidc.providers[$index].issuer-uri") { oidc.issuerFor(name) }
                registry.add("datapipelines.auth.oidc.providers[$index].display-name") { "Test $name" }
            }
            registry.add("datapipelines.auth.base-url") { "http://localhost:8080" }
        }

        private val oidc = OidcDiscoveryStub()

        @JvmStatic
        @AfterAll
        fun tearDown() {
            oidc.close()
            runCatching { stub.stop(0) }
        }
    }
}
