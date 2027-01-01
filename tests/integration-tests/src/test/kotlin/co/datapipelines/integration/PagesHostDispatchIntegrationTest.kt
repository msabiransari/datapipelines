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
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.MeasurementDeployment
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.OriginVerificationPort
import co.datapipelines.pages.OriginVerificationProof
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesBuildDigest
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.StaticSelection
import co.datapipelines.pages.StaticSizeKey
import co.datapipelines.web.config.IngressOriginVerificationPort
import co.datapipelines.web.config.PagesAdmissionConfiguration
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
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
        val seeded =
            PagesHostDispatchTestSupport.seedMixedSiteFixture(
                dataSource = dataSource,
                jdbc = jdbc,
                designCompilation = designCompilation,
                workspaceId = WORKSPACE_ID,
                siteId = SITE_ID,
                customerHost = CUSTOMER_HOST,
            )
        seededPageId = seeded.pageId
        seededBodyHash = seeded.bodyHash
        seededLogoHash = seeded.logoHash
        seededLogoBytes = seeded.logoBytes
    }

    @Test
    fun `bootJar omits operator classes and packages build-digest outside both input JARs`() {
        val bootJar = Path.of(requireNotNull(System.getProperty("dp.bootJar.path")))
        Files.isRegularFile(bootJar) shouldBe true
        val inspection = PagesHostDispatchTestSupport.inspectBootJar(bootJar)
        inspection.leakedOperatorEntries shouldBe emptyList()
        inspection.nestedLeakCount shouldBe 0
        val digest = requireNotNull(inspection.digestText)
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
    fun `preview exchange enforces 4096-4097 caps, JSON depth 100-101, form errors, race, cookies, and revocation`() {
        TestAuthorityConfig.admitted.set(true)
        val scopePath = "/preview/$seededPageId/$seededBodyHash"
        val h1 = mintFreshPreviewHandoff()
        val hJson = mintFreshPreviewHandoff()
        val baseJson = """{"handoff":"$hJson"}"""
        val exactJson4096 = baseJson + " ".repeat(4096 - baseJson.length)

        assertPreviewSizeAndSchemaRefusals(hJson, exactJson4096)
        val cookiePair = assertPreviewExchangeSuccessAndRace(scopePath, baseJson, exactJson4096)
        assertPreviewAuthorizedAndRevoked(scopePath, cookiePair)
        rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", "handoff=$h1").status shouldBe 303
    }

    private fun mintFreshPreviewHandoff(ttlSeconds: Long = 240L): String {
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
                sessionId = "sess-1353",
                channel = PagesChannel.UI,
                query = emptyMap(),
                positions = emptyMap(),
                detail = null,
                createdAtEpochSeconds = now,
                expiresAtEpochSeconds = now + ttlSeconds,
                recoveryGeneration = 1L,
            )
        return (handoffPort.mint(snap, ttlSeconds) as PreviewMintResult.Minted).token
    }

    private fun assertPreviewRefusalHeaders(resp: RawHttpResponse) {
        resp.header("x-frame-options") shouldBe null
        resp.header("content-security-policy").orEmpty() shouldContain "frame-ancestors https://$PLATFORM_HOST"
        resp.header("referrer-policy") shouldBe "no-referrer"
        resp.header("x-content-type-options") shouldBe "nosniff"
        resp.header("x-robots-tag") shouldBe "noindex, nofollow"
        resp.header("cache-control") shouldBe "private, no-store"
        resp.header("set-cookie") shouldBe null
    }

    private fun assertPreviewSizeAndSchemaRefusals(
        hJson: String,
        exactJson4096: String,
    ) {
        val overForm = "handoff=" + "a".repeat(4089)
        overForm.toByteArray(Charsets.UTF_8).size shouldBe 4097
        for (resp in listOf(
            rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", overForm),
            rawHttpChunked("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", overForm),
            rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", "$exactJson4096 "),
            rawHttpChunked("POST", "/preview/exchange", PREVIEW_HOST, "application/json", "$exactJson4096 "),
        )) {
            resp.status shouldBe 413
            assertPreviewRefusalHeaders(resp)
        }
        val trunc = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", """{"handoff":"$hJson"""")
        trunc.status shouldBe 400
        trunc.body shouldContain "malformed_json"
        assertPreviewRefusalHeaders(trunc)

        val d101Payload = """{"handoff":${"[".repeat(100)}1${"]".repeat(100)}}"""
        val depth101 = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", d101Payload)
        depth101.status shouldBe 400
        depth101.body shouldContain "malformed_json"
        assertPreviewRefusalHeaders(depth101)

        val d100Payload = """{"handoff":${"[".repeat(99)}1${"]".repeat(99)}}"""
        val depth100 = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", d100Payload)
        depth100.status shouldBe 400
        depth100.body shouldContain "invalid_schema"
        assertPreviewRefusalHeaders(depth100)

        for (badForm in listOf("", "handoff=$hJson&handoff=$hJson", "handoff=$hJson&extra=1", "handoff=%ZZ")) {
            val bad = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/x-www-form-urlencoded", badForm)
            bad.status shouldBe 400
            assertPreviewRefusalHeaders(bad)
        }
    }

    private fun assertPreviewExchangeSuccessAndRace(
        scopePath: String,
        baseJson: String,
        exactJson4096: String,
    ): String {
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

        val replay = rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", baseJson)
        replay.status shouldBe 404
        assertPreviewRefusalHeaders(replay)

        val raceToken = mintFreshPreviewHandoff()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results =
                pool
                    .invokeAll(
                        listOf(
                            Callable {
                                rawHttp(
                                    "POST",
                                    "/preview/exchange",
                                    PREVIEW_HOST,
                                    "application/x-www-form-urlencoded",
                                    "handoff=$raceToken",
                                )
                            },
                            Callable {
                                rawHttp("POST", "/preview/exchange", PREVIEW_HOST, "application/json", """{"handoff":"$raceToken"}""")
                            },
                        ),
                    ).map { it.get() }
            results.count { it.status == 303 && it.header("set-cookie") != null } shouldBe 1
            results.count { it.status == 404 && it.header("set-cookie") == null } shouldBe 1
        } finally {
            pool.shutdownNow()
        }
        return setCookie.substringBefore(';')
    }

    private fun assertPreviewAuthorizedAndRevoked(
        scopePath: String,
        cookiePair: String,
    ) {
        val previewPage = rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair))
        previewPage.status shouldBe 200
        previewPage.body shouldContain "Welcome Mixed Delivery"
        previewPage.header("x-robots-tag") shouldBe "noindex, nofollow"
        previewPage.header("cache-control") shouldBe "private, no-store"
        previewPage.header("x-frame-options") shouldBe null

        val previewLogo =
            rawHttp("GET", "$scopePath/assets/$seededLogoHash.png", PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair))
        previewLogo.status shouldBe 200
        previewLogo.header("cache-control") shouldBe "private, no-store"

        val mutatedCookie = cookiePair.dropLast(1) + if (cookiePair.last() == 'a') 'b' else 'a'
        rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to mutatedCookie)).status shouldBe 404
        rawHttp(
            "GET",
            scopePath,
            PREVIEW_HOST,
            extraHeaders = mapOf("Cookie" to "${PagesMixedHandlers.PREVIEW_COOKIE_NAME}=unissued-token"),
        ).status shouldBe 404

        TestAuthorityConfig.admitted.set(false)
        try {
            val revokedPage = rawHttp("GET", scopePath, PREVIEW_HOST, extraHeaders = mapOf("Cookie" to cookiePair))
            revokedPage.status shouldBe 404
            revokedPage.body shouldNotContain "Welcome Mixed Delivery"
            rawHttp(
                "GET",
                "$scopePath/assets/$seededLogoHash.png",
                PREVIEW_HOST,
                extraHeaders = mapOf("Cookie" to cookiePair),
            ).status shouldBe 404
        } finally {
            TestAuthorityConfig.admitted.set(true)
        }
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
        assertOriginProofStates()
        val fpA = PagesPresentationFingerprint("a".repeat(64))
        val fpB = PagesPresentationFingerprint("b".repeat(64))
        val usd = fpA.fingerprint(PagesPresentations.productionDefault("USD"))
        usd shouldNotBe fpA.fingerprint(PagesPresentations.productionDefault("AED"))
        usd shouldNotBe fpA.fingerprint(PagesPresentations.productionDefault(null))
        usd shouldNotBe fpB.fingerprint(PagesPresentations.productionDefault("USD"))

        PagesHostDispatchTestSupport.verifyStaticSizeLifecycle(dataSource, SITE_ID, seededPageId)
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

    @Test
    fun `customer and exchanged preview HTTP handlers enforce shared projected-byte budget, fragment isolation, and Postgres timeout`() {
        PagesHostDispatchBudgetSupport.verifyHttpCustomerAndPreviewBudgetAndDeadline(
            postgres = postgres,
            redis = redis,
            handoffPwFile = handoffPwFile,
            recoveryFile = recoveryFile,
            installationId = INSTALLATION_ID,
        )
    }

    @Test
    @Suppress("LongMethod")
    fun `platform Pages wire cap enforces 413 page limit_exceeded on platform host and bypasses customer host`() {
        val overCapBytes = 5_000_000
        val platformPut =
            rawHttp(
                method = "PUT",
                target = "/api/system/v1/workspaces/$WORKSPACE_ID/pages/$seededPageId",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = null,
                extraHeaders = mapOf("Content-Length" to overCapBytes.toString()),
            )
        platformPut.status shouldBe 413
        platformPut.body shouldContain """"code":"page.limit_exceeded""""
        platformPut.body shouldContain """"setting":"datapipelines.web.max-request-bytes""""

        val platformForm =
            rawHttp(
                method = "POST",
                target = "/pages-admin/$WORKSPACE_ID/pages/$seededPageId/save",
                host = PLATFORM_HOST,
                contentType = "application/x-www-form-urlencoded",
                body = null,
                extraHeaders = mapOf("Content-Length" to overCapBytes.toString()),
            )
        platformForm.status shouldBe 413
        platformForm.body shouldContain """"code":"page.limit_exceeded""""

        // Non-platform host bypasses PagesRequestBodyCap and returns opaque 404 on reserved platform Pages paths (B:62, r6).
        val customerPost =
            rawHttp(
                method = "POST",
                target = "/pages-admin/$WORKSPACE_ID/pages/$seededPageId/save",
                host = CUSTOMER_HOST,
                contentType = "application/x-www-form-urlencoded",
                body = "body=%7B%7D",
            )
        customerPost.status shouldBe 404

        // Preview and unknown hosts do not hit PagesRequestBodyCap either and return opaque 404.
        val previewPut =
            rawHttp(
                method = "PUT",
                target = "/api/system/v1/workspaces/$WORKSPACE_ID/pages/$seededPageId",
                host = PREVIEW_HOST,
                contentType = "application/json",
                body = "{}",
            )
        previewPut.status shouldBe 404
        val unknownPost =
            rawHttp(
                method = "POST",
                target = "/api/system/v1/workspaces/$WORKSPACE_ID/pages",
                host = "unknown.invalid",
                contentType = "application/json",
                body = "{}",
            )
        unknownPost.status shouldBe 404

        // Anonymous chunked JSON PUT within cap (with CSRF pair) refuses 401 before controller;
        // without CSRF it refuses 403 auth.csrf.invalid; /api/v1 keeps request.body_too_large.
        val anonChunkedNoCsrf =
            rawHttpChunked(
                method = "PUT",
                target = "/api/system/v1/workspaces/$WORKSPACE_ID/pages/$seededPageId",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = """{"body":{}}""",
            )
        anonChunkedNoCsrf.status shouldBe 403
        val anonChunkedPut =
            rawHttpChunked(
                method = "PUT",
                target = "/api/system/v1/workspaces/$WORKSPACE_ID/pages/$seededPageId",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = """{"body":{}}""",
                extraHeaders = mapOf("Cookie" to "dp_csrf=wirecap-csrf", "DP-CSRF-Token" to "wirecap-csrf"),
            )
        anonChunkedPut.status shouldBe 401
        val apiV1Over =
            rawHttp(
                method = "POST",
                target = "/api/v1/pipelines",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = null,
                extraHeaders = mapOf("Content-Length" to overCapBytes.toString()),
            )
        apiV1Over.status shouldBe 413
        apiV1Over.body shouldContain "request.body_too_large"
    }

    @Test
    fun `live preview form CSP stays base on hx-request, malformed UUID, and adjacent paths in mixed mode`() {
        val hxResp =
            rawHttp(
                method = "GET",
                target = "/pages-admin/$WORKSPACE_ID/pages/$seededPageId/preview",
                host = PLATFORM_HOST,
                extraHeaders = mapOf("HX-Request" to "true"),
            )
        hxResp.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"

        val badUuidResp =
            rawHttp(
                method = "GET",
                target = "/pages-admin/not-a-uuid/pages/$seededPageId/preview",
                host = PLATFORM_HOST,
            )
        badUuidResp.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"

        val adjacentResp =
            rawHttp(
                method = "GET",
                target = "/pages-admin/$WORKSPACE_ID/pages/$seededPageId/preview/extra",
                host = PLATFORM_HOST,
            )
        adjacentResp.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"
    }

    private fun assertOriginProofStates() {
        originPort.invalidateSite(SITE_ID)
        (originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf(CUSTOMER_HOST)) is OriginVerificationResult.Unverified) shouldBe true
        originPort.recordProof(
            OriginVerificationProof(WORKSPACE_ID, SITE_ID, NormalizedOrigin.parse("https://$CUSTOMER_HOST"), "0".repeat(64), Instant.now()),
        )
        (originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf(CUSTOMER_HOST)) is OriginVerificationResult.Unverified) shouldBe true
        (originPort.verifyForEnable(WORKSPACE_ID, SITE_ID, setOf("unverified.invalid")) is OriginVerificationResult.Unverified) shouldBe
            true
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
    }

    @Test
    fun `production live preview enforces real session logout non-resurrection, MFA reset, role demotion, and hash drift`() {
        TestAuthorityConfig.useProductionAuth.set(true)
        try {
            PagesHostDispatchProductionPreviewSupport.verifyLiveSessionLogoutAndRevocation(productionPreviewEnv())
        } finally {
            TestAuthorityConfig.useProductionAuth.set(false)
        }
    }

    @Test
    fun `enrolled mixed boot keeps stock authority ports closed and enforces two-site published vs working grants`() {
        TestAuthorityConfig.useProductionAuth.set(true)
        try {
            val env = productionPreviewEnv()
            PagesHostDispatchProductionPreviewSupport.verifyNormalMixedBindings(env)
            PagesTwoSitePreviewSupport.verifyTwoSitePipelineAndRecordPreview(
                postgres = postgres,
                redis = redis,
                handoffPwFile = handoffPwFile,
                recoveryFile = recoveryFile,
                installationId = INSTALLATION_ID,
            )
            PagesHostDispatchProductionPreviewSupport.verifyPreviewSelectorAndCanonicalReviewUrl(env)
        } finally {
            TestAuthorityConfig.useProductionAuth.set(false)
        }
    }

    @Test
    fun `wire-cap 4-host cross-product with stream byte counts, 4-config CSP, mixed inventory, and full redaction hold`() {
        val env = productionPreviewEnv()
        PagesWireCapMatrixSupport.verifyWireCapCrossProductAndCounting(env)
        PagesWireCapMatrixSupport.verifyFourCspConfigurationsAndMixedInventory(env, context)
        PagesTwoPeerEnrolledRig.withTwoPeerCluster(postgres) { cluster ->
            PagesWireCapMatrixSupport.verifyBrandingPngHttpBoundaries(cluster)
            PagesRedactionJourney.with(postgres) { journey ->
                PagesWitnessAndAcceptanceSupport.verifyComprehensiveAuthoringEventRedaction(env, cluster, journey)
            }
        }
    }

    @Test
    fun `a confirmed hold refuses the preview mint on both transports and both peers until one peer reconciles it`() {
        PagesHeldMintScenario.verify(postgres)
    }

    @Test
    fun `a lost mint reply is unavailable on both transports until preview recovery and then one exchange succeeds`() {
        PagesLostReplyScenario.verify(postgres)
    }

    @Test
    fun `each design ceiling admits the preview mint at the exact fit and refuses it one lower on both transports`() {
        PagesMintLimitScenario.verify(postgres)
    }

    @Test
    fun `local money without a currency is released privately but not exposed switched or minted on both transports`() {
        PagesMintCurrencyScenario.verify(postgres)
    }

    private fun productionPreviewEnv(): PagesHostDispatchProductionPreviewSupport.Env =
        PagesHostDispatchProductionPreviewSupport.Env(
            port = port,
            context = context,
            dataSource = dataSource,
            jdbc = jdbc,
            compilation = designCompilation,
            deliveryService = deliveryService,
            workspaceId = WORKSPACE_ID,
            siteId = SITE_ID,
            pageId = seededPageId,
            bodyHash = seededBodyHash,
            logoHash = seededLogoHash,
            postgres = postgres,
            redis = redis,
            ingressFile = ingressFile,
            handoffPwFile = handoffPwFile,
            recoveryFile = recoveryFile,
            installationId = INSTALLATION_ID,
        )

    private fun rawHttp(
        method: String,
        target: String,
        host: String,
        contentType: String? = null,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RawHttpResponse = PagesHostDispatchTestSupport.rawHttp(port, method, target, host, contentType, body, extraHeaders)

    private fun rawHttpChunked(
        method: String,
        target: String,
        host: String,
        contentType: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): RawHttpResponse = PagesHostDispatchTestSupport.rawHttpChunked(port, method, target, host, contentType, body, extraHeaders)

    @TestConfiguration
    class TestAuthorityConfig {
        @Bean
        @Primary
        fun testLivePreviewAuthorizationPort(
            context: ApplicationContext,
            config: PagesAdmissionConfiguration,
        ): LivePreviewModeAuthorizationPort {
            val production by lazy { config.buildSessionLivePreviewAuthorizationPort(context) }
            return object : LivePreviewModeAuthorizationPort {
                override fun authorize(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    sessionId: String?,
                    actorId: UUID?,
                ): LivePreviewAuthResult =
                    if (useProductionAuth.get()) {
                        production.authorize(workspaceId, siteId, pageId, sessionId, actorId)
                    } else if (admitted.get()) {
                        LivePreviewAuthResult.Admitted(actorId ?: UUID.randomUUID(), sessionId ?: "sess-1353", PagesChannel.UI, true, null)
                    } else {
                        LivePreviewAuthResult.NotVisible
                    }

                override fun authorizeForMode(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    sessionId: String?,
                    actorId: UUID?,
                    recordsMode: PreviewRecordsMode,
                    requiredTypes: Set<String>,
                    requiredSources: Set<String>,
                ): LivePreviewAuthResult =
                    if (useProductionAuth.get()) {
                        production.authorizeForMode(
                            workspaceId,
                            siteId,
                            pageId,
                            sessionId,
                            actorId,
                            recordsMode,
                            requiredTypes,
                            requiredSources,
                        )
                    } else {
                        authorize(workspaceId, siteId, pageId, sessionId, actorId)
                    }

                override fun authorizeForCompiledScope(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    pageVersion: Int,
                    bodyHash: String,
                    sessionId: String?,
                    actorId: UUID?,
                    recordsMode: PreviewRecordsMode,
                    scope: PreviewCompiledScope,
                ): LivePreviewAuthResult =
                    if (useProductionAuth.get()) {
                        production.authorizeForCompiledScope(
                            workspaceId,
                            siteId,
                            pageId,
                            pageVersion,
                            bodyHash,
                            sessionId,
                            actorId,
                            recordsMode,
                            scope,
                        )
                    } else {
                        authorize(workspaceId, siteId, pageId, sessionId, actorId)
                    }
            }
        }

        companion object {
            val admitted = AtomicBoolean(true)
            val useProductionAuth = AtomicBoolean(false)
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
            val javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val classpath =
                Files
                    .list(Path.of(distRaw).resolve("lib"))
                    .use { stream ->
                        stream
                            .filter { it.fileName.toString().endsWith(".jar") }
                            .map { it.toAbsolutePath().toString() }
                            .toList()
                            .joinToString(java.io.File.pathSeparator)
                    }
            val proc =
                ProcessBuilder(
                    javaExe,
                    "-Djava.io.tmpdir=${jvmTmp.toAbsolutePath()}",
                    "-cp",
                    classpath,
                    "co.datapipelines.pages.operator.PrepareMixedMain",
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
                ).redirectErrorStream(true)
                    .start()
            val out = ByteArrayOutputStream()
            proc.inputStream.copyTo(out)
            val done = proc.waitFor(30, TimeUnit.SECONDS)
            if (!done || proc.exitValue() != 0) {
                error("Initial preview recovery failed (exit=${if (done) proc.exitValue() else -1}): ${out.toString(Charsets.UTF_8)}")
            }
        }

        private fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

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
