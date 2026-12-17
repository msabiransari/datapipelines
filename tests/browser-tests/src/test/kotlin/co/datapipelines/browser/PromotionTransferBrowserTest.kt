package co.datapipelines.browser

import co.datapipelines.DatapipelinesApplication
import com.jayway.jsonpath.JsonPath
import com.microsoft.playwright.Page
import com.microsoft.playwright.Route
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.mkammerer.argon2.Argon2Factory
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * #1291 Gate 3 — The single promotion transfer browser suite.
 *
 * Covers both:
 * 1. Scripted envelope v1 peer cases over the shared browser harness: uniform `selection` inputs
 *    (`family|encodedIdentity`), staged API results without key counts or callability text across
 *    all three binding cases, legacy level-1 peer refusal (`pipeline.promotion.steps_unsupported`
 *    with 0 pushes), one-form / non-promoter read-only arm, ordering, refusal, dropped reply +
 *    durable progress on reload + resume, A22 budget pause + resume, lake warnings (51 warnings,
 *    50 rows, XSS-safe, light & dark), lake pre-flight question, and light/dark screenshots.
 * 2. A distinct real two-context scenario with two separate Spring application contexts on distinct
 *    loopback ports, separate PostgreSQL and Redis instances, isolated peer configuration, and an
 *    HTTP fault relay forwarding real HTTP — driven by a signed-in human through the real CSRF form
 *    across all seven registered families (including rank-7 `composite_rule` via `ServiceLoader`),
 *    dropped final reply after real target commit, reload, and durable resume.
 */
@Suppress("LargeClass", "TooManyFunctions")
class PromotionTransferBrowserTest : BrowserSuite() {
    @BeforeEach
    fun freshScript() {
        script.clear()
        pushBodies.clear()
        storedReceipts.clear()
        stubLevel = API_LEVEL
        legacyWithoutEnvelope = false
        lakeMember = false
        lakeState.set("available")
        questionBodies.clear()
        requestLog.clear()
    }

    // ------------------------------------------------------------------ Gate 3: staged API & legacy peer

    @Test
    fun `an API ticked alone is promoted staged without key counts or callability text across all three binding cases`() {
        val fixture = promotableFixture("api")
        val cases = listOf("callable", "unbound", "no-live-key")
        cases.forEachIndexed { index, _ ->
            val path = "/txk/v1/${fixture.suffix}/r$index"
            publishGet(path, fixture.pipeline)
            val prerequisites = if (index == 0) 2 else 0
            repeat(prerequisites + 1) { script += Reply.Answer() }

            press(listOf("api_endpoint" to path), expectedPushes = prerequisites + 1)

            val lastPush = pushBodies.last()
            JsonPath.read<String>(lastPush, "$.family") shouldBe "api_endpoint"
            JsonPath.read<Boolean>(lastPush, "$.stage_required") shouldBe true
            JsonPath.read<List<String>>(lastPush, "$.entries[0].identity") shouldBe listOf(path, "GET")
            JsonPath.read<String>(lastPush, "$.entries[0].payload.path") shouldBe path
            JsonPath.read<String>(lastPush, "$.entries[0].payload.method") shouldBe "GET"

            val api = page.locator("[data-promotion-step=applied] [data-promotion-object]").last()
            api.locator("[data-promotion-api-method]").innerText() shouldBe "GET"
            api.locator("[data-promotion-api-path]").innerText() shouldBe path
            api.locator("[data-promotion-visibility=staged]").count() shouldBe 1
            api.locator("[data-promotion-api-keys]").count() shouldBe 0
            val content = page.content()
            content shouldNotContain "can call"
            content shouldNotContain "binds a key"
        }
        page.reload()
        page.waitForSelector("#app-main")
        page.locator("[data-promotion-result]").count() shouldBe 0
    }

    @Test
    fun `a legacy level-1 peer without envelope_version refuses with steps_unsupported and zero pushes`() {
        val fixture = promotableFixture("lvl1")
        publishGet("/txk/v1/${fixture.suffix}/one", fixture.pipeline)
        stubLevel = 1
        legacyWithoutEnvelope = true

        page.navigate("$baseUrl/promotion")
        page.waitForSelector("#app-main")

        page.content() shouldContain "pipeline.promotion.steps_unsupported"
        page.locator("form[data-promotion-form]").count() shouldBe 0
        pushBodies.size shouldBe 0
    }

    @Test
    fun `the page offers the transfer families to a promoter with uniform selection inputs, light and dark`() {
        startTrace()
        val admin = remember(seedLocalUser(uniqueEmail("promo-tx-admin"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")

        val suffix = "p" + suffix()
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Transfer rows", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:tx_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        val pipeline = createReleasedPipelineFixture(suffix)
        createReleasedVisualization(suffix)
        createReleasedDashboard(suffix, pipeline)

        page.navigate("$baseUrl/promotion")
        page.waitForSelector("#app-main h2:has-text('Visualizations')")

        rowCheckbox("visualization", "tx-viz/$suffix").count() shouldBe 1
        page.locator("form table[data-promotion-family=visualization][data-promotion-mode=send] th:has-text('Send')").count() shouldBe 1
        rowCheckbox("dashboard", "tx-dash/$suffix").count() shouldBe 1
        page.locator("form table[data-promotion-family=dashboard][data-promotion-mode=send] th:has-text('Send')").count() shouldBe 1
        rowCheckbox("template", "tx-tpl-$suffix/rows.sql").count() shouldBe 1
        page.locator("form table[data-promotion-family=template][data-promotion-mode=send] th:has-text('Send')").count() shouldBe 1
        page.locator("form button[data-verb=promote]").count() shouldBe 1

        ensureTheme("light")
        screenshot("promotion-transfer-light")
        ensureTheme("dark")
        screenshot("promotion-transfer-dark")
    }

    @Test
    fun `a non-promoter reads the family rows with no input anywhere`() {
        val admin = remember(seedLocalUser(uniqueEmail("promo-tx-admin2"), generatedPassword("pw"), mustChange = false))
        val author =
            remember(
                seedLocalUser(
                    uniqueEmail("promo-tx-author"),
                    generatedPassword("pw"),
                    mustChange = false,
                    isAdmin = false,
                    role = "author",
                ),
            )
        val suffix = "a" + suffix()
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Transfer rows", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:txa_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        val readerPage = newSession().page
        login(readerPage, author.email, author.oneTimePassword)
        readerPage.waitForURL("**/dashboard")

        val pipeline = createReleasedPipelineFixture(suffix)
        createReleasedVisualization(suffix)
        createReleasedDashboard(suffix, pipeline)

        readerPage.navigate("$baseUrl/promotion")
        readerPage.waitForSelector("table[data-promotion-plan=read-only][data-promotion-family=visualization]")
        readerPage.content() shouldContain "tx-viz/$suffix"
        readerPage.content() shouldContain "tx-dash/$suffix"
        readerPage.locator("table[data-promotion-plan=read-only][data-promotion-family=template]").innerText() shouldContain
            "tx-tpl-$suffix/rows.sql"
        val main = readerPage.locator("main").innerHTML()
        main.contains("<form") shouldBe false
        main.contains("name=\"selection\"") shouldBe false
    }

    // ------------------------------------------------------------------ envelope v1 steps & durable progress

    @Test
    fun `a template ticked alone is promoted - the block says so, another session takes nothing, a reload shows nothing`() {
        startTrace()
        val admin = remember(seedLocalUser(uniqueEmail("promo-tpl"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        val template = createReleasedTemplate("tpl" + suffix())

        val resultUrl = pressHoldingTheRedirect(listOf("template" to template))

        resultUrl shouldStartWith "$baseUrl/promotion?ok=promoted&result="
        pushBodies.size shouldBe 1
        pushFamily(pushBodies.single()) shouldBe "template"
        pushEntryIdentities(pushBodies.single()) shouldBe listOf(listOf(template))

        val other = remember(seedLocalUser(uniqueEmail("promo-tpl-other"), generatedPassword("pw"), mustChange = false))
        val otherPage = newSession().page
        login(otherPage, other.email, other.oneTimePassword)
        otherPage.waitForURL("**/dashboard")
        otherPage.navigate(resultUrl)
        otherPage.waitForSelector("#app-main")
        otherPage.locator("[data-promotion-result]").count() shouldBe 0
        otherPage.locator(".ds-toast").count() shouldBe 0

        page.navigate(resultUrl)
        val block = page.locator("[data-promotion-result]")
        block.waitFor()
        block.getAttribute("data-state") shouldBe "completed"
        page.locator("[data-promotion-step=applied]").count() shouldBe 1
        val applied = page.locator("[data-promotion-step=applied] [data-promotion-object]").innerText()
        applied shouldContain template
        applied shouldContain "created"
        applied shouldContain "v1"
        applied shouldContain "added"
        page.locator("[data-promotion-step=stopped]").count() shouldBe 0
        page.locator("[data-promotion-step=not-attempted]").count() shouldBe 0
        page.locator(".ds-toast-success").count() shouldBe 1

        page.reload()
        page.waitForSelector("#app-main")
        page.locator("[data-promotion-result]").count() shouldBe 0
        page.locator(".ds-toast").count() shouldBe 0
        rowCheckbox("template", template).count() shouldBe 0
    }

    @Test
    fun `a run the target refuses at its second step shows applied, stopped and not attempted`() {
        val first = promotableFixture("s1")
        val second = createReleasedPipelineFixture("s2" + suffix(), datasource = first.datasource)
        script += Reply.Answer()
        script +=
            Reply.Refuse(
                409,
                """{"schema_version":1,"correlation_id":"stub","error":{"code":"template.version.conflict",""" +
                    """"message":"Version 1 of this template is stored on the target with other content.","details":{}}}""",
            )

        press(listOf("pipeline" to first.pipeline, "pipeline" to second), expectedPushes = 2)

        val block = page.locator("[data-promotion-result]")
        block.getAttribute("data-state") shouldBe "stopped"
        page.locator("[data-promotion-planned-steps]").innerText() shouldBe "4"
        page.locator("[data-promotion-step=applied]").count() shouldBe 1
        val stopped = page.locator("[data-promotion-step=stopped]")
        stopped.getAttribute("data-kind") shouldBe "refused"
        stopped.innerText() shouldContain "template.version.conflict"
        stopped.innerText() shouldContain "Version 1 of this template is stored on the target with other content."
        page.locator("[data-promotion-step=not-attempted]").count() shouldBe 2
        page.locator("[data-promotion-step=not-attempted]").allInnerTexts().joinToString(" ").let {
            it shouldContain first.pipeline
            it shouldContain second
        }
        page.locator(".ds-toast-danger").count() shouldBe 1
        page.locator(".ds-toast-danger").innerText() shouldContain "Promotion stopped"
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    @Test
    fun `a reply the target drops shows unknown, persists incomplete progress on reload, and resumes cleanly`() {
        val admin = remember(seedLocalUser(uniqueEmail("promo-drop"), generatedPassword("pw"), mustChange = false))
        login(admin.email, admin.oneTimePassword)
        page.waitForURL("**/dashboard")
        val template = createReleasedTemplate("drop" + suffix())
        script += Reply.Drop

        press(listOf("template" to template), expectedPushes = 1)

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "unknown"
        val stopped = page.locator("[data-promotion-step=stopped]")
        stopped.getAttribute("data-kind") shouldBe "unknown"
        stopped.innerText() shouldContain template
        stopped.innerText() shouldContain "unknown"
        page.locator("[data-promotion-step=applied]").count() shouldBe 0
        page.locator(".ds-toast-warning").count() shouldBe 1
        page.locator(".ds-toast-warning").innerText() shouldContain "Promotion status unknown"

        // Reload `/promotion`: durable progress survives reload and offers Resume.
        page.navigate("$baseUrl/promotion")
        page.waitForSelector("[data-promotion-incomplete]")
        page.locator("[data-promotion-incomplete-op]").count() shouldBe 1
        page.locator("[data-promotion-resume]").click()
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
        page.locator("[data-promotion-incomplete]").count() shouldBe 0
    }

    @Test
    fun `A22 - a press paused after a dashboard's pipelines persists progress on reload and resumes to completion`() {
        val fixture = promotableFixture("pz")
        createReleasedVisualization(fixture.suffix)
        createReleasedDashboard(fixture.suffix, fixture.pipeline)
        val dashboard = "tx-dash/${fixture.suffix}"
        val held = Reply.Hold()
        script += Reply.Answer(lakeWarnings(51, 50))
        script += held

        page.navigate("$baseUrl/promotion")
        tickOnly(listOf("dashboard" to dashboard))
        page.locator("form button[data-verb=promote]").click()
        try {
            held.received.await(HOLD_WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
            val until = held.receivedAtNanos.get() + TimeUnit.SECONDS.toNanos(BUDGET_SECONDS) + HOLD_MARGIN_NANOS
            while (System.nanoTime() < until) Thread.onSpinWait()
        } finally {
            held.release.countDown()
        }
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        pushBodies.size shouldBe 2

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "paused"
        page.locator("[data-promotion-step=applied]").count() shouldBe 2
        page.locator("[data-promotion-step=not-attempted]").count() shouldBe 2
        page.locator("[data-promotion-step=not-attempted]").allInnerTexts().joinToString(" ") shouldContain dashboard
        page.locator("[data-promotion-paused]").innerText() shouldContain "2 step(s) remain"
        val toast = page.locator(".ds-toast-warning")
        toast.count() shouldBe 1
        toast.innerText() shouldContain "Promotion paused"
        toast.innerText() shouldContain
            "51 lake table name(s) in the steps already sent resolve to a different table on the target; the result below lists 50 of them."
        page.content() shouldNotContain "Promoted with warnings"
        page.locator(".ds-toast-success").count() shouldBe 0

        // Reload `/promotion`: durable incomplete operation is shown and resumes the remaining 2 steps.
        page.navigate("$baseUrl/promotion")
        page.waitForSelector("[data-promotion-incomplete]")
        page.locator("[data-promotion-resume]").click()
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
        pushBodies.size shouldBe 4
        pushFamily(pushBodies[2]) shouldBe "visualization"
        pushFamily(pushBodies[3]) shouldBe "dashboard"
    }

    // ------------------------------------------------------------------ lake warnings & lake question

    @Test
    fun `51 lake warnings - one warning toast, no success toast, the exact count and three samples as text, light and dark`() {
        listOf("light", "dark").forEach { theme ->
            pushBodies.clear()
            val fixture = promotableFixture("w$theme", signIn = theme == "light")
            ensureTheme(theme)
            script += Reply.Answer()
            script += Reply.Answer(lakeWarnings(51, 50, firstName = "tx/<b>bold</b>&co"))

            press(listOf("pipeline" to fixture.pipeline), expectedPushes = 2)
            pushFamily(pushBodies[1]) shouldBe "pipeline"

            val toast = page.locator(".ds-toast-warning")
            toast.first().waitFor()
            toast.count() shouldBe 1
            page.locator(".ds-toast-success").count() shouldBe 0
            val text = toast.first().innerText()
            text shouldContain "Promoted with warnings"
            text shouldContain "51 lake table name(s) resolve to a different table on the target"
            text shouldContain "lists 50 of them (pipeline.promotion.lake_warnings)"
            text shouldContain "events in tx/<b>bold</b>&co v3: north.events here, south.events on the target"
            text shouldContain "events in tx/row_1 v3: north.events here, south.events on the target"
            text shouldContain "events in tx/row_2 v3: north.events here, south.events on the target"
            (text.contains("tx/row_3 ")) shouldBe false
            page.locator(".ds-toast-warning .ds-toast-body b").count() shouldBe 0
            page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
            screenshot("promotion-lake-warnings-$theme")
        }
    }

    @Test
    fun `a lake_table_unavailable refusal at the pipeline's step - a stopped block with the target's code and one danger toast`() {
        val fixture = promotableFixture("r")
        script += Reply.Answer()
        script +=
            Reply.Refuse(
                409,
                """{"schema_version":1,"correlation_id":"stub","error":{"code":"pipeline.promotion.lake_table_unavailable",""" +
                    """"message":"The batch reads 1 lake table name(s) this deployment cannot serve (events).",""" +
                    """"details":{"unavailable":[],"unavailable_truncated":false}}}""",
            )

        press(listOf("pipeline" to fixture.pipeline), expectedPushes = 2)

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "stopped"
        val stopped = page.locator("[data-promotion-step=stopped]")
        stopped.innerText() shouldContain "pipeline.promotion.lake_table_unavailable"
        stopped.innerText() shouldContain "The batch reads 1 lake table name(s) this deployment cannot serve (events)."
        stopped.innerText() shouldContain fixture.pipeline
        page.locator("[data-promotion-step=applied]").count() shouldBe 1
        val toast = page.locator(".ds-toast-danger")
        toast.count() shouldBe 1
        toast.innerText() shouldContain "Promotion stopped"
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    @Test
    fun `a reply without lake_warnings shows the success toast and no warning`() {
        val fixture = promotableFixture("o")
        script += Reply.Answer()
        script += Reply.Answer()

        press(listOf("pipeline" to fixture.pipeline), expectedPushes = 2)

        page.locator(".ds-toast-success").first().waitFor()
        page.locator(".ds-toast-success").count() shouldBe 1
        page.locator(".ds-toast-warning").count() shouldBe 0
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
    }

    @Test
    fun `51 lake warnings on the first step and a refusal at the second - the stopped toast has both numbers, 50 rows under it`() {
        val fixture = promotableFixture("ws")
        script += Reply.Answer(lakeWarnings(51, 50))
        script +=
            Reply.Refuse(
                409,
                """{"schema_version":1,"correlation_id":"stub","error":{"code":"pipeline.import.version_conflict",""" +
                    """"message":"Version 1 of this pipeline is stored on the target with other content.","details":{}}}""",
            )

        press(listOf("pipeline" to fixture.pipeline), expectedPushes = 2)

        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "stopped"
        page.locator("[data-promotion-step=applied] [data-promotion-lake-warnings] li").count() shouldBe 50
        page.locator("[data-promotion-step=applied] [data-promotion-lake-note]").innerText() shouldBe "51 in all; 50 listed"
        val toast = page.locator(".ds-toast-danger")
        toast.count() shouldBe 1
        toast.innerText() shouldContain
            "51 lake table name(s) in the steps already sent resolve to a different table on the target; the result below lists 50 of them."
        page.content() shouldNotContain "Promoted with warnings"
        page.locator(".ds-toast-success").count() shouldBe 0
    }

    @Test
    fun `the target answers absent - refused before any push, the marked line and the danger toast, light and dark`() {
        listOf("light", "dark").forEach { theme ->
            questionBodies.clear()
            requestLog.clear()
            val fixture = lakeFixture("la$theme", signIn = theme == "light")
            ensureTheme(theme)
            lakeMember = true
            lakeState.set("absent")

            press(listOf("pipeline" to fixture.pipeline), expectedPushes = 0)

            page.url() shouldContain "error="
            questionBodies.size shouldBe 1
            requestLog shouldBe listOf("question")
            page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "refused"
            page.locator("[data-promotion-result]").innerText() shouldContain LAKE_CODE
            val line = page.locator("[data-promotion-offenders] li")
            line.count() shouldBe 1
            line.innerText() shouldContain "pipeline ${fixture.pipeline}: $LAKE_CODE"
            page.locator("[data-promotion-lake-table]").innerText() shouldBe "${fixture.datasource}: north.events (absent)"
            val toast = page.locator(".ds-toast-danger")
            toast.count() shouldBe 1
            toast.innerText() shouldContain "Register the table on the target, or release a version that writes the namespace."
            page.locator(".ds-toast-success").count() shouldBe 0
            screenshot("promotion-lake-refused-$theme")
        }
    }

    @Test
    fun `the target answers available - promoted, one question before the first push`() {
        val fixture = lakeFixture("lv")
        lakeMember = true

        press(listOf("pipeline" to fixture.pipeline), expectedPushes = 2)

        page.url() shouldContain "ok=promoted"
        questionBodies.size shouldBe 1
        requestLog shouldBe listOf("question", "push", "push")
        JsonPath.read<List<String>>(questionBodies.single(), "$.rows[*].datasource") shouldBe listOf(fixture.datasource)
        JsonPath.read<List<String>>(questionBodies.single(), "$.rows[*].written.table") shouldBe listOf("events")
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
        page.locator(".ds-toast-success").count() shouldBe 1
        page.locator(".ds-toast-danger").count() shouldBe 0
    }

    @Test
    fun `the inventory has no lake_table_states - promoted, no question`() {
        val fixture = lakeFixture("ln")

        press(listOf("pipeline" to fixture.pipeline), expectedPushes = 2)

        page.url() shouldContain "ok=promoted"
        questionBodies.size shouldBe 0
        requestLog shouldBe listOf("push", "push")
        page.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
    }

    // ------------------------------------------------------------------ Gate 3: real two-context pair with fault relay

    @Test
    fun `real two-context pair with fault relay covers all families, dropped reply, reload, and resume`() {
        val spiClass = Class.forName("co.datapipelines.dependencies.PromotableExtensionTestSpi")
        ServiceLoader.load(spiClass).toList().size shouldBe 1

        val pgDev = PostgreSQLContainer("postgres:16-alpine")
        val pgUat = PostgreSQLContainer("postgres:16-alpine")
        val redisDev = GenericContainer("redis:7-alpine").withExposedPorts(6379)
        val redisUat = GenericContainer("redis:7-alpine").withExposedPorts(6379)
        var uatCtx: ConfigurableApplicationContext? = null
        var devCtx: ConfigurableApplicationContext? = null
        var relay: FaultHttpRelay? = null

        try {
            pgDev.start()
            pgUat.start()
            redisDev.start()
            redisUat.start()

            val secret = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val serverKey = "dp-browser-pair-${UUID.randomUUID()}"
            uatCtx =
                bootStandaloneApp(
                    pg = pgUat,
                    redis = redisUat,
                    envName = "uat",
                    authoring = false,
                    secret = secret,
                    extra = listOf("--datapipelines.deployment.promotion.server-key=$serverKey"),
                )
            val uatPort = Integer.parseInt(checkNotNull(uatCtx.environment.getProperty("local.server.port")))
            relay = FaultHttpRelay("http://127.0.0.1:$uatPort")
            devCtx =
                bootStandaloneApp(
                    pg = pgDev,
                    redis = redisDev,
                    envName = "dev",
                    authoring = true,
                    secret = secret,
                    extra =
                        listOf(
                            "--datapipelines.deployment.promotion.target.base-url=${relay.url}",
                            "--datapipelines.deployment.promotion.target.server-key=$serverKey",
                            "--datapipelines.deployment.promotion.inventory-cache-ttl-seconds=0",
                        ),
                )
            val devBaseUrl = "http://127.0.0.1:${checkNotNull(devCtx.environment.getProperty("local.server.port"))}"
            runTwoContextPairFlow(pgDev, pgUat, devBaseUrl, "http://127.0.0.1:$uatPort", secret, relay)
        } finally {
            devCtx?.close()
            uatCtx?.close()
            relay?.close()
            runCatching { pgDev.stop() }
            runCatching { pgUat.stop() }
            runCatching { redisDev.stop() }
            runCatching { redisUat.stop() }
        }
    }

    @Suppress("LongParameterList")
    private fun runTwoContextPairFlow(
        pgDev: PostgreSQLContainer<*>,
        pgUat: PostgreSQLContainer<*>,
        devBaseUrl: String,
        uatBaseUrl: String,
        secret: String,
        relay: FaultHttpRelay,
    ) {
        val email = "pair-admin@datapipelines.test"
        val password = "PairAdmin!${UUID.randomUUID().toString().take(8)}"
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val rng = SecureRandom()
        val totpSecret = (1..32).map { alphabet[rng.nextInt(alphabet.length)] }.joinToString("")
        val adminId = seedStandaloneAdmin(pgDev, email, password, secret, totpSecret)
        seedStandaloneAdmin(pgUat, email, password, secret, totpSecret)

        val pairPage = newSession().page
        loginAt(pairPage, devBaseUrl, email, password, totpSecret)
        val devAuth = sessionAuthFor(pairPage)

        val ds = "pair_ds"
        val dsBody =
            """{"name": "$ds", "display_name": "Pair H2", "dialect": "H2",
                "jdbc_url": "jdbc:h2:mem:pair_h2;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}"""
        postForBodyAt(devBaseUrl, devAuth, "/api/v1/datasources", dsBody, expected = 201)
        val uatPage = newSession().page
        loginAt(uatPage, uatBaseUrl, email, password, totpSecret)
        postForBodyAt(uatBaseUrl, sessionAuthFor(uatPage), "/api/v1/datasources", dsBody, expected = 201)

        seedCorePairFamilies(devBaseUrl, devAuth, ds)
        seedUiAndApiPairFamilies(pgDev, devBaseUrl, devAuth, adminId)
        assertPairDroppedReplyAndResume(pairPage, pgUat, devBaseUrl, relay)
    }

    private fun seedCorePairFamilies(
        devBaseUrl: String,
        devAuth: RestAuth,
        ds: String,
    ) {
        val tpl = "pair/query.sql"
        val tplRes =
            postForBodyAt(
                devBaseUrl,
                devAuth,
                "/api/v1/templates",
                """{"id": "$tpl", "dialect": "H2", "display_name": "Pair query", "description": "pair",
                    "body": "SELECT 'EMEA' AS \"value\", 'EMEA' AS display_value, TRUE AS is_default ORDER BY 1"}""",
                expected = 201,
            )
        postAt(devBaseUrl, devAuth, "/api/v1/templates/release", """{"name": "$tpl"}""", mapOf("If-Match" to dataHash(tplRes)), 200)

        val setRes =
            postForBodyAt(
                devBaseUrl,
                devAuth,
                "/api/v1/parameter-sets",
                """{"name": "pair/set", "display_name": "Pair set", "description": "pair",
                    "parameters": [{"name": "region", "label": "Region", "type": "STRING", "kind": "SELECT",
                    "cardinality": "SINGLE", "required": true,
                    "source": {"datasource": "$ds", "template": {"id": "$tpl", "version": 1}}}]}""",
                expected = 201,
            )
        postAt(devBaseUrl, devAuth, "/api/v1/parameter-sets/${dataId(setRes)}/release", "", mapOf("If-Match" to dataHash(setRes)), 200)

        val pipeRes =
            postForBodyAt(
                devBaseUrl,
                devAuth,
                "/api/v1/pipelines",
                """{"schema_version": 1, "name": "pair/pipe", "display_name": "Pair pipe", "description": "pair",
                    "nodes": [{"id": "read", "description": "read", "type": "DQL", "source": "$ds",
                    "template": {"id": "$tpl", "version": 1}, "output": {"target": "caller"}, "depends_on": []}]}""",
                expected = 201,
            )
        postAt(devBaseUrl, devAuth, "/api/v1/pipelines/${dataId(pipeRes)}/release", "", mapOf("If-Match" to dataHash(pipeRes)), 200)
    }

    private fun seedUiAndApiPairFamilies(
        pgDev: PostgreSQLContainer<*>,
        devBaseUrl: String,
        devAuth: RestAuth,
        adminId: String,
    ) {
        val vizRes =
            postForBodyAt(
                devBaseUrl,
                devAuth,
                "/api/v1/visualizations",
                """{"name": "pair/viz", "display_name": "Pair viz", "description": "pair",
                    "renderer": {"kind": "table", "version": "1"},
                    "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false}]}},
                    "config": {"columns": [{"label": "Month", "values": []}]},
                    "bindings": {"columns[0].values": "month"},
                    "presentation": {"title": "Pair", "tokens": {"series": "categorical"}},
                    "tests": {"cases": [{"name": "one", "fixtures": {"revenue": [{"month": "2026-01-01"}]},
                    "assertions": [{"kind": "rendered"}]}]}}""",
                expected = 201,
            )
        stampReleasedOn(pgDev, adminId, "visualizations", "visualization_versions", "visualization_id", dataId(vizRes))

        val dashRes =
            postForBodyAt(
                devBaseUrl,
                devAuth,
                "/api/v1/dashboards",
                """{"name": "pair/dash", "display_name": "Pair dash", "description": "pair",
                    "parameter_set": {"name": "pair/set", "version": 1},
                    "sources": [{"name": "src0", "pipeline": {"name": "pair/pipe", "version": 1}, "parameters": {}}],
                    "visualizations": [{"name": "chart_a", "type": "visualization",
                    "visualization": {"name": "pair/viz", "version": 1},
                    "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}],
                    "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets",
                    "targets": ["chart_a"], "initial": true}],
                    "action_controls": [{"name": "refresh_button", "type": "action_control",
                    "action": "refresh_overview", "label": "Apply"}],
                    "layout": {"grid": [{"name": "chart_a", "x": 0, "y": 0, "w": 6, "h": 4},
                    {"name": "refresh_button", "x": 6, "y": 0, "w": 2, "h": 1}], "columns": 12},
                    "timeouts": {"refresh_seconds": 300}}""",
                expected = 201,
            )
        stampReleasedOn(pgDev, adminId, "dashboards", "dashboard_versions", "dashboard_id", dataId(dashRes))

        val apiRes =
            postForBodyAt(
                devBaseUrl,
                devAuth,
                "/api/v1/endpoints",
                """{"path": "/pair/v1/orders", "method": "GET", "pipeline": "pair/pipe", "pipeline_version": 1}""",
                expected = 201,
            )
        val apiId = dataId(apiRes)
        val apiVer = getBodyAt(devBaseUrl, devAuth, "/api/v1/endpoints/$apiId/versions/1")
        postAt(devBaseUrl, devAuth, "/api/v1/endpoints/$apiId/release", "", mapOf("If-Match" to dataHash(apiVer)), 200)
    }

    private fun assertPairDroppedReplyAndResume(
        pairPage: Page,
        pgUat: PostgreSQLContainer<*>,
        devBaseUrl: String,
        relay: FaultHttpRelay,
    ) {
        relay.dropReplyOnPush.set(6)
        pairPage.navigate("$devBaseUrl/promotion")
        pairPage.waitForSelector("form[data-promotion-form] button[data-verb=promote]")
        pairPage.locator("form[data-promotion-form] button[data-verb=promote]").click()
        pairPage.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })

        assertSoftly {
            pairPage.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "unknown"
            pairPage.locator("[data-promotion-step=applied]").count() shouldBe 5
            pairPage.locator("[data-promotion-step=stopped]").getAttribute("data-kind") shouldBe "unknown"
            scalarOn(pgUat, "SELECT COUNT(*) FROM promotion_receipt").toInt() shouldBe 6
            scalarOn(pgUat, "SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt() shouldBe 6
            scalarOn(pgUat, "SELECT COUNT(*) FROM promotion_staged_version WHERE family = 'api_endpoint'").toInt() shouldBe 1
        }

        relay.dropReplyOnPush.set(0)
        pairPage.navigate("$devBaseUrl/promotion")
        pairPage.waitForSelector("[data-promotion-incomplete]")
        pairPage.locator("form[data-promotion-form]").count() shouldBe 0
        pairPage.locator("[data-promotion-resume]").click()
        pairPage.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })

        assertSoftly {
            pairPage.locator("[data-promotion-result]").getAttribute("data-state") shouldBe "completed"
            pairPage.locator("[data-promotion-step=applied]").count() shouldBe 6
            pairPage.locator("[data-promotion-incomplete]").count() shouldBe 0
            scalarOn(pgUat, "SELECT COUNT(*) FROM promotion_receipt").toInt() shouldBe 6
            scalarOn(pgUat, "SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted'").toInt() shouldBe 6
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun rowCheckbox(
        family: String,
        text: String,
    ) = page
        .locator("form table[data-promotion-family=$family][data-promotion-mode=send] tbody tr", Page.LocatorOptions().setHasText(text))
        .locator("input[type=checkbox][name=selection]")

    private fun tickOnly(ticks: List<Pair<String, String>>) {
        val boxes = ticks.map { (family, text) -> rowCheckbox(family, text) }
        boxes.first().waitFor()
        page.evaluate("() => document.querySelectorAll('form input[type=checkbox]').forEach(c => { c.checked = false })")
        boxes.forEach { it.check() }
        page.locator("form input[type=checkbox]:checked").count() shouldBe ticks.size
    }

    private fun press(
        ticks: List<Pair<String, String>>,
        expectedPushes: Int,
    ) {
        val before = pushBodies.size
        page.navigate("$baseUrl/promotion")
        tickOnly(ticks)
        page.locator("form button[data-verb=promote]").click()
        page.waitForURL(java.util.function.Predicate { url -> url.contains("/promotion?ok=") || url.contains("/promotion?error=") })
        page.locator("[data-promotion-result]").waitFor()
        pushBodies.size - before shouldBe expectedPushes
    }

    private fun pressHoldingTheRedirect(ticks: List<Pair<String, String>>): String {
        val captured = AtomicReference<String>()
        val promote = java.util.function.Predicate<String> { url -> url.endsWith("/promotion/promote") }
        val handler =
            java.util.function.Consumer<Route> { route ->
                val response = route.fetch(Route.FetchOptions().setMaxRedirects(0))
                captured.compareAndSet(null, response.headers()["location"])
                route.fulfill(
                    Route
                        .FulfillOptions()
                        .setStatus(200)
                        .setContentType("text/plain")
                        .setBody("held by the test"),
                )
            }
        page.route(promote, handler)
        try {
            page.navigate("$baseUrl/promotion")
            tickOnly(ticks)
            page.locator("form button[data-verb=promote]").click()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HOLD_WAIT_SECONDS)
            while (captured.get() == null && System.nanoTime() < deadline) page.waitForTimeout(POLL_MILLIS)
        } finally {
            page.unroute(promote, handler)
        }
        val location = checkNotNull(captured.get()) { "the press answered no redirect" }
        return if (location.startsWith("http")) location else "$baseUrl$location"
    }

    private fun pushFamily(body: String): String = JsonPath.read(body, "$.family")

    private fun pushEntryIdentities(body: String): List<List<String>> = JsonPath.read(body, "$.entries[*].identity")

    private fun lakeWarnings(
        total: Int,
        rows: Int,
        firstName: String = "tx/row_0",
    ): String {
        val listed =
            (0 until rows).joinToString(",") { i ->
                val name = if (i == 0) firstName else "tx/row_$i"
                """{"family":"pipeline","name":${quoted(name)},"version":3,"node_id":"read","datasource":"lake_main",""" +
                    """"written":{"catalog":null,"schema":null,"table":"events"},""" +
                    """"sender":{"namespace":["north"],"table":"events"},"target":{"namespace":["south"],"table":"events"}}"""
            }
        return """{"compared":true,"total":$total,"rows":[$listed]}"""
    }

    private fun lakeFixture(
        tag: String,
        signIn: Boolean = true,
    ): Fixture {
        if (signIn) {
            val admin = remember(seedLocalUser(uniqueEmail("promo-lakeq-$tag"), generatedPassword("pw"), mustChange = false))
            login(admin.email, admin.oneTimePassword)
            page.waitForURL("**/dashboard")
        }
        val suffix = tag + suffix()
        val datasource = "tx-lk-$suffix"
        val auth = sessionAuth()
        postForBody(
            auth,
            "/api/v1/datasources",
            """{"name": "$datasource", "display_name": "Lake question", "dialect": "LAKE",
               "jdbc_url": "jdbc:duckdb::memory:", "credential": {"kind": "none"}}""",
            expected = 201,
        )
        stubDatasources += datasource
        val templateName = "tx-lk-$suffix/read.sql"
        val template =
            postForBody(
                auth,
                "/api/v1/templates",
                """{"id": "$templateName", "dialect": "LAKE", "display_name": "Lake read", "description": "reads one lake table",
                   "body": "SELECT id FROM north.events"}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/templates/release",
            """{"name": "$templateName"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        val pipeline =
            postForBody(
                auth,
                "/api/v1/pipelines",
                """{"schema_version": 1, "name": "tx-lk-$suffix/pipe", "display_name": "Lake pipe", "description": "the lake reader",
                   "nodes": [{"id": "read", "description": "read", "type": "DQL", "source": "$datasource",
                              "template": {"id": "$templateName", "version": 1},
                              "output": {"target": "caller"}, "depends_on": []}]}""",
                expected = 201,
            )
        val id = dataId(pipeline)
        post(auth, "/api/v1/pipelines/$id/release", "", headers = mapOf("If-Match" to dataHash(pipeline)), expected = 200)
        scalar("SELECT count(*) FROM lake_table_references WHERE entity_id = '$id' AND version = 1") shouldBe "1"
        return Fixture(suffix, datasource, "tx-lk-$suffix/pipe")
    }

    private sealed interface Reply {
        data class Answer(
            val lakeWarningsJson: String = """{"compared":false,"total":0,"rows":[]}""",
        ) : Reply

        data class Refuse(
            val status: Int,
            val body: String,
        ) : Reply

        data object Drop : Reply

        class Hold(
            val received: CountDownLatch = CountDownLatch(1),
            val release: CountDownLatch = CountDownLatch(1),
            val receivedAtNanos: AtomicLong = AtomicLong(),
        ) : Reply
    }

    private class Fixture(
        val suffix: String,
        val datasource: String,
        val pipeline: String,
    )

    private fun promotableFixture(
        tag: String,
        signIn: Boolean = true,
    ): Fixture {
        if (signIn) {
            val admin = remember(seedLocalUser(uniqueEmail("promo-lake-$tag"), generatedPassword("pw"), mustChange = false))
            login(admin.email, admin.oneTimePassword)
            page.waitForURL("**/dashboard")
        }
        val suffix = tag + suffix()
        postForBody(
            sessionAuth(),
            "/api/v1/datasources",
            """{"name": "tx-ds-$suffix", "display_name": "Lake warnings", "dialect": "H2",
               "jdbc_url": "jdbc:h2:mem:txl_$suffix;DB_CLOSE_DELAY=-1", "username": "sa", "password": "sa"}""",
            expected = 201,
        )
        stubDatasources += "tx-ds-$suffix"
        return Fixture(suffix, "tx-ds-$suffix", createReleasedPipelineFixture(suffix))
    }

    private fun createReleasedTemplate(suffix: String): String {
        val name = "tx-tpl-$suffix/alone.sql"
        val template =
            postForBody(
                sessionAuth(),
                "/api/v1/templates",
                """{"id": "$name", "dialect": "H2", "display_name": "Alone", "description": "a template ticked by itself",
                   "body": "SELECT 1 AS one"}""",
                expected = 201,
            )
        post(
            sessionAuth(),
            "/api/v1/templates/release",
            """{"name": "$name"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        return name
    }

    private fun suffix(): String =
        generatedPassword("s").take(4).lowercase() +
            java.lang.Long
                .toString(System.nanoTime(), 36)
                .takeLast(8)

    private fun dataId(body: String): String =
        Regex("\"id\":\"([0-9a-f-]{36})\"").find(body)?.groupValues?.get(1) ?: error("no data.id in $body")

    private fun dataHash(body: String): String =
        Regex("\"body_hash\":\"([0-9a-f]{64})\"").find(body)?.groupValues?.get(1) ?: error("no data.body_hash in $body")

    private fun createReleasedPipelineFixture(
        suffix: String,
        datasource: String = "tx-ds-$suffix",
    ): String {
        val auth = sessionAuth()
        val template =
            postForBody(
                auth,
                "/api/v1/templates",
                """{"id": "tx-tpl-$suffix/rows.sql", "dialect": "H2", "display_name": "Rows", "description": "the fixture select",
                   "body": "SELECT month, amount FROM revenue ORDER BY month"}""",
                expected = 201,
            )
        post(
            auth,
            "/api/v1/templates/release",
            """{"name": "tx-tpl-$suffix/rows.sql"}""",
            headers = mapOf("If-Match" to dataHash(template)),
            expected = 200,
        )
        val pipeline =
            postForBody(
                auth,
                "/api/v1/pipelines",
                """{"schema_version": 1, "name": "tx-pipe-$suffix/revenue", "display_name": "Revenue", "description": "the fixture source",
                   "nodes": [{"id": "read", "description": "read", "type": "DQL", "source": "$datasource",
                              "template": {"id": "tx-tpl-$suffix/rows.sql", "version": 1},
                              "output": {"target": "caller"}, "depends_on": []}]}""",
                expected = 201,
            )
        post(auth, "/api/v1/pipelines/${dataId(pipeline)}/release", "", headers = mapOf("If-Match" to dataHash(pipeline)), expected = 200)
        return "tx-pipe-$suffix/revenue"
    }

    private fun publishGet(
        path: String,
        pipeline: String,
    ) {
        val auth = sessionAuth()
        val created =
            postForBody(
                auth,
                "/api/v1/endpoints",
                """{"path": "$path", "method": "GET", "pipeline": "$pipeline", "pipeline_version": 1}""",
                expected = 201,
            )
        val id = dataId(created)
        val version = getBodyAt(baseUrl, auth, "/api/v1/endpoints/$id/versions/1")
        post(auth, "/api/v1/endpoints/$id/release", "", headers = mapOf("If-Match" to dataHash(version)), expected = 200)
    }

    private fun createReleasedVisualization(suffix: String) {
        val created =
            postForBody(
                sessionAuth(),
                "/api/v1/visualizations",
                """
                {"name": "tx-viz/$suffix", "display_name": "Revenue", "description": "the promotion page's family rows",
                 "renderer": {"kind": "table", "version": "1"},
                 "inputs": {"revenue": {"columns": [{"name": "month", "type": "DATE", "nullable": false},
                                                    {"name": "amount", "type": "DECIMAL", "nullable": false}]}},
                 "config": {"columns": [{"label": "Month", "values": []}, {"label": "Amount", "values": []}]},
                 "bindings": {"columns[0].values": "month", "columns[1].values": "amount"},
                 "presentation": {"title": "Revenue", "tokens": {"series": "categorical"}},
                 "tests": {"cases": [{"name": "twelve months", "fixtures": {"revenue": [{"month": "2026-01-01", "amount": 10.5}]},
                                      "assertions": [{"kind": "rendered"}]}]}}
                """.trimIndent(),
                expected = 201,
            )
        stampReleased("visualizations", "visualization_versions", "visualization_id", dataId(created))
    }

    private fun createReleasedDashboard(
        suffix: String,
        pipeline: String,
    ) {
        val pipelineVersion = scalar("SELECT current_version FROM pipelines WHERE name = '$pipeline'")
        val created =
            postForBody(
                sessionAuth(),
                "/api/v1/dashboards",
                """
                {"name": "tx-dash/$suffix", "display_name": "Revenue overview", "description": "the promotion page's family rows",
                 "sources": [{"name": "src0", "pipeline": {"name": "$pipeline", "version": $pipelineVersion}, "parameters": {}}],
                 "visualizations": [
                   {"name": "chart_a", "type": "visualization", "visualization": {"name": "tx-viz/$suffix", "version": 1},
                    "inputs": {"revenue": {"source": "src0"}}, "timeout_seconds": 120}
                 ],
                 "actions": [{"name": "refresh_overview", "type": "refresh", "scope": "targets", "targets": ["chart_a"], "initial": true}],
                 "action_controls": [{"name": "refresh_button", "type": "action_control", "action": "refresh_overview", "label": "Apply"}],
                 "layout": {"grid": [{"name": "chart_a", "x": 0, "y": 0, "w": 6, "h": 4},
                                     {"name": "refresh_button", "x": 0, "y": 4, "w": 2, "h": 1}], "columns": 12},
                 "timeouts": {"refresh_seconds": 300}}
                """.trimIndent(),
                expected = 201,
            )
        stampReleased("dashboards", "dashboard_versions", "dashboard_id", dataId(created))
    }

    private fun stampReleased(
        table: String,
        versionsTable: String,
        fkColumn: String,
        id: String,
    ) {
        val admin = scalar("SELECT id FROM users WHERE email = '$seededEmail'")
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "UPDATE $versionsTable SET status = 'RELEASED', released_at = NOW(), released_by = '$admin'" +
                            " WHERE $fkColumn = '$id' AND version = 1",
                    )
                    statement.execute("UPDATE $table SET current_version = 1 WHERE id = '$id'")
                }
            }
    }

    private fun scalar(sql: String): String =
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rs ->
                        check(rs.next()) { "no row for: $sql" }
                        rs.getString(1)
                    }
                }
            }

    private fun postForBody(
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
    ): String = postForBodyAt(baseUrl, auth, path, body, expected)

    private fun post(
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
        headers: Map<String, String> = emptyMap(),
    ) = postAt(baseUrl, auth, path, body, headers, expected)

    private fun getBodyAt(
        rootUrl: String,
        auth: RestAuth,
        path: String,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("$rootUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-Workspace", auth.workspace)
                .GET()
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw AssertionError("GET $path failed (${response.statusCode()}): ${response.body()}")
        return response.body()
    }

    private fun postForBodyAt(
        rootUrl: String,
        auth: RestAuth,
        path: String,
        body: String,
        expected: Int,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("$rootUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-CSRF-Token", auth.csrf)
                .header("DP-Workspace", auth.workspace)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != expected) throw AssertionError("POST $path failed (${response.statusCode()}): ${response.body()}")
        return response.body()
    }

    private fun postAt(
        rootUrl: String,
        auth: RestAuth,
        path: String,
        body: String,
        headers: Map<String, String>,
        expected: Int,
    ) {
        val builder =
            HttpRequest
                .newBuilder(URI.create("$rootUrl$path"))
                .header("Cookie", auth.cookie)
                .header("DP-CSRF-Token", auth.csrf)
                .header("DP-Workspace", auth.workspace)
                .header("Content-Type", "application/json")
        headers.forEach { (k, v) -> builder.header(k, v) }
        val response =
            HttpClient
                .newHttpClient()
                .send(builder.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != expected) throw AssertionError("POST $path failed (${response.statusCode()}): ${response.body()}")
    }

    private fun sessionAuth(): RestAuth = sessionAuthFor(page)

    private fun sessionAuthFor(targetPage: Page): RestAuth {
        val cookies = targetPage.context().cookies().associate { it.name to it.value }
        val session = checkNotNull(cookies["dp_session"]) { "no dp_session cookie" }
        val csrf = checkNotNull(cookies["dp_csrf"]) { "no dp_csrf cookie" }
        return RestAuth("dp_session=$session; dp_csrf=$csrf", csrf, "default")
    }

    private class RestAuth(
        val cookie: String,
        val csrf: String,
        val workspace: String,
    )

    private fun screenshot(name: String) {
        val dir = Paths.get("build", "reports", "browser-screenshots").also { it.toFile().mkdirs() }
        page.screenshot(Page.ScreenshotOptions().setPath(dir.resolve("$name.png")))
    }

    // ------------------------------------------------------------------ standalone pair helpers

    private fun bootStandaloneApp(
        pg: PostgreSQLContainer<*>,
        redis: GenericContainer<*>,
        envName: String,
        authoring: Boolean,
        secret: String,
        extra: List<String>,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .run(
                *(
                    listOf(
                        "--server.port=0",
                        "--management.server.port=0",
                        "--spring.datasource.url=${pg.jdbcUrl}",
                        "--spring.datasource.username=${pg.username}",
                        "--spring.datasource.password=${pg.password}",
                        "--datapipelines.redis.password=",
                        "--datapipelines.redis.host=${redis.host}",
                        "--datapipelines.redis.port=${redis.getMappedPort(6379)}",
                        "--datapipelines.jwt.secret=$secret",
                        "--datapipelines.db.encryption-key=$secret",
                        "--datapipelines.auth.local.enabled=true",
                        "--datapipelines.auth.base-url=http://localhost:8080",
                        "--datapipelines.env=$envName",
                        "--datapipelines.posture=development",
                        "--datapipelines.deployment.authoring-enabled=$authoring",
                        "--datapipelines.scheduler.enabled=false",
                    ) + extra
                ).toTypedArray(),
            )

    private fun seedStandaloneAdmin(
        pg: PostgreSQLContainer<*>,
        email: String,
        password: String,
        encryptionKey: String,
        totpSecret: String,
    ): String {
        val argon2 = Argon2Factory.create(Argon2Factory.Argon2Types.ARGON2id)
        val hash = argon2.hash(2, 16384, 1, password.toCharArray())
        val userUuid = UUID.randomUUID()
        val userId = userUuid.toString()
        val keyBytes = Base64.getDecoder().decode(encryptionKey)
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(userId.toByteArray(StandardCharsets.UTF_8))
        val encrypted = cipher.doFinal(totpSecret.toByteArray(StandardCharsets.UTF_8))
        val sealed =
            ByteArray(1 + nonce.size + encrypted.size).apply {
                this[0] = 1.toByte()
                System.arraycopy(nonce, 0, this, 1, nonce.size)
                System.arraycopy(encrypted, 0, this, 1 + nonce.size, encrypted.size)
            }
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    INSERT INTO users (
                        id, email, display_name, provider, provider_subject,
                        password_hash, must_change_password, is_active, is_admin
                    )
                    VALUES ('$userId', '$email', 'Pair Admin', 'local', '$email', '$hash', FALSE, TRUE, TRUE)
                    """.trimIndent(),
                )
                st.execute(
                    """
                    INSERT INTO workspace_members (workspace_id, user_id, role)
                    SELECT id, '$userId', 'workspace_admin' FROM workspaces WHERE name = 'default'
                    """.trimIndent(),
                )
            }
            conn
                .prepareStatement(
                    """
                    INSERT INTO public.member_authenticators (
                        member_id, status, secret_sealed, encryption_key_version, epoch, last_accepted_step, enrolled_at
                    ) VALUES (?, 'ACTIVE', ?, 1, 1, 0, NOW())
                    """.trimIndent(),
                ).use { ps ->
                    ps.setObject(1, userUuid)
                    ps.setBytes(2, sealed)
                    ps.executeUpdate()
                }
        }
        return userId
    }

    private fun loginAt(
        targetPage: Page,
        rootUrl: String,
        email: String,
        password: String,
        totpSecret: String,
    ) {
        targetPage.navigate("$rootUrl/login")
        targetPage.fill("#login-email", email)
        targetPage.fill("#login-password", password)
        targetPage.click("form button[type=submit]")
        targetPage.waitForURL { url -> URI(url).path != "/login" || !URI(url).query.isNullOrBlank() }
        if (URI(targetPage.url()).path == "/auth/mfa/challenge") {
            val code = totpCode(totpSecret, System.currentTimeMillis() / 30_000L)
            targetPage.fill("#mfa-challenge-code", code)
            targetPage.click("form[action='/auth/mfa/challenge'] button[type=submit]")
        }
        targetPage.waitForURL("**/dashboard")
    }

    private fun stampReleasedOn(
        pg: PostgreSQLContainer<*>,
        adminId: String,
        table: String,
        versionsTable: String,
        fkColumn: String,
        id: String,
    ) {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "UPDATE $versionsTable SET status = 'RELEASED', released_at = NOW(), released_by = '$adminId'" +
                        " WHERE $fkColumn = '$id' AND version = 1",
                )
                st.execute("UPDATE $table SET current_version = 1 WHERE id = '$id'")
            }
        }
    }

    private fun scalarOn(
        pg: PostgreSQLContainer<*>,
        sql: String,
    ): String =
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    check(rs.next()) { "no row for: $sql" }
                    rs.getString(1)
                }
            }
        }

    private class FaultHttpRelay(
        private val upstream: String,
    ) : AutoCloseable {
        val dropReplyOnPush = AtomicInteger(0)
        private val pushCount = AtomicInteger(0)
        private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        private val workers = Executors.newCachedThreadPool()
        private val server: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { s ->
                s.executor = workers
                s.createContext("/") { ex -> handle(ex) }
                s.start()
            }

        val url: String get() = "http://127.0.0.1:${server.address.port}"

        private fun handle(exchange: HttpExchange) {
            exchange.use {
                val reqBytes = exchange.requestBody.use { it.readAllBytes() }
                val pub = if (reqBytes.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(reqBytes)
                val req = HttpRequest.newBuilder(URI.create(upstream + exchange.requestURI)).method(exchange.requestMethod, pub)
                exchange.requestHeaders
                    .filterKeys { it.lowercase() !in setOf("connection", "content-length", "expect", "host", "upgrade") }
                    .forEach { (k, vals) -> vals.forEach { req.header(k, it) } }
                val resp = client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray())
                val isPush = exchange.requestMethod == "POST" && exchange.requestURI.path == "/api/v1/promotion/push"
                if (isPush && pushCount.incrementAndGet() == dropReplyOnPush.get()) {
                    return
                }
                resp.headers().firstValue("Content-Type").ifPresent { exchange.responseHeaders.add("Content-Type", it) }
                val body = resp.body()
                exchange.sendResponseHeaders(resp.statusCode(), if (body.isEmpty()) -1 else body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }

        override fun close() {
            server.stop(0)
            workers.shutdownNow()
        }
    }

    private companion object {
        var seededEmail: String = ""
        const val BUDGET_SECONDS = 1L
        val HOLD_MARGIN_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(300)
        const val HOLD_WAIT_SECONDS = 30L
        const val POLL_MILLIS = 50.0
        const val LAKE_CODE = "pipeline.promotion.lake_table_unavailable"
        const val API_LEVEL = 2

        private val stubDatasources: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val script = ConcurrentLinkedQueue<Reply>()
        val pushBodies: MutableList<String> = CopyOnWriteArrayList()
        val storedReceipts = ConcurrentHashMap<Pair<String, Int>, String>()
        private val stored = ConcurrentHashMap<String, Stored>()
        private val storedApis = ConcurrentHashMap<String, StoredApi>()

        @Volatile var stubLevel: Int = API_LEVEL

        @Volatile var legacyWithoutEnvelope: Boolean = false

        @Volatile var lakeMember = false
        val lakeState = AtomicReference("available")
        val questionBodies: MutableList<String> = CopyOnWriteArrayList()
        val requestLog: MutableList<String> = CopyOnWriteArrayList()

        private class Stored(
            val family: String,
            val name: String,
            val hashes: MutableMap<Int, String>,
            var serving: Int?,
            var visibility: String,
        )

        private class StoredApi(
            val path: String,
            val method: String,
            val hashes: MutableMap<Int, String>,
            var serving: Int?,
            var visibility: String,
        )

        private fun quoted(value: String): String {
            val out = StringBuilder("\"")
            for (c in value) {
                when {
                    c == '"' || c == '\\' -> out.append('\\').append(c)
                    c < ' ' -> out.append("\\u%04x".format(c.code))
                    else -> out.append(c)
                }
            }
            return out.append('"').toString()
        }

        private fun questionAnswer(
            body: String,
            state: String,
        ): String {
            val rows =
                JsonPath.read<List<Map<String, Any?>>>(body, "$.rows").joinToString(",", "[", "]") { row ->
                    val written = row["written"] as Map<*, *>
                    val table = written["table"] as String
                    val echoed =
                        listOf("catalog", "schema").joinToString(",") { member ->
                            quoted(member) + ":" + ((written[member] as String?)?.let(::quoted) ?: "null")
                        } + ",\"table\":" + quoted(table)
                    val resolved =
                        if (state == "available" || state == "absent") {
                            val namespace = quoted(written["schema"] as String? ?: "lk")
                            ",\"resolved\":{\"namespace\":[" + namespace + "],\"table\":" + quoted(table) + "}"
                        } else {
                            ""
                        }
                    "{\"datasource\":" + quoted(row["datasource"] as String) + ",\"written\":{" + echoed + "},\"state\":" + quoted(state) +
                        resolved + "}"
                }
            return "{\"schema_version\":1,\"correlation_id\":\"stub\",\"data\":{\"rows\":" + rows + "}}"
        }

        @Synchronized
        @Suppress("UNCHECKED_CAST")
        private fun answerTo(
            body: String,
            lakeWarningsJson: String,
        ): String {
            val root = JsonPath.read<Map<String, Any?>>(body, "$")
            val opId = root["operation_id"] as String
            val stepId = (root["step_id"] as Number).toInt()
            val planSha = root["plan_sha256"] as String
            val payloadSha = root["payload_sha256"] as String
            if (root["reconcile_only"] == true) return answerReconcileOnly(root, opId, stepId, planSha, payloadSha)
            storedReceipts[opId to stepId]?.let { existing ->
                return """{"schema_version":1,"correlation_id":"stub","data":$existing}"""
            }
            val family = root["family"] as String
            val formatVersion = (root["format_version"] as? Number)?.toInt() ?: 1
            val workspace = (root["workspace"] as? String) ?: "default"
            val visibility = if (root["stage_required"] == true || family == "api_endpoint") "staged" else "eligible"
            val byIdentity = groupEntriesByIdentity(root["entries"] as List<Map<String, Any?>>)
            val counts = IntArray(3) // added, unchanged, staged
            val objectsJson =
                byIdentity.entries.joinToString(",", "[", "]") { (identity, own) ->
                    recordStubObject(family, identity, own, visibility, counts)
                }
            val receiptData =
                """{"envelope_version":1,"operation_id":${quoted(opId)},"step_id":$stepId,"plan_sha256":${quoted(planSha)},""" +
                    """"family":${quoted(family)},"format_version":$formatVersion,"payload_sha256":${quoted(payloadSha)},""" +
                    """"workspace":${quoted(workspace)},""" +
                    """"counts":{"objects":${byIdentity.size},"added":${counts[0]},"unchanged":${counts[1]},"staged":${counts[2]}},""" +
                    """"objects":$objectsJson,"lake_warnings":$lakeWarningsJson}"""
            storedReceipts[opId to stepId] = receiptData
            return """{"schema_version":1,"correlation_id":"stub","data":$receiptData}"""
        }

        private fun answerReconcileOnly(
            root: Map<String, Any?>,
            opId: String,
            stepId: Int,
            planSha: String,
            payloadSha: String,
        ): String {
            storedReceipts[opId to stepId]?.let { winning ->
                return """{"schema_version":1,"correlation_id":"stub","data":$winning}"""
            }
            val workspace = (root["workspace"] as? String) ?: "default"
            val sourceEnv = (root["source_env"] as? String) ?: "browser"
            return """{"schema_version":1,"correlation_id":"stub","data":{"envelope_version":1,"reconcile_only":true,""" +
                """"workspace":${quoted(workspace)},"source_env":${quoted(sourceEnv)},""" +
                """"operation_id":${quoted(opId)},"step_id":$stepId,"plan_sha256":${quoted(planSha)},""" +
                """"payload_sha256":${quoted(payloadSha)},"result":"stopped"}}"""
        }

        private fun groupEntriesByIdentity(entries: List<Map<String, Any?>>): Map<List<String>, List<Map<String, Any?>>> {
            val byIdentity = LinkedHashMap<List<String>, MutableList<Map<String, Any?>>>()
            entries.forEach { entry ->
                val identity = (entry["identity"] as List<*>).map { it.toString() }
                byIdentity.getOrPut(identity) { ArrayList() } += entry
            }
            return byIdentity
        }

        private fun recordStubObject(
            family: String,
            identity: List<String>,
            own: List<Map<String, Any?>>,
            visibility: String,
            counts: IntArray,
        ): String {
            val (objectCreated, outcomesJson) =
                if (family == "api_endpoint") {
                    recordApiStubObject(identity, own, visibility, counts)
                } else {
                    recordStandardStubObject(family, identity, own, visibility, counts)
                }
            val idArr = identity.joinToString(",", "[", "]") { quoted(it) }
            return """{"identity":$idArr,"object_created":$objectCreated,"outcomes":$outcomesJson,"metadata":{}}"""
        }

        private fun recordApiStubObject(
            identity: List<String>,
            own: List<Map<String, Any?>>,
            visibility: String,
            counts: IntArray,
        ): Pair<Boolean, String> {
            val path = identity[0]
            val method = identity[1]
            val key = if (method == "GET") path else "$method $path"
            val before = storedApis[key]
            val target = before ?: StoredApi(path, method, HashMap(), null, visibility)
            val outcomesJson = recordStubOutcomes(own, before?.hashes, target.hashes, visibility, counts)
            storedApis[key] = target
            return (before == null) to outcomesJson
        }

        private fun recordStandardStubObject(
            family: String,
            identity: List<String>,
            own: List<Map<String, Any?>>,
            visibility: String,
            counts: IntArray,
        ): Pair<Boolean, String> {
            val id = identity.first()
            val before = stored[id]
            val payload = own.first()["payload"] as? Map<*, *>
            val payloadName = (payload?.get("name") as? String)?.ifBlank { null } ?: (payload?.get("id") as? String) ?: id
            val target = before ?: Stored(family, payloadName, HashMap(), null, visibility)
            val outcomesJson = recordStubOutcomes(own, before?.hashes, target.hashes, visibility, counts)
            if (before == null && visibility == "eligible") {
                target.serving = own.maxOf { (it["version"] as Number).toInt() }
            }
            stored[id] = target
            return (before == null) to outcomesJson
        }

        private fun recordStubOutcomes(
            own: List<Map<String, Any?>>,
            beforeHashes: Map<Int, String>?,
            targetHashes: MutableMap<Int, String>,
            visibility: String,
            counts: IntArray,
        ): String =
            own.joinToString(",", "[", "]") { entry ->
                val ver = (entry["version"] as Number).toInt()
                val hash = entry["body_hash"] as String
                val isDup = beforeHashes?.get(ver) == hash
                val res = if (isDup) "unchanged" else "added"
                if (isDup) counts[1]++ else counts[0]++
                if (visibility == "staged") counts[2]++
                targetHashes[ver] = hash
                """{"version":$ver,"body_hash":${quoted(hash)},"result":"$res","visibility":"$visibility"}"""
            }

        private fun storedApiRows(): List<PromotionStubInventory.EndpointRow> =
            storedApis.values.map { api ->
                val newest = api.hashes.keys.max()
                PromotionStubInventory.EndpointRow(
                    path = api.path,
                    method = api.method,
                    version = newest,
                    hash = api.hashes.getValue(newest),
                    pointer = if (api.serving != null) "released" else "none",
                    currentVersion = api.serving,
                    visibility = api.visibility,
                )
            }

        private fun storedRows(): List<PromotionStubInventory.Row> =
            stored.entries.map { (id, obj) ->
                val newest = obj.hashes.keys.max()
                PromotionStubInventory.Row(
                    family = obj.family,
                    id = id,
                    name = obj.name,
                    version = newest,
                    hash = obj.hashes.getValue(newest),
                    visibility = obj.visibility,
                    pointer = if (obj.serving != null) "released" else "none",
                    currentVersion = obj.serving,
                )
            }

        private fun queryParams(rawQuery: String?): Map<String, String> =
            rawQuery
                ?.split("&")
                ?.mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) {
                        null
                    } else {
                        URLDecoder.decode(part.substring(0, idx), StandardCharsets.UTF_8) to
                            URLDecoder.decode(part.substring(idx + 1), StandardCharsets.UTF_8)
                    }
                }?.toMap()
                .orEmpty()

        private fun respond(
            exchange: HttpExchange,
            status: Int,
            body: String,
        ) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        private val stub: HttpServer =
            HttpServer
                .create(InetSocketAddress("127.0.0.1", 0), 0)
                .also { server ->
                    server.createContext("/api/v1/promotion/inventory") { exchange ->
                        val params = queryParams(exchange.requestURI.rawQuery)
                        val opId = params["operation_id"]
                        val stepId = params["step_id"]?.toIntOrNull()
                        val datasources = stubDatasources.sorted().joinToString(",", "[", "]") { quoted(it) }
                        val body =
                            PromotionStubInventory.document(
                                workspace = "default",
                                olderLists =
                                    """"datasources":$datasources""" +
                                        if (lakeMember) ""","lake_table_states":true""" else "",
                                rows = storedRows(),
                                promotionSteps = stubLevel,
                                endpoints = storedApiRows(),
                                legacyWithoutEnvelope = legacyWithoutEnvelope,
                                includeReceiptField = opId != null && stepId != null,
                                receiptJson = if (opId != null && stepId != null) storedReceipts[opId to stepId] else null,
                            )
                        respond(exchange, 200, body)
                    }
                    server.createContext("/api/v1/promotion/push") { exchange ->
                        val body = exchange.requestBody.use { String(it.readAllBytes(), Charsets.UTF_8) }
                        pushBodies += body
                        requestLog += "push"
                        when (val reply = script.poll() ?: Reply.Answer()) {
                            is Reply.Answer -> {
                                respond(exchange, 200, answerTo(body, reply.lakeWarningsJson))
                            }

                            is Reply.Refuse -> {
                                respond(exchange, reply.status, reply.body)
                            }

                            is Reply.Drop -> {
                                exchange.close()
                            }

                            is Reply.Hold -> {
                                reply.receivedAtNanos.set(System.nanoTime())
                                reply.received.countDown()
                                reply.release.await(HOLD_WAIT_SECONDS, TimeUnit.SECONDS)
                                respond(exchange, 200, answerTo(body, """{"compared":false,"total":0,"rows":[]}"""))
                            }
                        }
                    }
                    server.createContext("/api/v1/promotion/lake-table-states") { exchange ->
                        val body = exchange.requestBody.use { String(it.readAllBytes(), Charsets.UTF_8) }
                        questionBodies += body
                        requestLog += "question"
                        respond(exchange, 200, questionAnswer(body, lakeState.get()))
                    }
                    server.executor = Executors.newFixedThreadPool(2)
                    server.start()
                }

        @DynamicPropertySource
        @JvmStatic
        fun stubTarget(registry: DynamicPropertyRegistry) {
            registry.add("datapipelines.deployment.promotion.target.base-url") { "http://127.0.0.1:${stub.address.port}" }
            registry.add("datapipelines.deployment.promotion.target.server-key") { "browser-promo-stub-key" }
            registry.add("datapipelines.deployment.promotion.inventory-cache-ttl-seconds") { "0" }
            registry.add("datapipelines.deployment.promotion.run-budget-seconds") { BUDGET_SECONDS.toString() }
        }
    }

    private fun remember(user: LocalUser): LocalUser {
        seededEmail = user.email
        return user
    }
}
