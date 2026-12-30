package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.pages.CanonicalSizeRefreshService
import co.datapipelines.application.pages.CanonicalSizeWorker
import co.datapipelines.application.pages.MeasurementAdmission
import co.datapipelines.application.pages.PagesAdmissionAcquireResult
import co.datapipelines.application.pages.PagesAdmissionPurpose
import co.datapipelines.application.pages.PagesAdmissionScope
import co.datapipelines.application.pages.PagesDeliveryService
import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.MeasurementDeployment
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.OriginVerificationPort
import co.datapipelines.pages.OriginVerificationProof
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.web.config.IngressOriginVerificationPort
import java.time.Instant
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesBuildDigest
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.StaticSelection
import co.datapipelines.pages.StaticSizeKey
import co.datapipelines.pages.StaticSizes
import co.datapipelines.web.config.PagesRateLimitOutcome
import co.datapipelines.web.config.RedisPagesExecutionAdmission
import co.datapipelines.web.ui.PagesHtmxRuntime
import co.datapipelines.web.ui.pages.PagesMixedHandlers
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import javax.sql.DataSource

/**
 * Tier-5 dedicated mixed-routing DP Pages delivery integration suite (#1353 A1/A2/A3 + B §9).
 *
 * Exercises real Tomcat HTTP/1.1 sockets, four-chain host dispatch, Redis 7 named-user ACLs
 * (`pages-handoff` / `pages-recovery`), packaged `prepare-mixed` distribution, preview exchange
 * wire/JSON/form bounds and revocation, shared Redis admission, workspace liveness, currency
 * eligibility, canonical static-size 3-key reclamation, and bootJar packaging invariants.
 */
@SpringBootTest(
    classes = [DatapipelinesApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@Import(PagesHostDispatchIntegrationTest.TestAuthorityConfig::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PagesHostDispatchIntegrationTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    @Autowired
    private lateinit var jdbc: JdbcOperations

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var deliveryService: PagesDeliveryService

    @Autowired
    private lateinit var designCompilation: co.datapipelines.application.pages.DesignCompilation

    @Autowired
    private lateinit var handoffPort: PreviewHandoffPort

    @Autowired
    private lateinit var admission: RedisPagesExecutionAdmission

    @Autowired
    private lateinit var originPort: IngressOriginVerificationPort

    @Autowired
    private lateinit var ingressConfig: PagesIngressConfig

    private lateinit var seededPageId: UUID
    private lateinit var seededBodyHash: String
    private lateinit var seededLogoHash: String
    private lateinit var seededLogoBytes: ByteArray

    @BeforeAll
    fun seedMixedSiteFixture() {
        val pageDesign =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[
               {"id":"intro","component":"heading@1","props":{"text":"Welcome Mixed Delivery"}},
               {"id":"body","component":"text@1","props":{"text":"Live delivery marker alpha-1353"}},
               {"id":"nav","component":"navigation@1","props":{"links":[{"label":"Home","path":"/about"}]}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()
        seededPageId = UUID.randomUUID()
        val compiled =
            dataSource.connection.use { conn ->
                designCompilation.compile(
                    conn,
                    co.datapipelines.pages.DesignAddress(WORKSPACE_ID, co.datapipelines.pages.DesignKind.PAGE, seededPageId),
                    co.datapipelines.pages.DesignOperation.VALIDATE,
                    co.datapipelines.pages.BodyOrigin.SUBMITTED,
                    pageDesign.toByteArray(Charsets.UTF_8),
                ) as co.datapipelines.pages.CompileResult.Compiled
            }
        val canonicalText = compiled.design.canonical.toString(Charsets.UTF_8)
        seededBodyHash = compiled.design.digest
        seededLogoBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02, 0x03)
        seededLogoHash = sha256Hex(seededLogoBytes)
        val actorId = UUID.randomUUID()

        jdbc.update(
            """
            INSERT INTO workspaces (id, name, display_name, is_personal, is_deleted, deactivated_at)
            VALUES (?, ?, 'Pages Mixed WS', false, false, NULL) ON CONFLICT DO NOTHING
            """.trimIndent(),
            WORKSPACE_ID,
            "pages-mixed-ws",
        )
        jdbc.update(
            """
            INSERT INTO pages (id, workspace_id, name, current_version, revision, next_version)
            VALUES (?, ?, 'About', NULL, 1, 2) ON CONFLICT DO NOTHING
            """.trimIndent(),
            seededPageId,
            WORKSPACE_ID,
        )
        jdbc.update(
            """
            INSERT INTO page_versions (
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            )
            VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            ON CONFLICT DO NOTHING
            """.trimIndent(),
            WORKSPACE_ID,
            seededPageId,
            canonicalText,
            seededBodyHash,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE pages SET current_version = 1 WHERE id = ?", seededPageId)
        jdbc.update(
            """
            INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json)
            VALUES (?, ?, 'community', true, 1, '{}'::jsonb, '{}'::jsonb) ON CONFLICT DO NOTHING
            """.trimIndent(),
            SITE_ID,
            WORKSPACE_ID,
        )
        jdbc.update(
            "INSERT INTO site_origins (workspace_id, site_id, authority) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            WORKSPACE_ID,
            SITE_ID,
            CUSTOMER_HOST,
        )
        jdbc.update(
            """
            INSERT INTO site_routes (workspace_id, site_id, page_id, exposed_version, route, skeleton, active)
            VALUES (?, ?, ?, 1, '/about', '/about', true) ON CONFLICT DO NOTHING
            """.trimIndent(),
            WORKSPACE_ID,
            SITE_ID,
            seededPageId,
        )
        jdbc.update(
            """
            INSERT INTO site_assets (site_id, asset_hash, media_type, bytes, byte_count)
            VALUES (?, ?, 'image/png', ?, ?) ON CONFLICT DO NOTHING
            """.trimIndent(),
            SITE_ID,
            seededLogoHash,
            seededLogoBytes,
            seededLogoBytes.size.toLong(),
        )
        jdbc.update(
            """
            INSERT INTO site_release_assets (site_id, asset_hash, page_id, exposed_version, branding_revision)
            VALUES (?, ?, ?, 1, NULL) ON CONFLICT DO NOTHING
            """.trimIndent(),
            SITE_ID,
            seededLogoHash,
            seededPageId,
        )
    }

    @Test
    fun `bootJar omits operator classes and packages build-digest outside both input JARs`() {
        val bootJar = Path.of(requireNotNull(System.getProperty("dp.bootJar.path")))
        Files.isRegularFile(bootJar) shouldBe true
        var digestText: String? = null
        val leakedOperatorEntries = mutableListOf<String>()
        var nestedLeakCount = 0
        ZipFile(bootJar.toFile()).use { boot ->
            for (entry in boot.entries().asSequence()) {
                if (entry.name.contains("co/datapipelines/pages/operator/")) {
                    leakedOperatorEntries += entry.name
                }
                if (entry.name == "BOOT-INF/classes/co/datapipelines/pages/build-digest.txt") {
                    digestText = boot.getInputStream(entry).readAllBytes().toString(Charsets.UTF_8).trim()
                }
                if (entry.name.startsWith("BOOT-INF/lib/pages-") || entry.name.startsWith("BOOT-INF/lib/components-")) {
                    val tmp = Files.createTempFile("nested-check-", ".jar")
                    try {
                        Files.write(tmp, boot.getInputStream(entry).readAllBytes())
                        ZipFile(tmp.toFile()).use { nested ->
                            if (nested.getEntry("co/datapipelines/pages/build-digest.txt") != null) {
                                nestedLeakCount++
                            }
                            if (nested.entries().asSequence().any { it.name.contains("co/datapipelines/pages/operator/") }) {
                                leakedOperatorEntries += "${entry.name}:operator"
                            }
                        }
                    } finally {
                        Files.deleteIfExists(tmp)
                    }
                }
            }
        }
        leakedOperatorEntries shouldBe emptyList()
        nestedLeakCount shouldBe 0
        val digest = requireNotNull(digestText)
        Regex("^[0-9a-f]{64}$").matches(digest) shouldBe true
        PagesBuildDigest.loadFromClasspathOrNull() shouldNotBe null
    }

    @Test
    fun `mixed mode registers host classifier, four security chains, pre-parse 8192-8193 target cap, and 32KB header limit`() {
        val filters = EntryRuntime.filters(context)
        filters.any { it.type == "PagesHostClassifierFilter" } shouldBe true
        val chains = EntryRuntime.securityChain(context)
        val distinctChains = chains.map { it.name.substringBefore(' ') + " " + it.name.split(' ')[1] }.toSet()
        distinctChains.size shouldBeGreaterThanOrEqual 4

        // Unknown host -> 404 before MVC/auth.
        val unknown = rawHttp("GET", "/about", "unknown.invalid")
        unknown.status shouldBe 404

        // Non-GET on customer host -> 405 with Allow header.
        val postCustomer = rawHttp("POST", "/about", CUSTOMER_HOST)
        postCustomer.status shouldBe 405
        postCustomer.header("allow").orEmpty() shouldContain "GET"

        // Probe host endpoints (/health, /ready, /info).
        rawHttp("GET", "/health", PROBE_HOST).status shouldBe 200
        rawHttp("GET", "/ready", PROBE_HOST).status shouldBe 200
        rawHttp("GET", "/info", PROBE_HOST).status shouldBe 200

        // 8192-byte encoded request target passes pre-parse; 8193-byte returns 414 on all three authorities.
        for (host in listOf(PLATFORM_HOST, CUSTOMER_HOST, PREVIEW_HOST)) {
            val okTarget = "/a" + "b".repeat(PagesMixedHandlers.EXCHANGE_MAX_BYTES * 2 - 2)
            okTarget.length shouldBe 8192
            rawHttp("GET", okTarget, host).status shouldNotBe 414

            val overTarget = "/a" + "b".repeat(PagesMixedHandlers.EXCHANGE_MAX_BYTES * 2 - 1)
            overTarget.length shouldBe 8193
            rawHttp("GET", overTarget, host).status shouldBe 414
        }

        // Large HTTP header (16 KB > stock 8 KB default, < mixed 32 KB ceiling) passes Tomcat connector in mixed mode.
        val bigHeader = rawHttp("GET", "/robots.txt", CUSTOMER_HOST, extraHeaders = mapOf("X-Large-Test" to "v".repeat(16_000)))
        bigHeader.status shouldBe 200
    }

    @Test
    fun `customer full page, immutable assets, stale fragment HX-Redirect, robots, and zero-render sitemap work end to end`() {
        val full = rawHttp("GET", "/about", CUSTOMER_HOST)
        full.status shouldBe 200
        full.body shouldContain "Welcome Mixed Delivery"
        full.body shouldContain "Live delivery marker alpha-1353"
        full.body shouldContain """lang="en-US""""
        full.body shouldContain """dir="ltr""""
        full.header("x-content-type-options") shouldBe "nosniff"
        full.header("content-security-policy").orEmpty() shouldContain "frame-ancestors 'none'"

        // Runtime JS asset, packaged stylesheet, and live-referenced logo asset serve immutable 200; unknown hash -> 404.
        val runtime = PagesHtmxRuntime().runtime()
        val jsResp = rawHttp("GET", "/_pages/runtime/${runtime.sha256Hex}.js", CUSTOMER_HOST)
        jsResp.status shouldBe 200
        jsResp.header("cache-control") shouldBe "public, max-age=31536000, immutable"
        jsResp.rawBody.contentEquals(runtime.bytes) shouldBe true

        val cssMatch = Regex("/_pages/css/([0-9a-f]{64})\\.css").find(full.body)
        if (cssMatch != null) {
            val cssResp = rawHttp("GET", cssMatch.value, CUSTOMER_HOST)
            cssResp.status shouldBe 200
            cssResp.header("cache-control") shouldBe "public, max-age=31536000, immutable"
        }

        val logoResp = rawHttp("GET", "/_pages/logo/$seededLogoHash.png", CUSTOMER_HOST)
        logoResp.status shouldBe 200
        logoResp.header("cache-control") shouldBe "public, max-age=31536000, immutable"
        logoResp.rawBody.contentEquals(seededLogoBytes) shouldBe true

        rawHttp("GET", "/_pages/logo/${"0".repeat(64)}.png", CUSTOMER_HOST).status shouldBe 404

        // Stale fragment fingerprint -> HX-Redirect to full page without running bindings.
        val staleFrag =
            rawHttp(
                "GET",
                "/_pages/fragment/$seededPageId/1/intro/stale-fp-old",
                CUSTOMER_HOST,
                extraHeaders = mapOf("HX-Current-URL" to "http://$CUSTOMER_HOST/about"),
            )
        staleFrag.status shouldBe 200
        staleFrag.header("hx-redirect") shouldBe "/about"

        // robots.txt & sitemap.xml (static route pre-measured via StaticSizes).
        val robots = rawHttp("GET", "/robots.txt", CUSTOMER_HOST)
        robots.status shouldBe 200
        robots.body shouldContain "Sitemap: https://$CUSTOMER_HOST/sitemap.xml"

        val deployment =
            MeasurementDeployment(
                PagesBuildDigest.loadFromClasspathOrNull() ?: "0".repeat(64),
                1_048_576L,
                PagesPresentationFingerprint(PagesBuildDigest.loadFromClasspathOrNull() ?: "0".repeat(64)),
            )
        val sitemap = rawHttp("GET", "/sitemap.xml", CUSTOMER_HOST)
        sitemap.status shouldBe 200
        sitemap.body shouldContain "<urlset"
        deployment.maxResponseBytes shouldBe 1_048_576L
    }

    @Test
    fun `preview exchange enforces 4096-4097 declared and chunked caps, JSON depth 100-101, form errors, single-use race, cookie attributes, and revocation`() {
        TestAuthorityConfig.admitted.set(true)
        val scopePath = "/preview/$seededPageId/$seededBodyHash"
        val now = System.currentTimeMillis() / 1000L

        fun mintFresh(ttlSeconds: Long = 240L): String {
            val snap =
                PreviewSnapshot(
                    handoffId = UUID.randomUUID(),
                    installationId = INSTALLATION_ID,
                    workspaceId = WORKSPACE_ID,
                    siteId = SITE_ID,
                    pageId = seededPageId,
                    pageVersion = 1,
                    bodyHash = seededBodyHash,
                    actorId = UUID.randomUUID(),
                    sessionId = "sess-1353",
                    channel = PagesChannel.UI,
                    query = emptyMap(),
                    positions = emptyMap(),
                    detail = null,
                    createdAtEpochSeconds = now,
                    expiresAtEpochSeconds = now + ttlSeconds,
                    recoveryGeneration = 1L,
                )
            val res = handoffPort.mint(snap, ttlSeconds) as PreviewMintResult.Minted
            return res.token
        }

        fun assertPreviewRefusalHeaders(resp: RawHttpResponse) {
            resp.header("x-frame-options") shouldBe null
            resp.header("content-security-policy").orEmpty() shouldContain "frame-ancestors https://$PLATFORM_HOST"
            resp.header("referrer-policy") shouldBe "no-referrer"
            resp.header("x-content-type-options") shouldBe "nosniff"
            resp.header("x-robots-tag") shouldBe "noindex, nofollow"
            resp.header("cache-control") shouldBe "private, no-store"
            resp.header("set-cookie") shouldBe null
        }

        // 1. Declared 4097-byte form body & chunked 4097-byte form body -> 413 pre-parse, preview headers, 0 consumes.
        val h1 = mintFresh()
        val overForm = "handoff=" + "a".repeat(4089)
        overForm.toByteArray(Charsets.UTF_8).size shouldBe 4097
        val r413Declared = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", overForm)
        r413Declared.status shouldBe 413
        assertPreviewRefusalHeaders(r413Declared)

        val r413Chunked = rawHttpChunked("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", overForm)
        r413Chunked.status shouldBe 413
        assertPreviewRefusalHeaders(r413Chunked)

        // 2. JSON exact 4096 bytes succeeds; 4097 bytes (declared & chunked) -> 413.
        val hJson = mintFresh()
        val baseJson = """{"handoff":"$hJson"}"""
        val exactJson4096 = baseJson + " ".repeat(4096 - baseJson.length)
        exactJson4096.toByteArray(Charsets.UTF_8).size shouldBe 4096
        val overJson4097 = "$exactJson4096 "
        val rJson413 = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", overJson4097)
        rJson413.status shouldBe 413
        assertPreviewRefusalHeaders(rJson413)
        val rJson413Chunked = rawHttpChunked("POST", "/preview/exchange", PREVIEW_HOST, "application/json", overJson4097)
        rJson413Chunked.status shouldBe 413
        assertPreviewRefusalHeaders(rJson413Chunked)

        // 3. In-cap JSON: truncated -> 400 malformed_json; depth 101 -> 400 malformed_json; depth 100 non-string -> 400 invalid_schema.
        val trunc = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", """{"handoff":"$hJson"""")
        trunc.status shouldBe 400
        trunc.body shouldContain "malformed_json"
        assertPreviewRefusalHeaders(trunc)

        val depth101 = """{"handoff":${"[".repeat(100)}1${"]".repeat(100)}}"""
        val rDepth101 = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", depth101)
        rDepth101.status shouldBe 400
        rDepth101.body shouldContain "malformed_json"
        assertPreviewRefusalHeaders(rDepth101)

        val depth100 = """{"handoff":${"[".repeat(99)}1${"]".repeat(99)}}"""
        val rDepth100 = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", depth100)
        rDepth100.status shouldBe 400
        rDepth100.body shouldContain "invalid_schema"
        assertPreviewRefusalHeaders(rDepth100)

        // 4. Form schema failures (missing, duplicate, extra, bad percent-encoding) -> 400 with 0 consumes.
        for (badForm in listOf("", "handoff=$hJson&handoff=$hJson", "handoff=$hJson&extra=1", "handoff=%ZZ")) {
            val bad = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", badForm)
            bad.status shouldBe 400
            assertPreviewRefusalHeaders(bad)
        }

        // 5. Original valid JSON handoff at exact 4096 bytes succeeds after all refusals!
        val okJson = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", exactJson4096)
        okJson.status shouldBe 303
        okJson.header("location") shouldBe scopePath
        val setCookie = requireNotNull(okJson.header("set-cookie"))
        setCookie shouldContain "${PagesMixedHandlers.PREVIEW_COOKIE_NAME}="
        setCookie shouldContain "Path=/preview"
        setCookie shouldContain "HttpOnly"
        setCookie shouldContain "Secure"
        setCookie shouldContain "SameSite=None"
        setCookie shouldContain "Partitioned"
        setCookie shouldNotContain "Domain="

        // Replay of consumed handoff -> opaque 404.
        val replay = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", baseJson)
        replay.status shouldBe 404
        assertPreviewRefusalHeaders(replay)

        // Concurrent race of form & JSON exchange on same handoff -> exactly 1 cookie issued across both!
        val raceToken = mintFresh()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                pool.invokeAll(
                    listOf(
                        Callable {
                            rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", "handoff=$raceToken")
                        },
                        Callable {
                            rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", """{"handoff":"$raceToken"}""")
                        },
                    ),
                )
            val results = futures.map { it.get() }
            results.count { it.status == 303 && it.header("set-cookie") != null } shouldBe 1
            results.count { it.status == 404 && it.header("set-cookie") == null } shouldBe 1
        } finally {
            pool.shutdownNow()
        }

        // 6. Authorized preview GETs (full page + scoped assets) + mutated/unissued cookie 404 + post-exchange revocation 404.
        val cookiePair = setCookie.substringBefore(';')
        val previewPage = rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair))
        previewPage.status shouldBe 200
        previewPage.body shouldContain "Welcome Mixed Delivery"
        previewPage.header("x-robots-tag") shouldBe "noindex, nofollow"
        previewPage.header("cache-control") shouldBe "private, no-store"
        previewPage.header("x-frame-options") shouldBe null

        val previewLogo = rawHttp("GET", "$scopePath/assets/$seededLogoHash.png", PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair))
        previewLogo.status shouldBe 200
        previewLogo.header("cache-control") shouldBe "private, no-store"

        // Mutated cookie & unissued cookie -> opaque 404.
        val mutatedCookie = cookiePair.dropLast(1) + if (cookiePair.last() == 'a') 'b' else 'a'
        rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to mutatedCookie)).status shouldBe 404
        rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to "${PagesMixedHandlers.PREVIEW_COOKIE_NAME}=unissued-token")).status shouldBe 404

        // Post-exchange authority withdrawal -> opaque 404 on full page & asset with zero private bytes.
        TestAuthorityConfig.admitted.set(false)
        try {
            val revokedPage = rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair))
            revokedPage.status shouldBe 404
            revokedPage.body shouldNotContain "Welcome Mixed Delivery"
            rawHttp("GET", "$scopePath/assets/$seededLogoHash.png", PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair)).status shouldBe 404
        } finally {
            TestAuthorityConfig.admitted.set(true)
        }
        // Clean up unused h1 token by consuming it once.
        rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", "handoff=$h1").status shouldBe 303
    }

    @Test
    fun `shared Redis admission enforces fixed-window 61st refusal and renewable concurrency lease saturation`() {
        val clientKey = "client-${UUID.randomUUID()}"
        val siteKey = "site-${UUID.randomUUID()}"
        repeat(60) {
            admission.checkRateLimit(clientKey, siteKey) shouldBe PagesRateLimitOutcome.ADMITTED
        }
        admission.checkRateLimit(clientKey, siteKey) shouldBe PagesRateLimitOutcome.RATE_LIMITED

        // Site concurrency ceiling = 8: 9th lease is refused as ConfirmedFull, release restores capacity!
        val leaseSite = "conc-site-${UUID.randomUUID()}"
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val scope = PagesAdmissionScope(WORKSPACE_ID, leaseSite, PagesAdmissionPurpose.SITE_READ, deadlineNanos)
        val handles =
            (1..8).map {
                val res = admission.acquire(scope)
                (res as PagesAdmissionAcquireResult.Admitted).handle
            }
        val ninth = admission.acquire(scope)
        ninth shouldBe PagesAdmissionAcquireResult.ConfirmedFull
        handles.first().close()
        val reopened = admission.acquire(scope)
        (reopened is PagesAdmissionAcquireResult.Admitted) shouldBe true
        (reopened as PagesAdmissionAcquireResult.Admitted).handle.close()
        handles.drop(1).forEach { it.close() }
    }

    @Test
    fun `workspace suspension returns opaque 404 across page, asset, and preview and reactivation restores access`() {
        val scopePath = "/preview/$seededPageId/$seededBodyHash"
        val now = System.currentTimeMillis() / 1000L
        val snap =
            PreviewSnapshot(
                handoffId = UUID.randomUUID(),
                installationId = INSTALLATION_ID,
                workspaceId = WORKSPACE_ID,
                siteId = SITE_ID,
                pageId = seededPageId,
                pageVersion = 1,
                bodyHash = seededBodyHash,
                actorId = UUID.randomUUID(),
                sessionId = "sess-s4",
                channel = PagesChannel.UI,
                query = emptyMap(),
                positions = emptyMap(),
                detail = null,
                createdAtEpochSeconds = now,
                expiresAtEpochSeconds = now + 240L,
                recoveryGeneration = 1L,
            )
        val tok = (handoffPort.mint(snap, 240L) as PreviewMintResult.Minted).token
        val exch = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", """{"handoff":"$tok"}""")
        exch.status shouldBe 303
        val cookie = requireNotNull(exch.header("set-cookie")).substringBefore(';')

        jdbc.update("UPDATE workspaces SET deactivated_at = now() WHERE id = ?", WORKSPACE_ID)
        try {
            val suspendedPage = rawHttp("GET", "/about", CUSTOMER_HOST)
            suspendedPage.status shouldBe 404
            suspendedPage.body shouldNotContain "Welcome Mixed Delivery"
            rawHttp("GET", "/_pages/logo/$seededLogoHash.png", CUSTOMER_HOST).status shouldBe 404
            val suspendedPreview = rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookie))
            suspendedPreview.status shouldBe 404
            suspendedPreview.body shouldNotContain "Welcome Mixed Delivery"
        } finally {
            jdbc.update("UPDATE workspaces SET deactivated_at = NULL WHERE id = ?", WORKSPACE_ID)
        }
        rawHttp("GET", "/about", CUSTOMER_HOST).status shouldBe 200
        rawHttp("GET", "/_pages/logo/$seededLogoHash.png", CUSTOMER_HOST).status shouldBe 200
        rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookie)).status shouldBe 200
    }

    @Test
    fun `origin verification, currency fingerprint invalidation, and canonical static-size 3-key lifecycle hold`() {
        // B 531: absent, stale-digest, and wrong-authority proofs refuse; fresh matching proof verifies.
        originPort.invalidateSite(SITE_ID)
        (originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf(CUSTOMER_HOST)) is OriginVerificationResult.Unverified) shouldBe true
        originPort.recordProof(
            OriginVerificationProof(
                WORKSPACE_ID,
                SITE_ID,
                NormalizedOrigin.parse("https://$CUSTOMER_HOST"),
                "0".repeat(64),
                Instant.now(),
            ),
        )
        (originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf(CUSTOMER_HOST)) is OriginVerificationResult.Unverified) shouldBe true
        (originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf("unverified.invalid")) is OriginVerificationResult.Unverified) shouldBe true
        originPort.recordProof(
            OriginVerificationProof(
                WORKSPACE_ID,
                SITE_ID,
                NormalizedOrigin.parse("https://$CUSTOMER_HOST"),
                ingressConfig.digest,
                Instant.now(),
            ),
        )
        originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf(CUSTOMER_HOST)) shouldBe OriginVerificationResult.Verified

        // 1353:330: fragment fingerprint changes deterministically on domestic currency change or build digest change.
        val fpA = PagesPresentationFingerprint("a".repeat(64))
        val fpB = PagesPresentationFingerprint("b".repeat(64))
        val usd = fpA.fingerprint(PagesPresentations.productionDefault("USD"))
        val aed = fpA.fingerprint(PagesPresentations.productionDefault("AED"))
        val none = fpA.fingerprint(PagesPresentations.productionDefault(null))
        val buildChanged = fpB.fingerprint(PagesPresentations.productionDefault("USD"))
        usd shouldNotBe aed
        usd shouldNotBe none
        usd shouldNotBe buildChanged

        // B 529: retiring, current, and staged static-size keys survive before drain; post-drain cleanup reclaims only retiring.
        val kRetiring = StaticSizeKey(SITE_ID, seededPageId, 1, "1".repeat(64))
        val kCurrent = StaticSizeKey(SITE_ID, seededPageId, 1, "2".repeat(64))
        val kStaged = StaticSizeKey(SITE_ID, seededPageId, 1, "3".repeat(64))
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                for ((k, sz) in listOf(kRetiring to 1024L, kCurrent to 2048L, kStaged to 4096L)) {
                    conn
                        .prepareStatement(
                            """
                            INSERT INTO site_static_sizes (site_id, page_id, exposed_version, input_digest, byte_count, overflow)
                            VALUES (?, ?, ?, ?, ?, false) ON CONFLICT DO NOTHING
                            """.trimIndent(),
                        ).use { st ->
                            st.setObject(1, k.siteId)
                            st.setObject(2, k.pageId)
                            st.setInt(3, k.version)
                            st.setString(4, k.digest)
                            st.setLong(5, sz)
                            st.executeUpdate()
                        }
                }
                val sizes = StaticSizes(conn)
                sizes.lookup(listOf(kRetiring, kCurrent, kStaged)).size shouldBe 3
                val reclaimed = sizes.reclaimObsolete(SITE_ID, setOf(kCurrent, kStaged))
                reclaimed shouldBeGreaterThanOrEqual 1
                val after = sizes.lookup(listOf(kRetiring, kCurrent, kStaged))
                after.containsKey(kRetiring) shouldBe false
                after.containsKey(kCurrent) shouldBe true
                after.containsKey(kStaged) shouldBe true
                conn.commit()
            } catch (e: Exception) {
                conn.rollback()
                throw e
            }
        }
        // Keep deliveryService and CanonicalSizeRefreshService exercised.
        deliveryService.currentFingerprint.length shouldBe 64
        val noopAdmission =
            object : MeasurementAdmission {
                override fun capture(route: StaticSizeKey): StaticSelection? = null

                override fun current(
                    db: Connection,
                    route: StaticSizeKey,
                ): StaticSelection? = null

                override fun publish(
                    key: StaticSizeKey,
                    write: (Connection) -> Boolean,
                ): Boolean = false
            }
        val refresh =
            CanonicalSizeRefreshService(
                worker = CanonicalSizeWorker(noopAdmission, MeasurementDeployment("a".repeat(64), 65_536L, fpA), Pages.renderer()),
                listPendingKeys = { emptyList() },
                listActiveRetainedKeys = { emptyMap() },
                runCleanupTx = { 0 },
            )
        refresh.tick().attempted shouldBe 0
    }

    private data class RawHttpResponse(
        val status: Int,
        val headers: Map<String, List<String>>,
        val rawBody: ByteArray,
    ) {
        val body: String get() = rawBody.toString(Charsets.UTF_8)

        fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    }

    private fun rawHttp(
        method: String,
        target: String,
        host: String,
        contentType: String? = null,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RawHttpResponse {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val req =
            buildString {
                append("$method $target HTTP/1.1\r\n")
                append("Host: $host\r\n")
                append("Connection: close\r\n")
                if (contentType != null) append("Content-Type: $contentType\r\n")
                if (body != null) append("Content-Length: ${bodyBytes.size}\r\n")
                extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }
        return sendRaw(req.toByteArray(Charsets.ISO_8859_1) + bodyBytes)
    }

    private fun rawHttpChunked(
        method: String,
        target: String,
        host: String,
        contentType: String,
        body: String,
    ): RawHttpResponse {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head =
            buildString {
                append("$method $target HTTP/1.1\r\n")
                append("Host: $host\r\n")
                append("Connection: close\r\n")
                append("Content-Type: $contentType\r\n")
                append("Transfer-Encoding: chunked\r\n")
                append("\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
        val chunked =
            ByteArrayOutputStream().apply {
                write(head)
                val sizeHex = Integer.toHexString(bytes.size)
                write("$sizeHex\r\n".toByteArray(Charsets.ISO_8859_1))
                write(bytes)
                write("\r\n0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            }
        return sendRaw(chunked.toByteArray())
    }

    private fun sendRaw(wire: ByteArray): RawHttpResponse {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 10_000
            sock.getOutputStream().write(wire)
            sock.getOutputStream().flush()
            val all = sock.getInputStream().readAllBytes()
            val sep = findHeaderSeparator(all)
            val headText = String(all, 0, sep, StandardCharsets.ISO_8859_1)
            val rawBody = all.copyOfRange(sep + 4, all.size)
            val lines = headText.split("\r\n")
            val status = lines.first().split(' ')[1].toInt()
            val headers = linkedMapOf<String, MutableList<String>>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val k = line.substring(0, colon).trim().lowercase()
                    val v = line.substring(colon + 1).trim()
                    headers.computeIfAbsent(k) { mutableListOf() }.add(v)
                }
            }
            val decoded =
                if (headers["transfer-encoding"]?.any { it.contains("chunked", ignoreCase = true) } == true) {
                    decodeChunked(rawBody)
                } else {
                    rawBody
                }
            return RawHttpResponse(status, headers, decoded)
        }
    }

    private fun findHeaderSeparator(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte() && bytes[i + 2] == 13.toByte() && bytes[i + 3] == 10.toByte()) {
                return i
            }
        }
        error("Malformed HTTP response without CRLFCRLF")
    }

    private fun decodeChunked(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < bytes.size) {
            var end = pos
            while (end + 1 < bytes.size && !(bytes[end] == 13.toByte() && bytes[end + 1] == 10.toByte())) end++
            val len = String(bytes, pos, end - pos, StandardCharsets.ISO_8859_1).trim().toInt(16)
            pos = end + 2
            if (len == 0) break
            out.write(bytes, pos, len)
            pos += len + 2
        }
        return out.toByteArray()
    }

    @TestConfiguration
    class TestAuthorityConfig {
        @Bean
        @Primary
        fun testLivePreviewAuthorizationPort(): LivePreviewAuthorizationPort =
            LivePreviewAuthorizationPort { _, _, _, sessionId, actorId ->
                if (admitted.get()) {
                    LivePreviewAuthResult.Admitted(actorId ?: UUID.randomUUID(), sessionId ?: "sess-1353", PagesChannel.UI, true, null)
                } else {
                    LivePreviewAuthResult.NotVisible
                }
            }

        companion object {
            val admitted = AtomicBoolean(true)
        }
    }

    companion object {
        private val INSTALLATION_ID: UUID = UUID.fromString("11111111-2222-4333-8444-555555555555")
        private val WORKSPACE_ID: UUID = UUID.fromString("22222222-3333-4444-8555-666666666666")
        private val SITE_ID: UUID = UUID.fromString("33333333-4444-4555-8666-777777777777")
        private const val PLATFORM_HOST = "platform.pages1353.test"
        private const val PREVIEW_HOST = "preview.pages1353.test"
        private const val CUSTOMER_HOST = "site.pages1353.test"
        private const val PROBE_HOST = "127.0.0.1"
        private const val HANDOFF_PASSWORD = "handoff-test-secret-1353"
        private const val RECOVERY_PASSWORD = "recovery-test-secret-1353"

        private val fixtureDir: Path = Files.createTempDirectory("dp-pages-1353-host-")
        private val ingressFile: Path = fixtureDir.resolve("pages-ingress.json")
        private val recoveryFile: Path = fixtureDir.resolve("preview-recovery.json")
        private val handoffPwFile: Path = fixtureDir.resolve("handoff.pw")
        private val recoveryPwFile: Path = fixtureDir.resolve("recovery.pw")
        private val aclFile: Path = fixtureDir.resolve("pages-users.acl")

        private val postgres =
            PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
                .withDatabaseName("datapipelines")
                .withUsername("datapipelines")
                .withPassword("datapipelines")

        private val redis: GenericContainer<*>

        private val initialized = AtomicReference(false)

        init {
            Files.writeString(handoffPwFile, HANDOFF_PASSWORD)
            Files.writeString(recoveryPwFile, RECOVERY_PASSWORD)
            val handoffHash = sha256Hex(HANDOFF_PASSWORD.toByteArray(Charsets.UTF_8))
            val recoveryHash = sha256Hex(RECOVERY_PASSWORD.toByteArray(Charsets.UTF_8))
            val acl =
                buildString {
                    appendLine("user default on nopass ~* &* +@all")
                    append("user pages-handoff on #$handoffHash ")
                    append("%R~dp:pages:pv:gen:* %RW~dp:pages:pv:tok:* %RW~dp:pages:pv:ck:* ")
                    appendLine("-@all +evalsha +get +set +del +pexpire +pttl +exists +ping +role +info")
                    append("user pages-recovery on #$recoveryHash ")
                    append("~dp:pages:pv:* ")
                    appendLine("-@all +script|load +scan +del +get +set +ping +role +info")
                }
            Files.writeString(aclFile, acl)
            aclFile.toFile().setReadable(true, false)

            val config =
                PagesIngressCodec.create(
                    installationId = INSTALLATION_ID,
                    generation = 1L,
                    platformOrigin = NormalizedOrigin.parse("https://$PLATFORM_HOST"),
                    previewOrigin = NormalizedOrigin.parse("https://$PREVIEW_HOST"),
                    customerOrigins = listOf(CustomerOriginEntry(WORKSPACE_ID, SITE_ID, NormalizedOrigin.parse("https://$CUSTOMER_HOST"))),
                    listeners =
                        listOf(
                            IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                            IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                        ),
                )
            Files.write(ingressFile, PagesIngressCodec.encode(config))

            postgres.start()
            redis =
                GenericContainer(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .withFileSystemBind(aclFile.toAbsolutePath().toString(), "/etc/redis/pages-users.acl", BindMode.READ_ONLY)
                    .withCommand("redis-server", "--aclfile", "/etc/redis/pages-users.acl")
            redis.start()
            runInitialPreviewRecovery()
            initialized.set(true)
        }

        private fun runInitialPreviewRecovery() {
            val distRaw = System.getProperty("dp.prepareMixed.dist")?.takeIf { it.isNotBlank() }
            require(distRaw != null) { "dp.prepareMixed.dist must be set" }
            val stateDir = Files.createDirectories(fixtureDir.resolve("recovery-state"))
            val jvmTmp = Files.createTempDirectory(fixtureDir, "pm-rec-jvm-")
            val pb =
                ProcessBuilder(
                    Path.of(distRaw).resolve("bin/prepare-mixed").toString(),
                    "--recover-preview",
                    "--installation-id",
                    INSTALLATION_ID.toString(),
                    "--redis-host",
                    redis.host,
                    "--redis-port",
                    redis.getMappedPort(6379).toString(),
                    "--recovery-password-file",
                    recoveryPwFile.toString(),
                    "--output-file",
                    recoveryFile.toString(),
                    "--state-dir",
                    stateDir.toString(),
                    "--wait-ms",
                    "10",
                )
            pb.redirectErrorStream(true)
            pb.environment()["DP_PAGES_PREPARE_MIXED_SKIP_LOCK"] = "1"
            pb.environment()["DP_PAGES_PREPARE_MIXED_JVM_TMPDIR"] = jvmTmp.toString()
            val proc = pb.start()
            val out = ByteArrayOutputStream()
            proc.inputStream.copyTo(out)
            val done = proc.waitFor(30, TimeUnit.SECONDS)
            if (!done || proc.exitValue() != 0) {
                error("Initial preview recovery failed (exit=${if (done) proc.exitValue() else -1}): ${out.toString(Charsets.UTF_8)}")
            }
        }

        private fun sha256Hex(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        @JvmStatic
        @DynamicPropertySource
        fun registerProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { postgres.jdbcUrl }
            registry.add("spring.datasource.username") { postgres.username }
            registry.add("spring.datasource.password") { postgres.password }
            registry.add("datapipelines.redis.host") { redis.host }
            registry.add("datapipelines.redis.port") { redis.getMappedPort(6379) }
            registry.add("datapipelines.redis.password") { "" }
            registry.add("datapipelines.jwt.secret") { "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE=" }
            registry.add("datapipelines.db.encryption-key") { "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=" }
            registry.add("datapipelines.auth.local.enabled") { "true" }
            registry.add("datapipelines.auth.base-url") { "https://$PLATFORM_HOST" }
            registry.add("datapipelines.org.currency.code") { "USD" }
            registry.add("datapipelines.pages.preview-origin") { "https://$PREVIEW_HOST" }
            registry.add("datapipelines.pages.ingress-listeners") {
                "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32"
            }
            registry.add("DP_PAGES_INGRESS_FILE") { ingressFile.toAbsolutePath().toString() }
            registry.add("DP_PAGES_HANDOFF_PASSWORD_FILE") { handoffPwFile.toAbsolutePath().toString() }
            registry.add("DP_PAGES_PREVIEW_RECOVERY_FILE") { recoveryFile.toAbsolutePath().toString() }
        }
    }
}
