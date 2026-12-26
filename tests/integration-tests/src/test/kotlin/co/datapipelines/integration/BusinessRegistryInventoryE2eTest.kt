package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.authorization.BusinessBrowserCallerOutcome
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.VerifiedBusinessBrowserCaller
import co.datapipelines.pipeline.RequestLimits.MAX_NESTING_DEPTH
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.sql.DriverManager
import java.util.UUID

/**
 * Conditional Business registry inventory and boundary walk (#1293 A01b), beside
 * `LakeEnabledEntryInventoryE2eTest`:
 *
 * 1. With `datapipelines.business.enabled=true` and NO `BusinessBrowserCallerPort` (production shape
 *    until #1239/#1295), ZERO Business registry HTTP routes are registered.
 * 2. With `datapipelines.business.enabled=true` and a test `BusinessBrowserCallerPort`, EVERY
 *    `RolePermissions.BUSINESS_ONLY` route in `docs/auth.md §7.6` is registered, has zero unplaced
 *    or phantom routes, and passes the positive and every-denial walk (unauthenticated, System super
 *    admin denied, acting denied, missing/stale `X-Page-Context` 409, ungranted principal denied,
 *    Business admin admitted to Business routes and refused on System routes).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessRegistryInventoryE2eTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_registry_inv_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun migrateDatabase() {
        harness.provisionAndMigrate()
    }

    @Test
    fun `business enabled without BusinessBrowserCallerPort registers zero Business registry HTTP routes`() {
        val ctx = bootApp(withTestVerifier = false)
        try {
            val port = requireNotNull(ctx.environment.getProperty("local.server.port")).toInt()
            val handlers = EntryDiscovery.handlerMethods(ctx)
            val businessOnly = EntryDiscovery.businessOnlyPermissions
            val registeredBusiness =
                handlers
                    .filter {
                        it.permission in businessOnly ||
                            it.pattern.startsWith("/api/business/v1/") ||
                            it.pattern == "/admin/auth/business"
                    }.map { "${it.method} ${EntryDiscovery.canonical(it.pattern)} ${it.handler} (${it.permission})" }

            withClue("Business HTTP routes registered without a verified BusinessBrowserCallerPort") {
                registeredBusiness.joinToString("\n") shouldBe ""
            }

            // Direct calls to Business UI and API return 404 (not mapped) or 401/403 (never 200).
            val uiResp =
                given()
                    .port(port)
                    .redirects()
                    .follow(false)
                    .get("/admin/auth/business")
            val apiResp =
                given()
                    .port(port)
                    .redirects()
                    .follow(false)
                    .get("/api/business/v1/admin/auth/clients")
            (uiResp.statusCode() in setOf(401, 403, 404)) shouldBe true
            (apiResp.statusCode() in setOf(401, 403, 404)) shouldBe true
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `business enabled with test BusinessBrowserCallerPort registers complete §7-6 inventory and enforces every boundary`() {
        harness.reset()
        val fixture = seedBusinessAndSystemFixture()
        TestBusinessCallerPortHolder.reset(fixture)
        val ctx = bootApp(withTestVerifier = true)
        try {
            val port = requireNotNull(ctx.environment.getProperty("local.server.port")).toInt()
            assertFullBusinessInventory(ctx)
            assertBusinessAndSystemBoundaryWalk(port, fixture)
            val sysJwt = E2eSession.jwt(SharedApp.jwtSecret, fixture.systemAdminId.toString(), "sysadmin@biz-inv.test", workspace = null)
            assertRegistryRequestDepth(port, fixture, sysJwt)
            ConfigurationBusinessCallerChecks(database, sysJwt, fixture.pageContextHex) { registryMutation(port) }.run()
            // A1 g (R4-D3): GET on TransitionAudience.SYSTEM.statusUrl of a random id as super admin answers 404.
            given()
                .port(port)
                .redirects()
                .follow(false)
                .cookie(E2eSession.COOKIE, sysJwt)
                .accept(ContentType.JSON)
                .get(TransitionAudience.SYSTEM.statusUrl(UUID.randomUUID()))
                .statusCode() shouldBe 404
        } finally {
            TestBusinessCallerPortHolder.clear()
            ctx.close()
        }
    }

    private fun assertRegistryRequestDepth(
        port: Int,
        fixture: BoundaryFixture,
        systemJwt: String,
    ) {
        assertRegistryRequestDepth("/api/business/v1/admin/auth/clients", "application.invalid_input") {
            registryMutation(port)
                .header("Authorization", "Bearer admin")
                .header(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, fixture.pageContextHex)
        }
        assertRegistryRequestDepth("/api/system/v1/admin/auth/providers", "auth.provider.invalid_input") {
            registryMutation(port).cookie(E2eSession.COOKIE, systemJwt)
        }
    }

    private fun registryMutation(port: Int): RequestSpecification =
        given()
            .port(port)
            .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
            .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
            .header("Origin", "http://localhost:$port")
            .contentType(ContentType.JSON)
            .accept(ContentType.JSON)

    private fun assertRegistryRequestDepth(
        path: String,
        code: String,
        request: () -> RequestSpecification,
    ) {
        val over = request().body(registryBodyAtDepth(MAX_NESTING_DEPTH + 1)).post(path)
        withClue("$path over the depth limit: ${over.asString()}") {
            over.statusCode() shouldBe 400
            over.header("Cache-Control") shouldContain "no-store"
            over.jsonPath().getString("error.code") shouldBe code
            over.jsonPath().getString("error.details.reason") shouldBe "malformed_json"
            over.jsonPath().getString("error.message") shouldContain "nesting depth"
        }

        val at = request().body(registryBodyAtDepth(MAX_NESTING_DEPTH)).post(path)
        withClue("$path at the depth limit: ${at.asString()}") {
            at.statusCode() shouldBe 400
            at.header("Cache-Control") shouldContain "no-store"
            at.jsonPath().getString("error.code") shouldBe code
            at.jsonPath().getString("error.details.reason") shouldBe "invalid_json"
            at.jsonPath().getString("error.message") shouldNotContain "nesting depth"
        }
    }

    private fun registryBodyAtDepth(depth: Int): String = """{"pad":""" + "[".repeat(depth - 1) + "0" + "]".repeat(depth - 1) + "}"

    private fun assertFullBusinessInventory(ctx: org.springframework.context.ApplicationContext) {
        val doc = RoleMatrixDocE2e.read()
        val rows = RoleMatrixDocE2e.permissionRows(doc)
        val publicHandlers = EntryContract.publicContract(doc).flatMap { it.handlers }.toSet()
        val handlers = EntryDiscovery.handlerMethods(ctx)
        val businessOnly = EntryDiscovery.businessOnlyPermissions

        val unplaced =
            handlers.mapNotNull { h ->
                val route = "${h.method} ${EntryDiscovery.canonical(h.pattern)}"
                val placed =
                    if (h.public) {
                        "$route ${h.handler}" in publicHandlers
                    } else {
                        h.permission != null && route in rows[h.permission]?.routes.orEmpty()
                    }
                if (placed) null else "$route ${h.handler} (${h.permission ?: if (h.public) "public" else "no permission"})"
            }
        val registered =
            handlers
                .filterNot { it.public }
                .flatMap { h -> h.verbs.map { "${h.permission} $it ${EntryDiscovery.canonical(h.pattern)}" } }
                .toSet()
        val phantomAll =
            rows.flatMap { (permission, cells) -> cells.routes.map { "$permission $it" } }.filterNot { it in registered }
        val businessRegistered =
            handlers
                .filter { it.permission in businessOnly }
                .map { "${it.permission} ${it.method} ${EntryDiscovery.canonical(it.pattern)}" }

        println("event=entry.inventory.business total=${handlers.size} business=${businessRegistered.size}")
        withClue("handlers placed on no §7.6 row and in no §8.6.2 row") { unplaced.joinToString("\n") shouldBe "" }
        withClue("§7.6 routes no registered handler declares when Business + verifier are enabled") {
            phantomAll.joinToString("\n") shouldBe ""
        }
        // 1 Business UI page + 5 collections x 5 verbs = 26 Business routes
        businessRegistered.size shouldBe 26
    }

    private fun assertBusinessAndSystemBoundaryWalk(
        port: Int,
        fixture: BoundaryFixture,
    ) {
        val businessApiRoutes =
            listOf(
                "/api/business/v1/admin/auth/provider-bindings",
                "/api/business/v1/admin/auth/clients",
                "/api/business/v1/admin/auth/services",
                "/api/business/v1/admin/auth/admissions",
                "/api/business/v1/admin/auth/tenant-bindings",
            )
        assertBusinessRouteDenials(port, fixture, businessApiRoutes)
        assertBusinessAdminAllowsAndSystemDenial(port, fixture, businessApiRoutes)
    }

    private fun assertBusinessRouteDenials(
        port: Int,
        fixture: BoundaryFixture,
        businessApiRoutes: List<String>,
    ) {
        val systemJwt = E2eSession.jwt(SharedApp.jwtSecret, fixture.systemAdminId.toString(), "sysadmin@biz-inv.test", workspace = null)
        // 1. System super admin is REFUSED on every Business route (strict side separation)
        given()
            .port(port)
            .redirects()
            .follow(false)
            .cookie(E2eSession.COOKIE, systemJwt)
            .get("/admin/auth/business")
            .statusCode() shouldBe 403
        businessApiRoutes.forEach { route ->
            given()
                .port(port)
                .redirects()
                .follow(false)
                .cookie(E2eSession.COOKIE, systemJwt)
                .accept(ContentType.JSON)
                .get(route)
                .statusCode() shouldBe 403
        }
        // 2. Unauthenticated is refused (401 on API, 302/401 on UI)
        businessApiRoutes.forEach { route ->
            given()
                .port(port)
                .redirects()
                .follow(false)
                .accept(ContentType.JSON)
                .get(route)
                .statusCode() shouldBe 401
        }
        // 3. Acting Business caller is denied 403
        given()
            .port(port)
            .header("Authorization", "Bearer acting")
            .header(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, fixture.pageContextHex)
            .accept(ContentType.JSON)
            .get("/api/business/v1/admin/auth/clients")
            .statusCode() shouldBe 403
        // 4. Missing or stale X-Page-Context is refused 409 application.context_changed
        val missingCtx =
            given()
                .port(port)
                .header("Authorization", "Bearer admin")
                .accept(ContentType.JSON)
                .get("/api/business/v1/admin/auth/clients")
        missingCtx.statusCode() shouldBe 409
        missingCtx.asString() shouldContain BusinessRequestAuthorizer.CODE_CONTEXT_CHANGED
        val staleCtx =
            given()
                .port(port)
                .header("Authorization", "Bearer admin")
                .header(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, "f".repeat(64))
                .accept(ContentType.JSON)
                .get("/api/business/v1/admin/auth/clients")
        staleCtx.statusCode() shouldBe 409
        staleCtx.asString() shouldContain BusinessRequestAuthorizer.CODE_CONTEXT_CHANGED
    }

    private fun assertBusinessAdminAllowsAndSystemDenial(
        port: Int,
        fixture: BoundaryFixture,
        businessApiRoutes: List<String>,
    ) {
        // 5. Business caller with NO Business grants is denied 403 on UI and API
        given()
            .port(port)
            .redirects()
            .follow(false)
            .header("Authorization", "Bearer ungranted")
            .get("/admin/auth/business")
            .statusCode() shouldBe 403
        businessApiRoutes.forEach { route ->
            given()
                .port(port)
                .header("Authorization", "Bearer ungranted")
                .header(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, fixture.pageContextHex)
                .accept(ContentType.JSON)
                .get(route)
                .statusCode() shouldBe 403
        }
        // 6. Verified Business admin succeeds on /admin/auth/business, /admin/auth, /admin/auth/providers, and all 5 Business APIs
        val bizPage = given().port(port).header("Authorization", "Bearer admin").get("/admin/auth/business")
        bizPage.statusCode() shouldBe 200
        bizPage.asString() shouldContain "Business"
        bizPage.asString() shouldNotContain "system-provider-create-form"
        val sharedIndex = given().port(port).header("Authorization", "Bearer admin").get("/admin/auth")
        sharedIndex.statusCode() shouldBe 200
        sharedIndex.asString() shouldContain "/admin/auth/business"
        sharedIndex.asString() shouldNotContain "/admin/auth/system"
        val sharedProviders = given().port(port).header("Authorization", "Bearer admin").get("/admin/auth/providers")
        sharedProviders.statusCode() shouldBe 200
        sharedProviders.asString() shouldNotContain "system-provider-create-form"
        businessApiRoutes.forEach { route ->
            given()
                .port(port)
                .header("Authorization", "Bearer admin")
                .header(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, fixture.pageContextHex)
                .accept(ContentType.JSON)
                .get(route)
                .statusCode() shouldBe 200
        }
        // 7. Verified Business admin is REFUSED on System Auth UI and System Provider API (never authenticated as a System principal)
        val sysUiStatus =
            given()
                .port(port)
                .redirects()
                .follow(false)
                .header("Authorization", "Bearer admin")
                .get("/admin/auth/system")
                .statusCode()
        (sysUiStatus in setOf(302, 401, 403)) shouldBe true
        val sysApiStatus =
            given()
                .port(port)
                .header("Authorization", "Bearer admin")
                .accept(ContentType.JSON)
                .get("/api/system/v1/admin/auth/providers")
                .statusCode()
        (sysApiStatus in setOf(401, 403)) shouldBe true
    }

    private fun seedBusinessAndSystemFixture(): BoundaryFixture {
        val systemAdminId = UUID.randomUUID()
        DriverManager.getConnection(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES ('$systemAdminId', 'sysadmin@biz-inv.test', 'Sys Admin', 'local', 'sys-$systemAdminId', TRUE, TRUE)",
                )
                st.execute(
                    "INSERT INTO public.member_authenticators (" +
                        "member_id, status, epoch, secret_sealed, encryption_key_version, last_accepted_step, enrolled_at" +
                        ") VALUES ('$systemAdminId', 'ACTIVE', 1, E'\\\\x${"01".repeat(40)}', 1, 1, NOW())",
                )
            }
        }
        val tuple =
            harness.openReplica().use { replica ->
                val biz = BusinessContractScenario(harness, replica)
                val admin = biz.administrator()
                val client = biz.client(admin)
                biz.admitted(admin, client, admin)
                val adminGrant = biz.assignmentOf(admin)
                val adminSid = UUID.randomUUID()
                biz.approved(
                    co.datapipelines.authorization.BusinessAdminCommand.CreateSession(
                        adminSid,
                        client,
                        admin,
                        null,
                        adminGrant,
                        biz.now().plusSeconds(3600),
                    ),
                    admin,
                )

                val ungranted = biz.human(admin)
                val ordinaryRole = biz.ordinaryRole(admin)
                val ordinaryGrant = biz.grant(ungranted, ordinaryRole)
                biz.applied(ordinaryGrant, admin)
                biz.admitted(admin, client, ungranted)
                val ungrantedSid = biz.session(admin, client, ungranted, ordinaryGrant.assignmentId)
                FixtureTuple(admin, client, adminSid, ungranted, ungrantedSid)
            }
        return BoundaryFixture(
            systemAdminId = systemAdminId,
            businessAdminId = tuple.admin,
            ungrantedPrincipalId = tuple.ungranted,
            clientId = tuple.client,
            adminSessionId = tuple.adminSid,
            ungrantedSessionId = tuple.ungrantedSid,
            pageContextHex = "ab".repeat(32),
        )
    }

    private fun bootApp(withTestVerifier: Boolean): org.springframework.context.ConfigurableApplicationContext {
        val sources =
            if (withTestVerifier) {
                arrayOf<Class<*>>(DatapipelinesApplication::class.java, TestBusinessCallerPortConfig::class.java)
            } else {
                arrayOf<Class<*>>(DatapipelinesApplication::class.java)
            }
        val props =
            mapOf(
                "server.port" to "0",
                "management.server.port" to "0",
                "spring.datasource.url" to database.jdbcUrl,
                "spring.datasource.username" to MetadataLogins.RUNTIME,
                "spring.datasource.password" to database.password,
                "spring.flyway.enabled" to "false",
                "spring.flyway.url" to database.jdbcUrl,
                "spring.flyway.user" to MetadataLogins.MIGRATOR,
                "spring.flyway.password" to database.password,
                "datapipelines.metadata.migrator.username" to MetadataLogins.MIGRATOR,
                "datapipelines.metadata.migrator.password" to database.password,
                "datapipelines.metadata.runtime.username" to MetadataLogins.RUNTIME,
                "datapipelines.metadata.runtime.password" to database.password,
                "datapipelines.redis.host" to SharedE2e.redisHost,
                "datapipelines.redis.port" to SharedE2e.redisPort.toString(),
                "datapipelines.redis.password" to "",
                "datapipelines.jwt.secret" to SharedApp.jwtSecret,
                "datapipelines.db.encryption-key" to SharedApp.encryptionKey,
                "datapipelines.auth.local.enabled" to "true",
                "datapipelines.auth.base-url" to "http://localhost:8080",
                "datapipelines.scheduler.enabled" to "false",
                "datapipelines.business.enabled" to "true",
            )
        return SpringApplicationBuilder(*sources)
            .registerShutdownHook(false)
            .run(*props.map { (k, v) -> "--$k=$v" }.toTypedArray())
    }

    private data class FixtureTuple(
        val admin: UUID,
        val client: UUID,
        val adminSid: UUID,
        val ungranted: UUID,
        val ungrantedSid: UUID,
    )

    internal data class BoundaryFixture(
        val systemAdminId: UUID,
        val businessAdminId: UUID,
        val ungrantedPrincipalId: UUID,
        val clientId: UUID,
        val adminSessionId: UUID,
        val ungrantedSessionId: UUID,
        val pageContextHex: String,
    )

    internal object TestBusinessCallerPortHolder {
        @Volatile
        private var current: BoundaryFixture? = null

        fun reset(fixture: BoundaryFixture) {
            current = fixture
        }

        fun clear() {
            current = null
        }

        fun resolve(authorizationHeader: String?): BusinessBrowserCallerOutcome {
            val f = current ?: return BusinessBrowserCallerOutcome.Absent
            val digest = Digest32.fromHex(f.pageContextHex)
            return when (authorizationHeader) {
                "Bearer admin" -> {
                    BusinessBrowserCallerOutcome.Verified(
                        VerifiedBusinessBrowserCaller(
                            subjectPrincipalId = f.businessAdminId,
                            clientId = f.clientId,
                            audience = BusinessContractScenario.AUDIENCE,
                            sessionId = f.adminSessionId,
                            actorPrincipalId = null,
                            scope = BusinessScope.BUSINESS,
                            contextRevision = 1L,
                            sessionRevision = 1L,
                            pageContextDigest = digest,
                        ),
                    )
                }

                "Bearer ungranted" -> {
                    BusinessBrowserCallerOutcome.Verified(
                        VerifiedBusinessBrowserCaller(
                            subjectPrincipalId = f.ungrantedPrincipalId,
                            clientId = f.clientId,
                            audience = BusinessContractScenario.AUDIENCE,
                            sessionId = f.ungrantedSessionId,
                            actorPrincipalId = null,
                            scope = BusinessScope.BUSINESS,
                            contextRevision = 1L,
                            sessionRevision = 1L,
                            pageContextDigest = digest,
                        ),
                    )
                }

                "Bearer acting" -> {
                    BusinessBrowserCallerOutcome.Verified(
                        VerifiedBusinessBrowserCaller(
                            subjectPrincipalId = f.businessAdminId,
                            clientId = f.clientId,
                            audience = BusinessContractScenario.AUDIENCE,
                            sessionId = f.adminSessionId,
                            actorPrincipalId = UUID.randomUUID(),
                            scope = BusinessScope.BUSINESS,
                            contextRevision = 1L,
                            sessionRevision = 1L,
                            pageContextDigest = digest,
                        ),
                    )
                }

                else -> {
                    BusinessBrowserCallerOutcome.Absent
                }
            }
        }
    }

    @Configuration
    class TestBusinessCallerPortConfig {
        @Bean
        fun testBusinessBrowserCallerPort(): BusinessBrowserCallerPort =
            BusinessBrowserCallerPort { authorizationHeader, _, _, _, _ ->
                TestBusinessCallerPortHolder.resolve(authorizationHeader)
            }
    }
}
