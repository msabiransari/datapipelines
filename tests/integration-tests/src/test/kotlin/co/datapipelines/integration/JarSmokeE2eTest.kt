package co.datapipelines.integration

import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.jar.JarFile
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * THE FAT-JAR SMOKE (025 B4 — the guard for T34's whole class): boots the REAL
 * `datapipelines-app.jar` as `java -jar` — the packaged classpath, not the exploded
 * classes every other E2E runs against — and drives the authenticated UI as a browser
 * does. T34's three defects (settings 500 `URI is not hierarchical`, dashboard partials
 * 500 `Error resolving fragment`, /error itself failing) were all invisible to the entire
 * suite precisely because nothing ever rendered a screen from inside a jar.
 *
 * Authentication is the deployment's own: session JWTs minted locally over the configured
 * HS256 secret, one per seeded person — the way a browser fetches every screen. Since #215 B2
 * an MCP (`user`) key reaches `/mcp` and nothing else, so no screen is fetched with a key; the
 * one seeded MCP key is here to prove the PACKAGED filter chain refuses it on a page. The real
 * mint endpoint is exercised once — its answer for an on-demand `user` key is the catalogued
 * refusal (179, D16).
 *
 * ## What this does and does not cover
 *
 * Covered: every screen renders 200 from the PACKAGED classpath with real seeded data
 * behind it (dashboard + both dashboard partials, settings with the theme listing,
 * datasources with a NON-EMPTY listing, one execution detail, and 025b's two asset-heaviest
 * screens — the pipeline editor and the template editor), and the error page chain
 * (/error renders the failure page, the B3 cascade). Not covered: JavaScript execution
 * (htmx swaps, the OOB theme exchange) — this is an HTTP contract smoke; the browser
 * behaviors stay with the unit/E2E layers. The jar is rebuilt by the `bootJar` dependency
 * wired onto the integration test task, so the smoke always runs the CURRENT tree.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // One packaged-application fixture; splitting the walk would repeat its process and database boot.
class JarSmokeE2eTest {
    private val http: HttpClient = HttpClient.newHttpClient()

    /** Boot state — instance vars under PER_CLASS lifecycle (one app per run). */
    private var oidcStub: HttpServer? = null
    private var app: Process? = null
    private var appLog: File? = null

    /**
     * The sessions the screens are fetched with. Every screen but the template editor is
     * fetched as the workspace admin who owns the seeded rows. The two screens' floors: the
     * PIPELINE workspace's is `pipeline.read` (#348 — every admitted reader, the promoter
     * through the lens), the TEMPLATE editor's is `template.read` since 143 (T315 — the page
     * renders read state for a reader, and its writes are their own routes). The smoke test's
     * question is "does this screen render out of the jar", not "who may see it", so the
     * renders use the author's session; the boundary test below is what says who may.
     */
    private var adminSession: String = ""
    private var authorSession: String = ""
    private var viewerSession: String = ""
    private var promoterSession: String = ""
    private var mcpKey: String = ""

    @BeforeAll
    fun boot() {
        startOidcStub()
        startApp()
        seed()
        adminSession = sessionJwt(USER, "smoke@test")
        authorSession = sessionJwt(AUTHOR_USER, "smoke-author@test")
        viewerSession = sessionJwt(VIEWER_USER, "smoke-viewer@test")
        promoterSession = sessionJwt(PROMOTER_USER, "smoke-promoter@test")
        mcpKey = seedMcpKey("mcp/smoke", USER, MCP_KEY_IDENTITY).plaintext
        // 179 (D16), keys v2 form: the mint endpoint itself is still exercised on the packaged
        // jar — and its answer for a request naming no kind is the refusal (there is no default
        // kind to fall back to).
        mintApiKeyRefused()
    }

    @AfterAll
    fun shutdown() {
        app?.destroyForcibly()
        app?.waitFor()
        oidcStub?.stop(0)
    }

    // ------------------------------------------------------------------ the screens

    @Test
    fun `the jar ships generated runtime and isolate licence notices`() {
        JarFile(jarFile()).use { jar ->
            val entry =
                requireNotNull(jar.getJarEntry("META-INF/THIRD-PARTY-NOTICES")) {
                    "Packaged THIRD-PARTY-NOTICES is missing"
                }
            val notices = jar.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            notices.isNotBlank() shouldBe true
            notices shouldContain "org.graalvm.polyglot:polyglot:"
            notices shouldContain "org.graalvm.js:js-isolate-linux-amd64-community:"
            notices shouldContain "org.graalvm.js:js-isolate-linux-aarch64-community:"
            notices shouldContain "===== UPL-1.0 ====="
            notices shouldContain "The Universal Permissive License (UPL), Version 1.0"
            notices shouldContain "===== Apache-2.0 ====="
            notices shouldContain "TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION"
        }
    }

    @Test
    fun `the dashboard and both partials render from the jar`() {
        get("/dashboard").second shouldBe 200
        // B2: the partials are fetched by the page's hx-gets — assert them directly.
        val stats = get("/partials/dashboard-stats")
        stats.second shouldBe 200
        stats.first shouldContain "Total pipelines"
        val recent = get("/partials/recent-executions")
        recent.second shouldBe 200
        // The seeded execution is rendered — real content, not an error shell.
        // 079 §E: the chip's TEXT is prose ("Success"); the enum rides on data-status, which
        // is the machine-readable statement this assertion was always about.
        recent.first shouldContain "data-status=\"SUCCESS\""
        recent.first shouldContain SEEDED_EXECUTION
        noneCarriesErrorMarkers("/", "/partials/dashboard-stats", "/partials/recent-executions")
    }

    /**
     * 095 §D — the skill, read out of the PACKAGED jar and served with no credential.
     *
     * `SkillDocs` finds `SKILL.md` by class-loader lookup and the references by a
     * `classpath*:` PATTERN scan. Both work trivially against exploded classes, which is what
     * every other suite runs against; inside a Spring Boot fat jar the skill lives in a
     * NESTED jar (`BOOT-INF/lib/mcp-server.jar`) and pattern scanning has to walk it. That is
     * the difference this whole class exists for (T34), and it is the difference between a
     * green build and `/skill.md` answering 500 on a real deployment.
     *
     * Sent with NO api key on purpose: the route is public, and the packaged-bytes assertion
     * and the allowlist assertion are the same request.
     */
    @Test
    fun `the agent manual is served from the jar, anonymously, documents included`() {
        val (skill, status) = request("/skill.md", session = null, accept = "text/markdown")
        status shouldBe 200
        skill shouldContain "# datapipelines"

        // The core's index is the file's own list of what else exists — every entry must
        // resolve, which is what proves the PATTERN scan walked the nested jar rather than
        // silently returning nothing.
        val documents = Regex("\\*\\*`([a-z0-9-]+)`\\*\\*").findAll(skill).map { it.groupValues[1] }.toSet()
        check(documents.size >= MIN_SKILL_REFERENCES) { "the served core advertised only ${documents.size} documents" }
        documents.forEach { name ->
            val (body, refStatus) = request("/skill/$name.md", session = null, accept = "text/markdown")
            check(refStatus == 200) { "/skill/$name.md answered $refStatus from the jar" }
            check(body.isNotBlank()) { "/skill/$name.md was empty from the jar" }
        }
    }

    @Test
    fun `settings renders from the jar - the T21 class`() {
        val (body, status) = get("/settings")
        status shouldBe 200
        // B1 (025b): the listing must come from REAL jar-classpath enumeration, not the
        // controller's DEFAULT_THEMES fallback — the old `shouldContain "saas"` was satisfied
        // by the fallback itself (its first entry) and by the layout's themes/saas.css link,
        // so it was blind to exactly the silent-fallback failure it guarded. The vendored set
        // and the fallback carry the SAME nine names, so membership cannot observe
        // enumeration. ORDER can: the resolver returns the names SORTED (auto first, forest
        // before light), the fallback is hand-ordered (saas first, light before forest) — the
        // two inversions below are only producible by real enumeration.
        // 079: matched on `<option value="…"` rather than on `value="…"` anywhere in the
        // document. The shell's avatar menu carries its own theme controls now, and any
        // attribute NAME ending in `value` (a `data-…-value`) contains the bare substring —
        // which made the ordering probe read one control's attributes against another's.
        // The claim was always about the SELECT's option list; now it says so.
        body shouldContain "<option value=\"auto\""
        body.indexOf("<option value=\"auto\"") shouldBeLessThan body.indexOf("<option value=\"saas\"")
        body.indexOf("<option value=\"forest\"") shouldBeLessThan body.indexOf("<option value=\"light\"")
        noneCarriesErrorMarkers("/settings")
    }

    @Test
    fun `the datasources partial renders a NON-EMPTY listing`() {
        val (body, status) = get("/partials/datasources")
        status shouldBe 200
        body shouldContain SEEDED_DATASOURCE
    }

    @Test
    fun `an execution detail renders from the jar`() {
        val (body, status) = get("/executions/$SEEDED_EXECUTION")
        status shouldBe 200
        body shouldContain "smoke"
        noneCarriesErrorMarkers("/executions/$SEEDED_EXECUTION")
    }

    @Test
    fun `the pipeline workspace renders from the jar - the asset-heaviest screen`() {
        val (body, status) = request("/pipelines/$PIPELINE", authorSession)
        status shouldBe 200
        // The seeded pipeline's JSON is embedded for the client-side graph — real content,
        // not a shell over a missing record.
        body shouldContain "smoke_pipe"
        body shouldContain "pipeline-editor"
        noneCarriesErrorMarkersAs(authorSession, "/pipelines/$PIPELINE")
    }

    @Test
    fun `the old editor route redirects every reader - promoter included - to the canonical read page`() {
        // #348: the route's floor is the READ it is now (`pipeline.read`), so the old 122
        // boundary (a promoter's 403) is gone with the page it guarded — the lens narrows
        // what the target page shows, not who walks through the redirect.
        val viewer = rawGet("/pipelines/$PIPELINE/editor", viewerSession)
        viewer.second shouldBe 302
        viewer.third shouldBe "/pipelines/$PIPELINE"

        // An explicit version survives; a supported tab would too.
        val promoter = rawGet("/pipelines/$PIPELINE/editor?version=1", promoterSession)
        promoter.second shouldBe 302
        promoter.third shouldBe "/pipelines/$PIPELINE?version=1"

        // ...and the target answers: the VIEWER renders (everything lens), the PROMOTER gets
        // the house 404 — this smoke deployment configures no promotion target, and the
        // lens is FAIL-CLOSED for a lensed principal (an unreachable target admits nothing,
        // roles design §3.1), the same answer a foreign id gets.
        request("/pipelines/$PIPELINE", viewerSession).second shouldBe 200
        request("/pipelines/$PIPELINE", promoterSession).second shouldBe 404
    }

    @Test
    fun `the template editor renders from the jar`() {
        val (body, status) = request("/templates/$SEEDED_TEMPLATE", authorSession)
        status shouldBe 200
        body shouldContain "Smoke Template"
        noneCarriesErrorMarkersAs(authorSession, "/templates/$SEEDED_TEMPLATE")
    }

    /**
     * The editors' boundary, live against the jar: a viewer renders the template editor
     * read-only (`template.read`-floored since 143 — the page a reader's Open link leads to).
     * Asserted here rather than only at the auth boundary, because this is the deployment
     * artifact people actually run. (The pipeline page's boundary moved with #348: the test
     * above walks the redirect for every role.)
     */
    @Test
    fun `a viewer renders the template editor read-only and the lists`() {
        val (templateEditor, templateEditorStatus) = request("/templates/$SEEDED_TEMPLATE", viewerSession)
        templateEditorStatus shouldBe 200
        // ...and what a viewer gets is the READER's page: the read-only pane, no textarea (#398:
        // the workspace route, not the retired /templates/editor, which is now a 302).
        templateEditor shouldContain "id=\"versionBody\""
        templateEditor shouldNotContain "id=\"templateBody\""
        request("/pipelines", viewerSession).second shouldBe 200
        request("/templates", viewerSession).second shouldBe 200
    }

    /** #215 B2 on the packaged filter chain: a live MCP key renders no screen — refused as a key kind. */
    @Test
    fun `an MCP key is refused on a screen - the key reaches mcp only`() {
        val builder =
            HttpRequest
                .newBuilder(URI.create("$base/dashboard"))
                .header("Accept", "text/html")
                .header("DP-API-Key", mcpKey)
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        response.statusCode() shouldBe 403
        response.body() shouldContain "mcp_key_off_surface"
    }

    @Test
    fun `the error page itself renders - the B3 cascade stays dead`() {
        // T34(c): while B1/B2 were live, GET /error died with HttpMessageNotWritableException
        // and the failure page failed. Pinned: /error answers with the RENDERED failure page.
        val (body, status) = get("/error")
        status shouldBe 500
        body shouldContain "Server Error"
        body shouldNotContain "Whitelabel"
    }

    @Test
    fun `the bare jar reports the absent isolate once and refuses javascript while jsonata saves`() {
        val bootLog = requireNotNull(appLog).readText()
        val json =
            com.fasterxml.jackson.databind
                .ObjectMapper()
        // Check event messages: a structured timestamp can itself contain the digits 503 (#884).
        val scriptMessages =
            bootLog
                .lineSequence()
                .filter { it.contains("script.js:") }
                .map { json.readTree(it).required("message").asText() }
                .toList()
        scriptMessages.count { it.contains("script.js: isolate not installed") } shouldBe 1
        scriptMessages.joinToString("\n") shouldNotContain "503"
        val contract =
            mapOf(
                "mode" to "row",
                "inputs" to
                    mapOf(
                        "rows_in" to
                            mapOf(
                                "kind" to "table",
                                "columns" to listOf(mapOf("name" to "id", "type" to "INTEGER")),
                            ),
                    ),
                "output" to mapOf("kind" to "table", "columns" to listOf(mapOf("name" to "id", "type" to "INTEGER"))),
            )
        val cases =
            listOf(
                mapOf(
                    "name" to "empty input",
                    "input" to mapOf("rows" to emptyList<Any>(), "inputs" to emptyMap<String, Any>()),
                    "expect" to mapOf("output" to emptyList<Any>()),
                ),
            )

        fun create(
            kind: String,
            body: String,
        ): com.fasterxml.jackson.databind.JsonNode {
            val json =
                com.fasterxml.jackson.databind
                    .ObjectMapper()
            val payload =
                mapOf(
                    "jsonrpc" to "2.0",
                    "id" to 81,
                    "method" to "tools/call",
                    "params" to
                        mapOf(
                            "name" to "templates_create",
                            "arguments" to
                                mapOf(
                                    "id" to "test/smoke_$kind",
                                    "display_name" to "Smoke $kind",
                                    "description" to "isolate availability",
                                    "type" to kind,
                                    "body" to body,
                                    "contract" to contract,
                                    "invariants" to emptyList<Any>(),
                                    "tests" to cases,
                                ),
                        ),
                )
            val request =
                HttpRequest
                    .newBuilder(URI.create("$base/mcp"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("DP-API-Key", mcpKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                    .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            response.statusCode() shouldBe 200
            val text =
                response
                    .body()
                    .lineSequence()
                    .firstOrNull { it.startsWith("data:") }
                    ?.removePrefix("data:") ?: response.body()
            return json.readTree(text)["result"]
        }
        val js = create("javascript", "return input.rows;")
        js["isError"].asBoolean() shouldBe true
        js.toString() shouldContain "script.js.unavailable"
        js.toString() shouldContain "the JavaScript isolate is not installed on this instance (datapipelines.script.js.isolate-dir)"
        create("jsonata", "[rows]").path("isError").asBoolean(false) shouldBe false
    }

    @Test
    fun `a configured loader directory without js-isolate jar refuses the real boot`() {
        val directory = Files.createTempDirectory("jar-smoke-no-isolate")
        val log = Files.createTempFile("jar-smoke-agreement", ".log").toFile()
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val builder =
            ProcessBuilder(javaBin, "-Djava.io.tmpdir=${childTempDirectory("jar-smoke-refusal")}", "-jar", jarFile().absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(log)
        builder.environment().putAll(appEnvironment())
        builder.environment()["LOADER_PATH"] = "/app/lib,$directory"
        builder.environment()["DATAPIPELINES_SCRIPT_JS_ISOLATE_DIR"] = directory.toString()
        val child = builder.start()
        try {
            child.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
            child.exitValue() shouldBe 1
            log.readText() shouldContain "must contain js-isolate.jar"
            println(
                "8b launcher agreement refusal: " + log.readLines().filter { it.contains("must contain js-isolate.jar") }.joinToString(),
            )
        } finally {
            if (child.isAlive) {
                child.destroyForcibly()
                child.waitFor()
            }
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a raised statement ceiling lets the REST wall clock cancel javascript and the one-slot pool recovers`() {
        val directory = linkedRuntimeIsolate()
        // The child's origin is HELD for the whole walk (#334): a port released before the child bound it could be taken by
        // another fork's application, and the walk then spoke to that one — 401 for a key it never stored (gate 1b83a6e54).
        val origin = StableOriginForwarder.open()
        val childBase = "http://localhost:${origin.originPort}"
        val log = Files.createTempFile("jar-smoke-js-timeout", ".log").toFile()
        val child = startTimeoutJar(directory, childBase, log)
        val json =
            com.fasterxml.jackson.databind
                .ObjectMapper()
        try {
            origin.forwardTo(awaitChildPort(child, log))
            awaitChildHealth(child, childBase, log)
            log.readText().lineSequence().count { it.contains("script.js: isolate loaded from") } shouldBe 1

            val prefix = "test/jar_timeout_" + UUID.randomUUID().toString().take(8)
            createTimeoutProbe(
                childBase,
                json,
                prefix + "_loop",
                "console.log('before timeout'); while(true){}",
                mapOf("refusal" to "pipeline.script.timeout"),
            ).path("isError")
                .asBoolean(false) shouldBe false
            createTimeoutProbe(childBase, json, prefix + "_next", "return input.inputs.data.length;", mapOf("output" to 0))
                .path("isError")
                .asBoolean(false) shouldBe false
            val token = csrfTokenAt(childBase)

            fun evaluate(id: String): HttpResponse<String> {
                val request =
                    HttpRequest
                        .newBuilder(URI.create("$childBase/api/v1/templates/evaluate"))
                        .header("Content-Type", "application/json")
                        .header("Cookie", "dp_session=$adminSession; dp_csrf=$token")
                        .header("DP-CSRF-Token", java.net.URLDecoder.decode(token, Charsets.UTF_8))
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                json.writeValueAsString(
                                    mapOf(
                                        "name" to id,
                                        "input" to mapOf("inputs" to mapOf("data" to emptyList<Any>())),
                                    ),
                                ),
                            ),
                        ).build()
                return http.send(request, HttpResponse.BodyHandlers.ofString())
            }
            val started = System.nanoTime()
            val timedOut = evaluate(prefix + "_loop")
            timedOut.statusCode() shouldBe 504
            val error = json.readTree(timedOut.body())["error"]
            error["code"].asText() shouldBe "pipeline.script.timeout"
            error["details"]["console"][0]["text"].asText() shouldBe "before timeout"
            (
                (System.nanoTime() - started) <
                    java.time.Duration
                        .ofSeconds(3)
                        .toNanos()
            ) shouldBe true
            val nextStarted = System.nanoTime()
            evaluate(prefix + "_next").statusCode() shouldBe 200
            (
                (System.nanoTime() - nextStarted) <
                    java.time.Duration
                        .ofSeconds(3)
                        .toNanos()
            ) shouldBe true
            println("8b raised statements: REST TIMEOUT in " + (System.nanoTime() - started) / 1_000_000 + " ms; next evaluation admitted")
        } finally {
            child.destroy()
            if (!child.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                child.destroyForcibly()
                child.waitFor()
            }
            origin.close()
            directory.toFile().deleteRecursively()
        }
    }

    /** The child binds a kernel-allocated loopback port (`SERVER_PORT=0`, nothing to race); its own startup line names it. */
    private fun awaitChildPort(
        child: Process,
        log: File,
    ): Int {
        val started = Regex("""Tomcat started on port (\d+)""")
        val deadline =
            System.nanoTime() +
                java.time.Duration
                    .ofSeconds(60)
                    .toNanos()
        while (true) {
            started.find(log.readText())?.let { return it.groupValues[1].toInt() }
            check(child.isAlive) { "enabled jar died: ${log.readText().takeLast(4000)}" }
            check(System.nanoTime() < deadline) { "enabled jar never reported its port: ${log.readText().takeLast(4000)}" }
            Thread.sleep(100)
        }
    }

    private fun startTimeoutJar(
        directory: Path,
        childBase: String,
        log: File,
    ): Process {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val builder =
            ProcessBuilder(javaBin, "-Djava.io.tmpdir=${childTempDirectory("jar-smoke-timeout")}", "-jar", jarFile().absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(log)
        builder.environment().putAll(appEnvironment())
        builder.environment()["SERVER_PORT"] = "0"
        builder.environment()["SERVER_ADDRESS"] = "127.0.0.1"
        builder.environment()["DATAPIPELINES_AUTH_BASE_URL"] = childBase
        builder.environment()["LOADER_PATH"] = directory.toString()
        builder.environment()["DATAPIPELINES_SCRIPT_JS_ISOLATE_DIR"] = directory.toString()
        builder.environment()["DATAPIPELINES_SCRIPT_JS_MAX_STATEMENTS"] = Long.MAX_VALUE.toString()
        builder.environment()["DATAPIPELINES_SCRIPT_POOL_SIZE"] = "1"
        builder.environment()["DATAPIPELINES_SCRIPT_POOL_QUEUE"] = "1"
        builder.environment()["DATAPIPELINES_SCRIPT_EVALUATE_TIMEOUT_SECONDS"] = "2"
        return builder.start()
    }

    private fun awaitChildHealth(
        child: Process,
        childBase: String,
        log: File,
    ) {
        val deadline =
            System.nanoTime() +
                java.time.Duration
                    .ofSeconds(60)
                    .toNanos()
        while (true) {
            check(child.isAlive) { "enabled jar died: ${log.readText().takeLast(4000)}" }
            val healthy =
                runCatching {
                    http
                        .send(
                            HttpRequest
                                .newBuilder(URI.create("$childBase/health"))
                                .timeout(java.time.Duration.ofSeconds(1))
                                .build(),
                            HttpResponse.BodyHandlers.ofString(),
                        ).statusCode() == 200
                }.getOrDefault(false)
            if (healthy) break
            check(System.nanoTime() < deadline) { "enabled jar boot timed out: ${log.readText().takeLast(4000)}" }
            Thread.sleep(100)
        }
    }

    private fun csrfTokenAt(childBase: String): String {
        val csrfResponse =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("$childBase/dashboard"))
                    .header("Cookie", "dp_session=$adminSession")
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        return csrfResponse
            .headers()
            .allValues("set-cookie")
            .first { it.startsWith("dp_csrf=") }
            .substringAfter("dp_csrf=")
            .substringBefore(';')
    }

    private fun linkedRuntimeIsolate(): Path {
        val architecture = if (System.getProperty("os.arch") == "aarch64") "aarch64" else "amd64"
        val platform =
            when {
                System.getProperty("os.name").startsWith("Linux") -> "linux-$architecture"
                System.getProperty("os.name").startsWith("Mac") -> "darwin-$architecture"
                else -> "windows-$architecture"
            }
        val isolate =
            javaClass.classLoader
                .getResources("META-INF/MANIFEST.MF")
                .asSequence()
                .firstOrNull { it.toString().contains("/js-isolate-$platform-community/") }
                ?: error("the real-engine test runtime must contain the $platform isolate")
        val jarUrl = (isolate.openConnection() as java.net.JarURLConnection).jarFileURL
        val directory = Files.createTempDirectory("jar-smoke-enabled-isolate")
        Files.createSymbolicLink(
            directory.resolve("js-isolate.jar"),
            java.nio.file.Path
                .of(jarUrl.toURI()),
        )
        return directory
    }

    private fun createTimeoutProbe(
        childBase: String,
        json: com.fasterxml.jackson.databind.ObjectMapper,
        id: String,
        body: String,
        expect: Map<String, Any>,
    ): com.fasterxml.jackson.databind.JsonNode {
        val columns = listOf(mapOf("name" to "id", "type" to "INTEGER"))
        val args =
            mapOf(
                "id" to id,
                "display_name" to "Timeout probe",
                "description" to "wall clock and pool recovery",
                "type" to "javascript",
                "body" to body,
                "contract" to
                    mapOf(
                        "mode" to "value",
                        "inputs" to
                            mapOf("data" to mapOf("kind" to "table", "columns" to columns)),
                        "output" to mapOf("kind" to "value", "type" to "INTEGER"),
                    ),
                "invariants" to emptyList<Any>(),
                "tests" to
                    listOf(
                        mapOf(
                            "name" to "empty input",
                            "input" to
                                mapOf("inputs" to mapOf("data" to emptyList<Any>())),
                            "expect" to expect,
                        ),
                    ),
            )
        val rpc =
            mapOf(
                "jsonrpc" to "2.0",
                "id" to 86,
                "method" to "tools/call",
                "params" to mapOf("name" to "templates_create", "arguments" to args),
            )
        val request =
            HttpRequest
                .newBuilder(URI.create("$childBase/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("DP-API-Key", mcpKey)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(rpc)))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        response.statusCode() shouldBe 200
        val text =
            response
                .body()
                .lineSequence()
                .firstOrNull { it.startsWith("data:") }
                ?.removePrefix("data:") ?: response.body()
        return json.readTree(text)["result"]
    }

    // ------------------------------------------------------------------ boot machinery

    private fun startOidcStub() {
        // The client-registration layer fetches real discovery at startup; a one-endpoint
        // stub satisfies it (the smoke never performs an OIDC login).
        oidcStub =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/.well-known/openid-configuration") { exchange ->
                    val issuer = "http://127.0.0.1:${exchange.localAddress.port}"
                    val doc =
                        """
                        {"issuer":"$issuer","authorization_endpoint":"$issuer/authorize",
                        "token_endpoint":"$issuer/token","jwks_uri":"$issuer/jwks",
                        "response_types_supported":["code"],
                        "subject_types_supported":["public"],
                        "id_token_signing_alg_values_supported":["RS256"]}
                        """.trimIndent().replace("\n", "")
                    val body = doc.toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                createContext("/jwks") { exchange ->
                    val body =
                        """{"keys":[{"kty":"RSA","kid":"stub-1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}"""
                            .toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }
    }

    private fun startApp() {
        val jar = jarFile()
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val log = Files.createTempFile("jar-smoke", ".log").toFile()
        val pb =
            ProcessBuilder(javaBin, "-Djava.io.tmpdir=${childTempDirectory("jar-smoke-app")}", "-jar", jar.absolutePath)
                .redirectErrorStream(true)
                .redirectOutput(log)
        // Disabled-path proof: no host launcher configuration leaks into this child.
        pb.environment().remove("LOADER_PATH")
        pb.environment().remove("DATAPIPELINES_SCRIPT_JS_ISOLATE_DIR")
        pb.environment().putAll(appEnvironment())
        app = pb.start()
        appLog = log
        val deadline = System.currentTimeMillis() + APP_BOOT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (app!!.isAlive.not()) error("Jar died during boot — log:\n${log.readText()}")
            // A refused connection is "not up yet", not a failure — java.net.http throws.
            val health =
                runCatching {
                    request("/health", session = null, accept = "application/json").second
                }.getOrNull()
            if (health == 200) return
            Thread.sleep(500)
        }
        error("Jar did not become healthy in ${APP_BOOT_TIMEOUT_MS / 1000}s — log:\n${log.readText().takeLast(4000)}")
    }

    private fun appEnvironment(): Map<String, String> =
        mapOf(
            "SERVER_PORT" to appPort.toString(),
            // The jar's actuator would otherwise bind application.yml's fixed 9090. Serially that
            // was always free; under org.gradle.parallel another module's app-booting suite can hold
            // it at the same instant ("Port 9090 was already in use", 2026-09-03). 0 = ephemeral;
            // nothing here reads the management port — health goes through the app port.
            "MANAGEMENT_SERVER_PORT" to "0",
            "SPRING_DATASOURCE_URL" to postgres.jdbcUrl,
            "DATAPIPELINES_REDIS_HOST" to SharedE2e.redisHost,
            "DATAPIPELINES_REDIS_PORT" to SharedE2e.redisPort.toString(),
            "DATAPIPELINES_JWT_SECRET" to jwtSecret,
            "DATAPIPELINES_DB_ENCRYPTION_KEY" to encryptionKey,
            "DATAPIPELINES_AUTH_BASE_URL" to "http://127.0.0.1:$appPort",
            "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_NAME" to "google",
            "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_CLIENT_ID" to "smoke",
            "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_CLIENT_SECRET" to "smoke",
            "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_ISSUER_URI" to "http://127.0.0.1:${oidcStub!!.address.port}",
        ) + MetadataLogins.environment(postgres)

    /** One launch site's own temp directory, below this test JVM's (DEVELOPMENT.md §9.7, #998). */
    private fun childTempDirectory(name: String): Path = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), name))

    private fun jarFile(): File {
        val override = System.getProperty("jarSmoke.jar")
        val jar =
            if (override != null) {
                File(override)
            } else {
                // The test task's working directory is this module; the jar lives at the
                // repo root (same root-walk discipline as the auth module's RepoFiles).
                File(repoRoot(), "modules/app/build/libs/datapipelines-app.jar")
            }
        check(jar.isFile) {
            "bootJar output not found at ${jar.absolutePath} — the integration test task " +
                "depends on :modules:app:bootJar; building by hand: ./gradlew :modules:app:bootJar"
        }
        return jar
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile
        }
        return requireNotNull(dir) { "Could not locate repository root (no settings.gradle.kts on any ancestor)" }
    }

    // ------------------------------------------------------------------ seeding + auth

    @Suppress("LongMethod") // the seed IS the fixture: one statement per table, spelled out
    private fun seed() {
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { s ->
                s.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, " +
                            "is_active, is_admin) VALUES ('$USER', 'smoke@test', 'Smoke', 'google', " +
                            "'smoke-sub', TRUE, TRUE)",
                    ),
                )
                s.execute("INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE', 'smoke', 'Smoke')")
                s.execute(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) " +
                        "VALUES ('$WORKSPACE', '$USER', 'workspace_admin')",
                )
                // One person per editor boundary role (#215: the role is the whole answer).
                listOf(
                    Triple(AUTHOR_USER, "smoke-author@test", "author"),
                    Triple(VIEWER_USER, "smoke-viewer@test", "viewer"),
                    Triple(PROMOTER_USER, "smoke-promoter@test", "promoter"),
                ).forEach { (id, email, role) ->
                    s.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                                "VALUES ('$id', '$email', 'Smoke', 'google', '$email-sub', TRUE, FALSE)",
                        ),
                    )
                    s.execute(
                        "INSERT INTO workspace_members (workspace_id, user_id, role) " +
                            "VALUES ('$WORKSPACE', '$id', '$role')",
                    )
                }
                s.execute(
                    "INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, " +
                        "credential_encrypted, created_by, is_readonly) VALUES ('$SEEDED_DATASOURCE', " +
                        "'Smoke DS', 'POSTGRES', '${MetadataLogins.businessDatabase(postgres)}', '${postgres.username}', " +
                        "'x'::bytea, '$USER', TRUE)",
                )
                // D-R7: visibility is the GRANT. Registering a datasource without one makes
                // it invisible to every workspace, which is the point — nothing is visible by
                // default any more, so a seed that skips this seeds a datasource nobody can use.
                s.execute(
                    "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                        "VALUES ('$SEEDED_DATASOURCE', '$WORKSPACE', '$USER')",
                )
                s.execute(
                    "INSERT INTO pipelines (id, name, display_name, description, owner_id, " +
                        "workspace_id, current_version) VALUES ('$PIPELINE', 'smoke_pipe', " +
                        "'Smoke Pipe', '', '$USER', '$WORKSPACE', 1)",
                )
                s.execute(
                    "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash," +
                        " status, created_by, released_by, released_at) " +
                        "VALUES ('$PIPELINE', 1, " +
                        "'{\"name\":\"smoke_pipe\",\"nodes\":[],\"parameters\":{}}'::jsonb," +
                        " 'seed-hash', 'RELEASED', '$USER', '$USER', NOW())",
                )
                s.execute(
                    "INSERT INTO pipeline_executions (execution_id, pipeline_id, pipeline_version, " +
                        "status, parameters_json, executed_by, triggered_via, root_execution_id) " +
                        "VALUES ('$SEEDED_EXECUTION', '$PIPELINE', 1, 'SUCCESS', '{}'::jsonb, " +
                        "'$USER', 'REST', '$SEEDED_EXECUTION')",
                )
                s.execute(
                    "INSERT INTO templates (id, workspace_id, name, display_name, description, " +
                        "current_version, created_by) VALUES ('$TEMPLATE', '$WORKSPACE', " +
                        "'$SEEDED_TEMPLATE', 'Smoke Template', '', 1, '$USER')",
                )
                s.execute(
                    "INSERT INTO template_versions (template_id, version, engine, dialect, body," +
                        " body_hash, status, created_by, released_by, released_at)" +
                        " VALUES ('$TEMPLATE', 1, 'freemarker', 'POSTGRES', " +
                        "'SELECT 1 AS smoke', 'seed-hash', 'RELEASED', '$USER', '$USER', NOW())",
                )
            }
        }
    }

    /** A session JWT exactly as `JwtService.issue` does, over the secret this test configured. */
    private fun sessionJwt(
        userId: String = USER,
        email: String = "smoke@test",
    ): String {
        E2eSession.seedAuthenticator(postgres.jdbcUrl, postgres.username, postgres.password, userId)
        return E2eSession.jwt(jwtSecret, userId, email, workspace = "smoke", seedAuthenticator = false)
    }

    /**
     * Seeds an mcp key by SQL (keys v2: the Keys page is the one creation path; a fixture may
     * write the row directly, as every other suite's fixture does — E2eAuth hashes; the row is
     * the suite's to write). Keys v2 (A13): the key acts as its own `service` identity and holds
     * its creator's workspace_admin role.
     */
    private fun seedMcpKey(
        name: String,
        ownerId: String,
        identityId: String,
    ): E2eAuth.SeededKey {
        val key = E2eAuth.generateKey(name, ownerId = identityId)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { c ->
            c.createStatement().use { s ->
                s.execute(
                    "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                        "('$identityId', '${key.id.lowercase()}@keys.invalid', '${key.name}', 'key', '${key.id}', TRUE, FALSE, 'service')",
                )
            }
            c
                .prepareStatement(
                    "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role)" +
                        " VALUES (?, ?, ?, ?, ?, '$WORKSPACE', 'mcp', 'workspace_admin')",
                ).use { ps ->
                    ps.setString(1, key.id)
                    ps.setObject(2, UUID.fromString(identityId))
                    ps.setObject(3, UUID.fromString(ownerId))
                    ps.setString(4, key.name)
                    ps.setString(5, key.hash)
                    ps.executeUpdate()
                }
        }
        return key
    }

    /**
     * 179 (D16) — the jar's mint endpoint answers the on-demand `user` kind with the
     * catalogued refusal: session cookie, CSRF double-submit, 400 `auth.key_kind_not_mintable`.
     */
    private fun mintApiKeyRefused() {
        val csrf =
            HttpRequest
                .newBuilder(URI.create("$base/settings"))
                .header("Cookie", "dp_session=${sessionJwt()}")
                .build()
        val csrfResponse = http.send(csrf, HttpResponse.BodyHandlers.ofString())
        val token =
            csrfResponse
                .headers()
                .allValues("Set-Cookie")
                .firstOrNull { it.startsWith("dp_csrf=") }
                ?.substringAfter("dp_csrf=")
                ?.substringBefore(";")
                ?: error("no dp_csrf issued: ${csrfResponse.statusCode()}")
        val mint =
            HttpRequest
                .newBuilder(URI.create("$base/api/v1/auth/api-keys"))
                .header("Content-Type", "application/json")
                .header("Cookie", "dp_session=${sessionJwt()}; dp_csrf=$token")
                .header("DP-CSRF-Token", token)
                .POST(HttpRequest.BodyPublishers.ofString("""{"name":"smoke-refused"}"""))
                .build()
        val minted = http.send(mint, HttpResponse.BodyHandlers.ofString())
        check(minted.statusCode() == 400 && minted.body().contains("auth.key_kind_not_mintable")) {
            "an on-demand user key mint must be refused: ${minted.statusCode()}: ${minted.body()}"
        }
    }

    // ------------------------------------------------------------------ http helpers

    private fun get(path: String): Pair<String, Int> = request(path, adminSession)

    private fun request(
        path: String,
        session: String?,
        accept: String = "text/html",
    ): Pair<String, Int> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("$base$path"))
                .header("Accept", accept)
        session?.let { builder.header("Cookie", "dp_session=$it") }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return response.body() to response.statusCode()
    }

    /** A redirect probe: body, status and the raw `Location` (the client follows nothing). */
    private fun rawGet(
        path: String,
        session: String?,
    ): Triple<String, Int, String?> {
        val builder = HttpRequest.newBuilder(URI.create("$base$path")).header("Accept", "text/html")
        session?.let { builder.header("Cookie", "dp_session=$it") }
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return Triple(response.body(), response.statusCode(), response.headers().firstValue("Location").orElse(null))
    }

    /** The T34 error markers — none of the screens may carry any of them. */
    private fun noneCarriesErrorMarkers(vararg paths: String) = noneCarriesErrorMarkersAs(adminSession, *paths)

    /** The same sweep with an explicit credential — 096 §C put the two editors above the read floor. */
    private fun noneCarriesErrorMarkersAs(
        session: String,
        vararg paths: String,
    ) {
        paths.forEach { path ->
            val (body, _) = request(path, session)
            body shouldNotContain "Error resolving fragment"
            body shouldNotContain "Whitelabel"
            body shouldNotContain "URI is not hierarchical"
        }
    }

    private val base: String get() = "http://127.0.0.1:$appPort"

    private companion object {
        val USER = UUID.randomUUID().toString()
        val AUTHOR_USER = UUID.randomUUID().toString()
        val VIEWER_USER = UUID.randomUUID().toString()

        /** The mcp key's own `service` identity (keys v2 A13). */
        val MCP_KEY_IDENTITY = UUID.randomUUID().toString()
        val PROMOTER_USER = UUID.randomUUID().toString()
        val WORKSPACE = UUID.randomUUID().toString()
        val PIPELINE = UUID.randomUUID().toString()
        val TEMPLATE = UUID.randomUUID().toString()
        const val SEEDED_EXECUTION = "44444444-4444-4444-4444-444444444444"
        const val SEEDED_DATASOURCE = "smoke_ds"
        const val SEEDED_TEMPLATE = "test/smoke_tpl"
        const val REDIS_PORT = 6379

        /** Non-vacuity floor for the packaged-skill reference sweep (095): the split landed nine. */
        const val MIN_SKILL_REFERENCES = 8
        const val APP_BOOT_TIMEOUT_MS = 120_000L

        val random = SecureRandom()

        /** The module's shared containers — the jar's Flyway finds the schema already migrated (or migrates it first). */
        private val postgres get() = SharedE2e.postgres

        private val redis get() = SharedE2e.redis

        // Known-to-the-test credentials: the session JWT is signed over the secret, and the
        // encryption key is 32 decoded bytes (§7). Generated per run; no literals (HIGH-2).
        private val jwtSecret: String = randomSecret()
        private val encryptionKey: String = randomSecret()
        private val appPort: Int = 5580 + random.nextInt(100)

        private fun randomSecret(): String =
            Base64
                .getEncoder()
                .encodeToString(ByteArray(32).also { random.nextBytes(it) })
    }
}
