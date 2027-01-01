package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.requestlimits.RequestLimitsConfiguration
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.jdbc.core.ConnectionCallback
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import javax.imageio.ImageIO

/**
 * Full `#1354-r2.10` wire-cap cross-product (4 hosts x POST/PUT x declared/chunked cap+1 with 2 MiB unread tail
 * and exact server-side Tomcat stream byte counts), Auth pass-through, `/api/v1` + `/mcp` preservation,
 * PNG `349528` / `262144` HTTP boundaries, 4 live-form CSP configurations, and mixed-mode runtime inventory.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesWireCapMatrixSupport {
    private const val LOW_CAP = 65_536L
    private const val PLATFORM_HOST = "platform.pages1353.test"
    private const val CUSTOMER_HOST = "site.pages1353.test"
    private const val PREVIEW_HOST = "preview.pages1353.test"
    private const val UNKNOWN_HOST = "unknown.invalid"
    private const val COUNT_HEADER = "X-DP-Test-Req-Id"
    private const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE="
    private val mapper = ObjectMapper()
    private val observedBytes = ConcurrentHashMap<String, AtomicLong>()

    @TestConfiguration(proxyBeanMethods = false)
    class StreamByteCountingConfig {
        @Bean
        fun testStreamByteCountingFilterRegistrar(): BeanDefinitionRegistryPostProcessor =
            object : BeanDefinitionRegistryPostProcessor {
                override fun postProcessBeanDefinitionRegistry(registry: BeanDefinitionRegistry) {
                    val regClass = Class.forName("org.springframework.boot.web.servlet.FilterRegistrationBean")

                    @Suppress("UNCHECKED_CAST")
                    val def =
                        RootBeanDefinition(regClass as Class<Any>) {
                            val filterClass = Class.forName("jakarta.servlet.Filter")
                            val proxy =
                                Proxy.newProxyInstance(filterClass.classLoader, arrayOf(filterClass)) { self, method, args ->
                                    when (method.name) {
                                        "doFilter" -> {
                                            val req = args[0]
                                            val res = args[1]
                                            val chain = args[2]
                                            val reqId =
                                                req.javaClass
                                                    .getMethod(
                                                        "getHeader",
                                                        String::class.java,
                                                    ).invoke(req, COUNT_HEADER) as? String
                                            try {
                                                chain.javaClass.methods
                                                    .first { it.name == "doFilter" }
                                                    .invoke(chain, req, res)
                                            } finally {
                                                if (!reqId.isNullOrBlank()) {
                                                    observedBytes.computeIfAbsent(reqId) { AtomicLong(0L) }.set(readCoyoteBytesRead(req))
                                                }
                                            }
                                            null
                                        }

                                        "hashCode" -> {
                                            System.identityHashCode(self)
                                        }

                                        "equals" -> {
                                            self === args[0]
                                        }

                                        "toString" -> {
                                            "TestStreamByteCountingFilter"
                                        }

                                        else -> {
                                            null
                                        }
                                    }
                                }
                            val bean = regClass.getDeclaredConstructor().newInstance()
                            regClass.methods.first { it.name == "setFilter" && it.parameterCount == 1 }.invoke(bean, proxy)
                            regClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(bean, Ordered.HIGHEST_PRECEDENCE)
                            regClass.getMethod("setUrlPatterns", Collection::class.java).invoke(bean, listOf("/*"))
                            bean
                        }
                    registry.registerBeanDefinition("testStreamByteCountingFilter", def)
                }

                override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) = Unit
            }
    }

    /** Reads Tomcat's own Coyote HTTP/1.1 entity bytes-read counter for the current request. */
    private fun readCoyoteBytesRead(servletRequest: Any): Long {
        var cur: Any? = servletRequest
        while (cur != null && cur.javaClass.simpleName != "RequestFacade" && cur.javaClass.simpleName != "Request") {
            cur = runCatching { cur.javaClass.getMethod("getRequest").invoke(cur) }.getOrNull()
        }
        val catalinaReq =
            if (cur?.javaClass?.simpleName == "RequestFacade") {
                val f = cur.javaClass.getDeclaredField("request").apply { isAccessible = true }
                f.get(cur)
            } else {
                cur
            }
        val coyoteReq = catalinaReq?.javaClass?.getMethod("getCoyoteRequest")?.invoke(catalinaReq)
        return (coyoteReq?.javaClass?.getMethod("getBytesRead")?.invoke(coyoteReq) as? Number)?.toLong() ?: -1L
    }

    fun verifyWireCapCrossProductAndCounting(env: PagesHostDispatchProductionPreviewSupport.Env) {
        observedBytes.clear()
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val dbName = "dp_wc_$tag"
        val dbUrl = "jdbc:postgresql://${env.postgres.host}:${env.postgres.firstMappedPort}/$dbName"
        DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
            conn.createStatement().use { it.execute("""CREATE DATABASE "$dbName"""") }
        }
        val peer = bootLowCapMixedPeer(env, dbUrl)
        try {
            val lowPort = peer.webServer!!.port
            val authorId = UUID.randomUUID()
            val email = "wirecap-${authorId.toString().take(8)}@pages1354.test"
            DriverManager.getConnection(dbUrl, env.pgUser, env.pgPass).use { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        "INSERT INTO workspaces(id, name, display_name) " +
                            "VALUES ('${env.workspaceId}', 'pages-mixed-ws', 'Pages Mixed WS') " +
                            "ON CONFLICT (id) DO NOTHING",
                    )
                    SharedE2e.insertHumanUser(
                        connection = conn,
                        id = authorId,
                        email = email,
                        displayName = "WireCap Author",
                        provider = "local",
                        providerSubject = email,
                        isActive = true,
                        isAdmin = false,
                        onConflictDoNothing = true,
                    )
                    st.execute(
                        "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES ('${env.workspaceId}', '$authorId', 'author') " +
                            "ON CONFLICT DO NOTHING",
                    )
                }
            }
            val jwt = E2eSession.jwt(JWT_SECRET, authorId.toString(), email, workspace = "pages-mixed-ws")
            val headers = sessionHeaders(jwt)

            verifyPlatformDeclaredAndChunked(lowPort, env.workspaceId, env.pageId, headers)
            verifyPlatformExactCapPositive(lowPort, env.workspaceId, headers)
            verifyAnonymousChunkedPutZeroBytes(lowPort, env.workspaceId, env.pageId)
            verifyNonPlatformHostsFourZeroFourZeroReads(lowPort, env.workspaceId, env.pageId)
            verifyAuthPassThroughAndNonPagesPreserved(lowPort, headers)
        } finally {
            observedBytes.clear()
            runCatching { peer.close() }
            runCatching {
                DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
                    conn.createStatement().use { it.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""") }
                }
            }
        }
    }

    private fun verifyPlatformDeclaredAndChunked(
        lowPort: Int,
        wsId: UUID,
        pageId: UUID,
        headers: Map<String, String>,
    ) {
        // Declared > cap + 2 MiB drain margin so even drainRefused skips reading; exact 0 stream bytes read!
        val overDeclared = (LOW_CAP + 3_000_000L).toString()
        val targets =
            listOf(
                Triple("POST", "/api/system/v1/workspaces/$wsId/pages", "application/json"),
                Triple("PUT", "/api/system/v1/workspaces/$wsId/pages/$pageId", "application/json"),
                Triple("POST", "/pages-admin/$wsId/pages", "application/x-www-form-urlencoded"),
                Triple("POST", "/pages-admin/$wsId/pages/$pageId/save", "application/x-www-form-urlencoded"),
            )
        for ((method, target, ct) in targets) {
            val reqId = "decl-${UUID.randomUUID()}"
            val resp =
                PagesHostDispatchTestSupport.rawHttp(
                    lowPort,
                    method,
                    target,
                    PLATFORM_HOST,
                    ct,
                    null,
                    headers + mapOf("Content-Length" to overDeclared, COUNT_HEADER to reqId),
                )
            resp.status shouldBe 413
            resp.body shouldContain """"code":"${PagesErrorCodes.PAGE_LIMIT_EXCEEDED}""""
            resp.body shouldContain """"setting":"datapipelines.web.max-request-bytes""""
            bytesReadFor(reqId) shouldBe 0L
        }

        // Chunked cap + 1 + 2 MiB unread tail on JSON POST, JSON PUT, and UI form POST -> 413 at <= cap + 1!
        val tail = "x".repeat(2_097_152)
        val jsonOver = """{"body":{"name":"Over","pad":"${"a".repeat(LOW_CAP.toInt())}$tail"}}"""
        val formOver = "body=" + "a".repeat(LOW_CAP.toInt()) + tail
        val chunkedCases =
            listOf(
                Triple("POST", "/api/system/v1/workspaces/$wsId/pages", "application/json" to jsonOver),
                Triple("PUT", "/api/system/v1/workspaces/$wsId/pages/$pageId", "application/json" to jsonOver),
                Triple("POST", "/pages-admin/$wsId/pages", "application/x-www-form-urlencoded" to formOver),
            )
        for ((method, target, ctBody) in chunkedCases) {
            val reqId = "chk-${UUID.randomUUID()}"
            val resp =
                PagesHostDispatchTestSupport.rawHttpChunked(
                    lowPort,
                    method,
                    target,
                    PLATFORM_HOST,
                    ctBody.first,
                    ctBody.second,
                    headers + mapOf(COUNT_HEADER to reqId),
                )
            resp.status shouldBe 413
            resp.body shouldContain """"code":"${PagesErrorCodes.PAGE_LIMIT_EXCEEDED}""""
            resp.body shouldContain """"setting":"datapipelines.web.max-request-bytes""""
            val pulled = bytesReadFor(reqId)
            (pulled in (LOW_CAP + 1L)..(LOW_CAP + 16_384L)) shouldBe true
        }
    }

    @Suppress("LongMethod")
    private fun verifyPlatformExactCapPositive(
        lowPort: Int,
        wsId: UUID,
        headers: Map<String, String>,
    ) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val base =
            """{"body":{"name":"ExactCap$tag","site":"community","route":"/exact-cap-$tag","title":"Exact",""" +
                """"metadata":{"description":"Exact","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Exact"}}]},""" +
                """"parameters":{},"bindings":{}}}"""
        val padLen = LOW_CAP.toInt() - base.toByteArray(StandardCharsets.UTF_8).size
        val exactJson = base.dropLast(1) + " ".repeat(padLen) + "}"
        exactJson.toByteArray(StandardCharsets.UTF_8).size.toLong() shouldBe LOW_CAP

        val jsonCreate =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "POST",
                "/api/system/v1/workspaces/$wsId/pages",
                PLATFORM_HOST,
                "application/json",
                exactJson,
                headers,
            )
        jsonCreate.status shouldBe 201
        val created = mapper.readTree(jsonCreate.body).path("data")
        val pageId = created.path("id").asText()
        val hash = created.path("hash").asText()

        val putBase =
            """{"expected_hash":"$hash","body":{"name":"ExactCap$tag","site":"community","route":"/exact-cap-$tag","title":"Exact2",""" +
                """"metadata":{"description":"Exact2","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Exact2"}}]},""" +
                """"parameters":{},"bindings":{}}}"""
        val putPad = LOW_CAP.toInt() - putBase.toByteArray(StandardCharsets.UTF_8).size
        val exactPut = putBase.dropLast(1) + " ".repeat(putPad) + "}"
        exactPut.toByteArray(StandardCharsets.UTF_8).size.toLong() shouldBe LOW_CAP
        PagesHostDispatchTestSupport
            .rawHttp(
                lowPort,
                "PUT",
                "/api/system/v1/workspaces/$wsId/pages/$pageId",
                PLATFORM_HOST,
                "application/json",
                exactPut,
                headers,
            ).status shouldBe 200

        val formPrefix =
            "body=" +
                java.net.URLEncoder.encode(
                    """{"name":"ExactForm$tag","site":"community","route":"/exact-form-$tag","title":"Form",""" +
                        """"metadata":{"description":"Form","index":false},"layout":"single-column@1",""" +
                        """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                        """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Form"}}]},""" +
                        """"parameters":{},"bindings":{}}""",
                    StandardCharsets.UTF_8,
                )
        val exactForm = formPrefix + "&" + "p=".padEnd(LOW_CAP.toInt() - formPrefix.length - 1, 'a')
        exactForm.toByteArray(StandardCharsets.UTF_8).size.toLong() shouldBe LOW_CAP
        PagesHostDispatchTestSupport
            .rawHttp(
                lowPort,
                "POST",
                "/pages-admin/$wsId/pages",
                PLATFORM_HOST,
                "application/x-www-form-urlencoded",
                exactForm,
                headers,
            ).status shouldBe 303
    }

    private fun verifyAnonymousChunkedPutZeroBytes(
        lowPort: Int,
        wsId: UUID,
        pageId: UUID,
    ) {
        val target = "/api/system/v1/workspaces/$wsId/pages/$pageId"
        val bigBody = """{"body":{"pad":"${"z".repeat(LOW_CAP.toInt() + 2048)}"}}"""

        // Without CSRF: matches in-limit anonymous PUT (403 auth.csrf.invalid) with 0 body bytes read!
        val inLimitNoCsrf =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "PUT",
                target,
                PLATFORM_HOST,
                "application/json",
                """{"body":{}}""",
            )
        inLimitNoCsrf.status shouldBe 403
        val reqNoCsrf = "anon-nocsrf-${UUID.randomUUID()}"
        val overNoCsrf =
            PagesHostDispatchTestSupport.rawHttpChunked(
                lowPort,
                "PUT",
                target,
                PLATFORM_HOST,
                "application/json",
                bigBody,
                mapOf(COUNT_HEADER to reqNoCsrf),
            )
        overNoCsrf.status shouldBe inLimitNoCsrf.status
        overNoCsrf.body shouldContain "auth.csrf.invalid"
        bytesReadFor(reqNoCsrf) shouldBe 0L

        // With matching CSRF headers: matches in-limit anonymous PUT (401) with 0 body bytes read!
        val csrf = mapOf("Cookie" to "dp_csrf=wc-anon", "DP-CSRF-Token" to "wc-anon")
        val inLimitCsrf =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "PUT",
                target,
                PLATFORM_HOST,
                "application/json",
                """{"body":{}}""",
                csrf,
            )
        inLimitCsrf.status shouldBe 401
        val reqCsrf = "anon-csrf-${UUID.randomUUID()}"
        val overCsrf =
            PagesHostDispatchTestSupport.rawHttpChunked(
                lowPort,
                "PUT",
                target,
                PLATFORM_HOST,
                "application/json",
                bigBody,
                csrf + mapOf(COUNT_HEADER to reqCsrf),
            )
        overCsrf.status shouldBe 401
        bytesReadFor(reqCsrf) shouldBe 0L
    }

    private fun verifyNonPlatformHostsFourZeroFourZeroReads(
        lowPort: Int,
        wsId: UUID,
        pageId: UUID,
    ) {
        val overDeclaredBody = "a".repeat(LOW_CAP.toInt() + 1024)
        val bigChunked = """{"pad":"${"q".repeat(LOW_CAP.toInt() + 1024)}"}"""
        val hosts = listOf(CUSTOMER_HOST, PREVIEW_HOST, UNKNOWN_HOST)
        val routes =
            listOf(
                "POST" to "/api/system/v1/workspaces/$wsId/pages",
                "PUT" to "/api/system/v1/workspaces/$wsId/pages/$pageId",
                "POST" to "/pages-admin/$wsId/pages/$pageId/save",
                "PUT" to "/pages-admin/$wsId/pages/$pageId/save",
            )
        for (host in hosts) {
            for ((method, path) in routes) {
                val rDecl = "np-d-${UUID.randomUUID()}"
                val dResp =
                    PagesHostDispatchTestSupport.rawHttp(
                        lowPort,
                        method,
                        path,
                        host,
                        "application/json",
                        overDeclaredBody,
                        mapOf(COUNT_HEADER to rDecl),
                    )
                dResp.status shouldBe 404
                dResp.body shouldNotContain PagesErrorCodes.PAGE_LIMIT_EXCEEDED
                bytesReadFor(rDecl) shouldBe 0L

                val rChk = "np-c-${UUID.randomUUID()}"
                val cResp =
                    PagesHostDispatchTestSupport.rawHttpChunked(
                        lowPort,
                        method,
                        path,
                        host,
                        "application/json",
                        bigChunked,
                        mapOf(COUNT_HEADER to rChk),
                    )
                cResp.status shouldBe 404
                cResp.body shouldNotContain PagesErrorCodes.PAGE_LIMIT_EXCEEDED
                bytesReadFor(rChk) shouldBe 0L
            }
        }
        // Unreserved customer POST /about still returns 405 Allow: GET, HEAD!
        val aboutPost = PagesHostDispatchTestSupport.rawHttp(lowPort, "POST", "/about", CUSTOMER_HOST, "text/plain", "hi")
        aboutPost.status shouldBe 405
        aboutPost.header("allow") shouldContain "GET"
    }

    private fun verifyAuthPassThroughAndNonPagesPreserved(
        lowPort: Int,
        headers: Map<String, String>,
    ) {
        val overAuthBody = """{"name":"auth-pass","pad":"${"m".repeat(LOW_CAP.toInt() + 4096)}"}"""
        val authPost =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "POST",
                "/api/system/v1/admin/auth/providers",
                PLATFORM_HOST,
                "application/json",
                overAuthBody,
                headers,
            )
        (authPost.status != 413) shouldBe true
        authPost.body shouldNotContain PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        authPost.body shouldNotContain PipelineErrorCodes.Request.BODY_TOO_LARGE

        val authPut =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "PUT",
                "/api/system/v1/admin/auth/providers/${UUID.randomUUID()}",
                PLATFORM_HOST,
                "application/json",
                overAuthBody,
                headers,
            )
        (authPut.status != 413) shouldBe true

        val overDeclared = (LOW_CAP + 3_000_000L).toString()
        val apiV1 =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "POST",
                "/api/v1/pipelines",
                PLATFORM_HOST,
                "application/json",
                null,
                headers + mapOf("Content-Length" to overDeclared),
            )
        apiV1.status shouldBe 413
        apiV1.body shouldContain PipelineErrorCodes.Request.BODY_TOO_LARGE
        apiV1.body shouldContain """"limit_bytes":$LOW_CAP"""

        val mcpDecl =
            PagesHostDispatchTestSupport.rawHttp(
                lowPort,
                "POST",
                "/mcp",
                PLATFORM_HOST,
                "application/json",
                null,
                mapOf("Content-Length" to overDeclared),
            )
        mcpDecl.status shouldBe 413
        mcpDecl.body shouldContain PipelineErrorCodes.Request.BODY_TOO_LARGE
    }

    /**
     * Verifies PNG `349528` encoded / `262144` decoded HTTP boundaries over BOTH System JSON
     * `PUT .../sites/{site}/branding` and UI CSRF `POST .../sites/{site}/branding/save` on an enrolled peer.
     */
    fun verifyBrandingPngHttpBoundaries(cluster: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val exactPng = buildValidPngOfExactSize(262_144)
        val exactB64 = Base64.getEncoder().encodeToString(exactPng)
        exactPng.size shouldBe 262_144
        exactB64.length shouldBe 349_528

        val decodedOverPng = buildValidPngOfExactSize(262_145)
        val decodedOverB64 = Base64.getEncoder().encodeToString(decodedOverPng)
        decodedOverPng.size shouldBe 262_145
        decodedOverB64.length shouldBe 349_528

        val encodedOverB64 = "A".repeat(349_529)
        val malformedPadB64 = "AAAA==="
        val notPngB64 = Base64.getEncoder().encodeToString("not-a-png-header".toByteArray())

        // 1. System JSON PUT exact 262,144 / 349,528 -> 200!
        var rev = readSiteRevision(cluster)
        val okJson =
            PagesTwoPeerEnrolledRig.putSys(
                cluster.portA,
                cluster.wsA,
                "/sites/${cluster.siteA}/branding",
                """{"expected_revision":$rev,"value":{"alt":"Exact Logo","png_base64":"$exactB64"}}""",
                cluster.adminJwt,
            )
        okJson.statusCode() shouldBe 200

        // 2. UI CSRF POST exact 262,144 / 349,528 -> 303!
        rev = readSiteRevision(cluster)
        val okUi = postUiBranding(cluster, rev, "Exact UI Logo", exactB64)
        okUi.statusCode() shouldBe 303

        // 3. +1 decoded (262,145 bytes) AND +1 encoded (349,529 chars) -> 413 page.limit_exceeded (setting = max-branding-bytes)!
        rev = readSiteRevision(cluster)
        for (over in listOf(decodedOverB64, encodedOverB64)) {
            val jOver =
                PagesTwoPeerEnrolledRig.putSys(
                    cluster.portA,
                    cluster.wsA,
                    "/sites/${cluster.siteA}/branding",
                    """{"expected_revision":$rev,"value":{"alt":"Too Big","png_base64":"$over"}}""",
                    cluster.adminJwt,
                )
            jOver.statusCode() shouldBe 413
            jOver.asString() shouldContain PagesErrorCodes.PAGE_LIMIT_EXCEEDED
            jOver.asString() shouldContain "max-branding-bytes"

            val uOver = postUiBranding(cluster, rev, "Too Big UI", over)
            uOver.statusCode() shouldBe 413
            uOver.asString() shouldContain PagesErrorCodes.PAGE_LIMIT_EXCEEDED
            uOver.asString() shouldContain "max-branding-bytes"
        }

        // 4. Malformed Base64 padding & non-PNG within caps -> 400 page.invalid_asset on BOTH JSON & UI!
        for (bad in listOf(malformedPadB64, notPngB64)) {
            val jBad =
                PagesTwoPeerEnrolledRig.putSys(
                    cluster.portA,
                    cluster.wsA,
                    "/sites/${cluster.siteA}/branding",
                    """{"expected_revision":$rev,"value":{"alt":"Bad","png_base64":"$bad"}}""",
                    cluster.adminJwt,
                )
            jBad.statusCode() shouldBe 400
            jBad.asString() shouldContain PagesErrorCodes.PAGE_INVALID_ASSET

            val uBad = postUiBranding(cluster, rev, "Bad UI", bad)
            uBad.statusCode() shouldBe 400
            uBad.asString() shouldContain PagesErrorCodes.PAGE_INVALID_ASSET
        }
    }

    /**
     * Verifies all 4 live-form CSP configurations + mixed-mode runtime inventory (servlets, filters,
     * security chain, handler methods, and the exact 5 `RequestLimitsConfiguration.URL_PATTERNS`).
     */
    @Suppress("LongMethod")
    fun verifyFourCspConfigurationsAndMixedInventory(
        env: PagesHostDispatchProductionPreviewSupport.Env,
        liveContext: ApplicationContext,
    ) {
        // Mixed-mode inventory verification (1354:251-255):
        RequestLimitsConfiguration.URL_PATTERNS shouldContainExactlyInAnyOrder
            listOf("/api/v1/*", "/mcp", "/mcp/*", "/api/system/v1/workspaces/*", "/pages-admin/*")
        val filters = EntryRuntime.filters(liveContext).map { it.key }
        filters.any { it.contains("PagesHostClassifierFilter") || it.contains("pagesHostClassifierFilter") } shouldBe true
        filters.any { it.contains("RequestBodyCapFilter") } shouldBe true
        val handlers = EntryDiscovery.handlerMethods(liveContext)
        handlers.any { it.pattern.startsWith("/api/system/v1/workspaces/{workspaceId}/pages") } shouldBe true
        handlers.any { it.pattern.startsWith("/pages-admin/{workspaceId}/pages") } shouldBe true

        val authorId = UUID.randomUUID()
        val email = "csp4-${authorId.toString().take(8)}@pages1354.test"
        env.jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = authorId,
                    email = email,
                    displayName = "CSP Author",
                    provider = "local",
                    providerSubject = email,
                    isActive = true,
                    isAdmin = false,
                    onConflictDoNothing = true,
                )
            },
        )
        env.jdbc.update(
            "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author') ON CONFLICT DO NOTHING",
            env.workspaceId,
            authorId,
        )
        E2eSession.seedAuthenticator(env.pgUrl, env.pgUser, env.pgPass, authorId.toString(), epoch = 1)
        val jwt = E2eSession.jwt(JWT_SECRET, authorId.toString(), email, workspace = "pages-mixed-ws", seedAuthenticator = false)
        val authHeaders = sessionHeaders(jwt)

        // Config (i): Verified mixed + preview origin -> live-form GET & POST 200 carry exact preview origin in 1 CSP header;
        // System JSON POST, ordinary /pages-admin editor, and 401/403/CSRF denials carry strict base CSP only!
        val liveGet =
            PagesHostDispatchTestSupport.rawHttp(
                env.port,
                "GET",
                "/pages-admin/${env.workspaceId}/pages/${env.pageId}/preview",
                PLATFORM_HOST,
                extraHeaders = authHeaders,
            )
        liveGet.status shouldBe 200
        val getCspHeaders = liveGet.headers["content-security-policy"].orEmpty()
        getCspHeaders.size shouldBe 1
        getCspHeaders.single() shouldContain "frame-src https://$PREVIEW_HOST"
        getCspHeaders.single() shouldContain "form-action 'self' https://$PREVIEW_HOST"

        val livePost =
            PagesHostDispatchTestSupport.rawHttp(
                env.port,
                "POST",
                "/pages-admin/${env.workspaceId}/pages/${env.pageId}/preview",
                PLATFORM_HOST,
                "application/x-www-form-urlencoded",
                "expected_hash=${env.bodyHash}&records=published",
                authHeaders,
            )
        livePost.status shouldBe 200
        val postCspHeaders = livePost.headers["content-security-policy"].orEmpty()
        postCspHeaders.size shouldBe 1
        postCspHeaders.single() shouldContain "https://$PREVIEW_HOST"

        val jsonPost =
            PagesHostDispatchTestSupport.rawHttp(
                env.port,
                "POST",
                "/api/system/v1/workspaces/${env.workspaceId}/pages/${env.pageId}/preview",
                PLATFORM_HOST,
                "application/json",
                """{"expected_hash":"${env.bodyHash}","records":"published"}""",
                authHeaders,
            )
        jsonPost.status shouldBe 200
        jsonPost.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"

        val editorGet =
            PagesHostDispatchTestSupport.rawHttp(
                env.port,
                "GET",
                "/pages-admin/${env.workspaceId}/pages/new",
                PLATFORM_HOST,
                extraHeaders = authHeaders,
            )
        editorGet.status shouldBe 200
        editorGet.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"

        val unauthGet =
            PagesHostDispatchTestSupport.rawHttp(
                env.port,
                "GET",
                "/pages-admin/${env.workspaceId}/pages/${env.pageId}/preview",
                PLATFORM_HOST,
            )
        (unauthGet.status in listOf(302, 401, 403)) shouldBe true
        unauthGet.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"

        val badCsrfPost =
            PagesHostDispatchTestSupport.rawHttp(
                env.port,
                "POST",
                "/pages-admin/${env.workspaceId}/pages/${env.pageId}/preview",
                PLATFORM_HOST,
                "application/x-www-form-urlencoded",
                "expected_hash=${env.bodyHash}&records=published",
                mapOf("Cookie" to "dp_session=$jwt"),
            )
        badCsrfPost.status shouldBe 403
        badCsrfPost.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"

        // Config (ii) & (iii) run against a clean fresh DB (so operational sites rows from live server don't block stock startup).
        val cspDbName = "dp_csp_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val cspDbUrl = "jdbc:postgresql://${env.postgres.host}:${env.postgres.firstMappedPort}/$cspDbName"
        DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
            conn.createStatement().use { it.execute("""CREATE DATABASE "$cspDbName"""") }
        }
        try {
            // Config (ii): Verified mixed WITHOUT datapipelines.pages.preview-origin -> strict base CSP & 409!
            val mixedNoPreview = bootCspVariantPeer(env, cspDbUrl, includeMixedFiles = true, previewOrigin = "")
            try {
                seedCspVariantUser(cspDbUrl, env, authorId, email)
                val resp =
                    PagesHostDispatchTestSupport.rawHttp(
                        mixedNoPreview.webServer!!.port,
                        "GET",
                        "/pages-admin/${env.workspaceId}/pages/${env.pageId}/preview",
                        PLATFORM_HOST,
                        extraHeaders = authHeaders,
                    )
                resp.status shouldBe 409
                resp.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"
            } finally {
                runCatching { mixedNoPreview.close() }
            }

            // Config (iii): preview-origin set WITHOUT verified mixed enrollment -> strict base CSP & 409!
            val previewNoMixed = bootCspVariantPeer(env, cspDbUrl, includeMixedFiles = false, previewOrigin = "https://$PREVIEW_HOST")
            try {
                val resp =
                    PagesHostDispatchTestSupport.rawHttp(
                        previewNoMixed.webServer!!.port,
                        "GET",
                        "/pages-admin/${env.workspaceId}/pages/${env.pageId}/preview",
                        PLATFORM_HOST,
                        extraHeaders = authHeaders,
                    )
                resp.status shouldBe 409
                resp.header("content-security-policy").orEmpty() shouldNotContain "https://$PREVIEW_HOST"
            } finally {
                runCatching { previewNoMixed.close() }
            }
        } finally {
            runCatching {
                DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
                    conn.createStatement().use { it.execute("""DROP DATABASE IF EXISTS "$cspDbName" WITH (FORCE)""") }
                }
            }
        }
    }

    private fun seedCspVariantUser(
        dbUrl: String,
        env: PagesHostDispatchProductionPreviewSupport.Env,
        authorId: UUID,
        email: String,
    ) {
        DriverManager.getConnection(dbUrl, env.pgUser, env.pgPass).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO workspaces(id, name, display_name) VALUES ('${env.workspaceId}', 'pages-mixed-ws', 'Pages Mixed WS') " +
                        "ON CONFLICT (id) DO NOTHING",
                )
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = authorId,
                    email = email,
                    displayName = "CSP Author",
                    provider = "local",
                    providerSubject = email,
                    isActive = true,
                    isAdmin = false,
                    onConflictDoNothing = true,
                )
                st.execute(
                    "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES ('${env.workspaceId}', '$authorId', 'author') " +
                        "ON CONFLICT DO NOTHING",
                )
            }
            copySignIn(env, conn, authorId)
        }
        E2eSession.seedAuthenticator(dbUrl, env.pgUser, env.pgPass, authorId.toString(), epoch = 1)
    }

    /** The session of [authorId] is live on the variant's own database too: its one recorded sign-in, under the same id (#1239). */
    private fun copySignIn(
        env: PagesHostDispatchProductionPreviewSupport.Env,
        target: Connection,
        authorId: UUID,
    ) {
        val signIn =
            env.jdbc.queryForObject("SELECT id FROM public.oauth_system_ceremonies WHERE member_id = ?", UUID::class.java, authorId)
        target
            .prepareStatement(
                "INSERT INTO public.oauth_system_ceremonies " +
                    "(id, member_id, origin, login_method, factor_epoch, created_at, expires_at) " +
                    "VALUES (?, ?, 'https://e2e.example', 'pwd', 1, NOW(), NOW() + INTERVAL '8 hours')",
            ).use { ps ->
                ps.setObject(1, signIn)
                ps.setObject(2, authorId)
                ps.executeUpdate() shouldBe 1
            }
    }

    private fun bootLowCapMixedPeer(
        env: PagesHostDispatchProductionPreviewSupport.Env,
        jdbcUrl: String,
    ): ServletWebServerApplicationContext {
        val props =
            PagesTwoPeerHelpers.baseSpringProps(
                jdbcUrl = jdbcUrl,
                pgUser = env.pgUser,
                pgPass = env.pgPass,
                jwtSecret = JWT_SECRET,
            )
        props.putAll(
            mapOf(
                "DATAPIPELINES_REDIS_HOST" to env.redisHost,
                "DATAPIPELINES_REDIS_PORT" to env.redisPort.toString(),
                "DATAPIPELINES_REDIS_PASSWORD" to "",
                "datapipelines.redis.host" to env.redisHost,
                "datapipelines.redis.port" to env.redisPort.toString(),
                "datapipelines.redis.password" to "",
                "datapipelines.auth.base-url" to "https://$PLATFORM_HOST",
                "DATAPIPELINES_AUTH_BASE_URL" to "https://$PLATFORM_HOST",
                "datapipelines.org.currency.code" to "USD",
                "DATAPIPELINES_ORG_CURRENCY_CODE" to "USD",
                "datapipelines.web.max-request-bytes" to LOW_CAP.toString(),
                "DATAPIPELINES_WEB_MAX_REQUEST_BYTES" to LOW_CAP.toString(),
                "datapipelines.pages.preview-origin" to "https://$PREVIEW_HOST",
                "DATAPIPELINES_PAGES_PREVIEW_ORIGIN" to "https://$PREVIEW_HOST",
                "datapipelines.pages.ingress-listeners" to
                    "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32",
                "DATAPIPELINES_PAGES_INGRESS_LISTENERS" to
                    "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32",
                "DP_PAGES_INGRESS_FILE" to env.ingressFile.toAbsolutePath().toString(),
                "DP_PAGES_HANDOFF_PASSWORD_FILE" to env.handoffPwFile.toAbsolutePath().toString(),
                "DP_PAGES_PREVIEW_RECOVERY_FILE" to env.recoveryFile.toAbsolutePath().toString(),
            ),
        )
        return SpringApplicationBuilder(DatapipelinesApplication::class.java, StreamByteCountingConfig::class.java)
            .properties(props)
            .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
    }

    private fun bootCspVariantPeer(
        env: PagesHostDispatchProductionPreviewSupport.Env,
        jdbcUrl: String,
        includeMixedFiles: Boolean,
        previewOrigin: String,
    ): ServletWebServerApplicationContext {
        val props =
            PagesTwoPeerHelpers.baseSpringProps(
                jdbcUrl = jdbcUrl,
                pgUser = env.pgUser,
                pgPass = env.pgPass,
                jwtSecret = JWT_SECRET,
            )
        props.putAll(
            mapOf(
                "DATAPIPELINES_REDIS_HOST" to env.redisHost,
                "DATAPIPELINES_REDIS_PORT" to env.redisPort.toString(),
                "DATAPIPELINES_REDIS_PASSWORD" to "",
                "datapipelines.redis.host" to env.redisHost,
                "datapipelines.redis.port" to env.redisPort.toString(),
                "datapipelines.redis.password" to "",
                "datapipelines.auth.base-url" to "https://$PLATFORM_HOST",
                "DATAPIPELINES_AUTH_BASE_URL" to "https://$PLATFORM_HOST",
                "datapipelines.org.currency.code" to "USD",
                "DATAPIPELINES_ORG_CURRENCY_CODE" to "USD",
                "datapipelines.pages.preview-origin" to previewOrigin,
                "DATAPIPELINES_PAGES_PREVIEW_ORIGIN" to previewOrigin,
            ),
        )
        if (includeMixedFiles) {
            props["datapipelines.pages.ingress-listeners"] =
                "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32"
            props["DATAPIPELINES_PAGES_INGRESS_LISTENERS"] =
                "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32"
            props["DP_PAGES_INGRESS_FILE"] = env.ingressFile.toAbsolutePath().toString()
            props["DP_PAGES_HANDOFF_PASSWORD_FILE"] = env.handoffPwFile.toAbsolutePath().toString()
            props["DP_PAGES_PREVIEW_RECOVERY_FILE"] = env.recoveryFile.toAbsolutePath().toString()
        }
        return SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .properties(props)
            .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
    }

    private fun readSiteRevision(cluster: PagesTwoPeerEnrolledRig.TwoPeerCluster): Long =
        mapper
            .readTree(PagesTwoPeerEnrolledRig.getSys(cluster.portA, cluster.wsA, "/sites/${cluster.siteA}", cluster.adminJwt).asString())
            .path("data")
            .path("revision")
            .asLong()

    private fun postUiBranding(
        cluster: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        rev: Long,
        alt: String,
        pngB64: String,
    ) = io.restassured.RestAssured
        .given()
        .port(cluster.portA)
        .cookie("dp_session", cluster.adminJwt)
        .cookie("dp_csrf", "brand-csrf")
        .header("DP-CSRF-Token", "brand-csrf")
        .redirects()
        .follow(false)
        .contentType(io.restassured.http.ContentType.URLENC)
        .formParam("expected_revision", rev.toString())
        .formParam("alt", alt)
        .formParam("png_base64", pngB64)
        .post("/pages-admin/${cluster.wsA}/sites/${cluster.siteA}/branding/save")
        .then()
        .extract()

    /** Crafts a valid 1x1 ImageIO PNG padded with a valid CRC32 ancillary `tEXt` chunk to exact [targetBytes]. */
    private fun buildValidPngOfExactSize(targetBytes: Int): ByteArray {
        val img = BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)
        img.setRGB(0, 0, 0x00112233)
        val rawOut = ByteArrayOutputStream()
        ImageIO.write(img, "png", rawOut)
        val base = rawOut.toByteArray()
        // IEND chunk is always the final 12 bytes (4 len + 4 "IEND" + 4 CRC).
        val iendLen = 12
        val extraNeeded = targetBytes - base.size
        require(extraNeeded >= 16) { "Target PNG size $targetBytes too small for base ${base.size}" }
        val textDataLen = extraNeeded - 12 // 4 length + 4 type ("tEXt") + textDataLen + 4 CRC
        val payload = ByteArray(textDataLen) { 'a'.code.toByte() }
        payload[0] = 'k'.code.toByte()
        payload[1] = 0
        val out = ByteArrayOutputStream(targetBytes)
        out.write(base, 0, base.size - iendLen)
        val dos = DataOutputStream(out)
        dos.writeInt(textDataLen)
        val typeBytes = "tEXt".toByteArray(StandardCharsets.US_ASCII)
        dos.write(typeBytes)
        dos.write(payload)
        val crc =
            CRC32().apply {
                update(typeBytes)
                update(payload)
            }
        dos.writeInt(crc.value.toInt())
        out.write(base, base.size - iendLen, iendLen)
        return out.toByteArray()
    }

    private fun bytesReadFor(reqId: String): Long = observedBytes[reqId]?.get() ?: 0L

    private fun sessionHeaders(jwt: String): Map<String, String> =
        mapOf("Cookie" to "dp_session=$jwt; dp_csrf=wc-csrf", "DP-CSRF-Token" to "wc-csrf")
}
