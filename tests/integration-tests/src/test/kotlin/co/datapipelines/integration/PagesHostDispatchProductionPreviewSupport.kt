package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.PagesDeliveryService
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.auth.Permission
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesIngressCodec
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.web.config.RedisPagesExecutionAdmission
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Production [SessionLivePreviewAuthorizationPort] mixed-mode HTTP verification for
 * `#1354-r2.1` (two-peer original-session continuity across JSON & UI CSRF POSTs, 0-write pre-persistence
 * mint refusals, genuine subsequent `POST /login` + TOTP MFA sign-in, and full/fragment/asset readbacks
 * across expiry, draft-eligibility loss retaining `PAGE_PREVIEW`, MFA factor reset, and saved draft edit),
 * `#1354-r2.7` (preview selector & canonical `review_url`), and mixed-boot `normalAuthoringBindings`.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesHostDispatchProductionPreviewSupport {
    private const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE="
    private const val PLATFORM_HOST = "platform.pages1353.test"
    private const val PREVIEW_HOST = "preview.pages1353.test"
    private const val WS_NAME = "pages-mixed-ws"
    private val mapper = ObjectMapper()
    private val HANDOFF_INPUT_REGEX = Regex("""name="handoff"\s+value="([^"]+)"""")

    internal data class Env(
        val port: Int,
        val context: ApplicationContext,
        val dataSource: DataSource,
        val jdbc: JdbcOperations,
        val compilation: DesignCompilation,
        val deliveryService: PagesDeliveryService,
        val workspaceId: UUID,
        val siteId: UUID,
        val pageId: UUID,
        val bodyHash: String,
        val logoHash: String,
        val postgres: PostgreSQLContainer,
        val redis: GenericContainer<*>,
        val ingressFile: Path,
        val handoffPwFile: Path,
        val recoveryFile: Path,
        val installationId: UUID,
        val jdbcUrlOverride: String? = null,
    ) {
        val pgUrl: String get() = jdbcUrlOverride ?: postgres.jdbcUrl
        val pgUser: String get() = postgres.username
        val pgPass: String get() = postgres.password
        val redisHost: String get() = redis.host
        val redisPort: Int get() = redis.getMappedPort(6379)
        val fingerprint: String get() = deliveryService.currentFingerprint
    }

    fun verifyNormalMixedBindings(env: Env) {
        val policy = env.context.getBean(PolicyPort::class.java)
        val selection = env.context.getBean(ProtectedSelectionPort::class.java)
        val reconcile = env.context.getBean(ReconcileAuthority::class.java)
        val admission = env.context.getBean(RedisPagesExecutionAdmission::class.java)
        PagesAuthorityFixtures.assertPolicyRefuses(policy)
        PagesAuthorityFixtures.assertSelectionRefuses(selection)
        reconcile.decide(env.workspaceId) shouldBe ReconcileAuthority.Decision.UNAVAILABLE
        admission shouldNotBe null
    }

    /**
     * Full `#1354-r2.1` two-peer proof: Peer A (`env.port`) + freshly booted Peer B sharing PostgreSQL + Redis,
     * genuine `POST /login` + TOTP MFA sign-in (and real subsequent sign-in), both JSON & UI CSRF POSTs,
     * 0-write Redis/DB snapshots before/after refused mints, and full + fragment + `$scope/assets/{sha256}.png`
     * readbacks across logout, expiry, draft-eligibility loss retaining `PAGE_PREVIEW`, MFA reset, and draft edit.
     */
    @Suppress("LongMethod")
    fun verifyLiveSessionLogoutAndRevocation(env: Env) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("pv$tag")).toRealPath()
        val dbName = "dp_pv_$tag"
        val dbUrl = "jdbc:postgresql://${env.postgres.host}:${env.postgres.firstMappedPort}/$dbName"
        val wsId = UUID.randomUUID()
        val siteId = UUID.randomUUID()
        var peerA: ServletWebServerApplicationContext? = null
        var peerB: ServletWebServerApplicationContext? = null
        var witnessWriter: AutoCloseable? = null
        try {
            DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
                conn.createStatement().use { it.execute("""CREATE DATABASE "$dbName"""") }
            }
            val witnessDir = Files.createDirectories(tempDir.resolve("w"))
            val custodyDir = Files.createDirectories(tempDir.resolve("c"))
            val enrollFile = custodyDir.resolve("enrollment.json")
            val fleetFile = tempDir.resolve("fleet.json")
            val ingressFile = tempDir.resolve("pages-ingress.json")
            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(fleetFile, fleetBytes)
            val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes)
            val sysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(env.postgres)
            val tuple =
                BindingTuple(
                    env.installationId,
                    wsId,
                    UUID.randomUUID(),
                    PhysicalTarget(WitnessLocation.Postgres(env.postgres.host, env.postgres.firstMappedPort, dbName, "public"), sysId),
                )
            val (witnessTargetJson, writer) =
                PagesHostDispatchBudgetSeeding.provisionEnrolledWitness(env.installationId, witnessDir, enrollFile, tuple)
            witnessWriter = writer
            val cfg =
                PagesIngressCodec.create(
                    installationId = env.installationId,
                    generation = 1L,
                    platformOrigin = NormalizedOrigin.parse("https://$PLATFORM_HOST"),
                    previewOrigin = NormalizedOrigin.parse("https://$PREVIEW_HOST"),
                    customerOrigins = listOf(CustomerOriginEntry(wsId, siteId, NormalizedOrigin.parse("https://site.pages1353.test"))),
                    listeners =
                        listOf(
                            IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                            IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                        ),
                )
            Files.write(ingressFile, PagesIngressCodec.encode(cfg))
            val enrolledProps =
                mapOf<String, Any>(
                    "DATAPIPELINES_PAGES_INSTALLATION_ID" to env.installationId.toString(),
                    "DATAPIPELINES_PAGES_WITNESS_TARGET" to witnessTargetJson,
                    "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toAbsolutePath().toString(),
                    "datapipelines.pages.installation-id" to env.installationId.toString(),
                    "datapipelines.pages.witness-target" to witnessTargetJson,
                    "datapipelines.pages.enrollment-file" to enrollFile.toAbsolutePath().toString(),
                    "DP_PAGES_ADMISSION_MODE" to "enrolled",
                    "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toAbsolutePath().toString(),
                    "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
                )
            peerA =
                PagesTwoPeerHelpers.bootMixedPeer(
                    postgres = env.postgres,
                    redis = env.redis,
                    ingressFile = ingressFile,
                    handoffPwFile = env.handoffPwFile,
                    recoveryFile = env.recoveryFile,
                    platformHost = PLATFORM_HOST,
                    previewHost = PREVIEW_HOST,
                    jwtSecret = JWT_SECRET,
                    extraProperties = enrolledProps,
                    jdbcUrl = dbUrl,
                )
            peerB =
                PagesTwoPeerHelpers.bootMixedPeer(
                    postgres = env.postgres,
                    redis = env.redis,
                    ingressFile = ingressFile,
                    handoffPwFile = env.handoffPwFile,
                    recoveryFile = env.recoveryFile,
                    platformHost = PLATFORM_HOST,
                    previewHost = PREVIEW_HOST,
                    jwtSecret = JWT_SECRET,
                    extraProperties = enrolledProps,
                    jdbcUrl = dbUrl,
                )
            val peerAPort = requireNotNull(peerA.webServer).port
            val peerBPort = requireNotNull(peerB.webServer).port
            val peerAJdbc = peerA.getBean(JdbcOperations::class.java)
            val peerADataSource = peerA.getBean(DataSource::class.java)
            val peerACompilation = peerA.getBean(DesignCompilation::class.java)
            val peerADelivery = peerA.getBean(PagesDeliveryService::class.java)
            val peerADesignWriter = peerA.getBean(co.datapipelines.application.pages.DesignWriter::class.java)
            val peerBFp = peerB.getBean(PagesDeliveryService::class.java).currentFingerprint
            // Join wsId on the enrolled witness before inserting operational rows so continuity is READY.
            peerAJdbc.update(
                "INSERT INTO workspaces (id, name, display_name, is_personal, is_deleted, deactivated_at) " +
                    "VALUES (?, ?, 'Pages Mixed WS', false, false, NULL) ON CONFLICT DO NOTHING",
                wsId,
                WS_NAME,
            )
            peerADesignWriter.site(wsId, {}) { 1L }
            val seeded =
                PagesHostDispatchTestSupport.seedMixedSiteFixture(
                    dataSource = peerADataSource,
                    jdbc = peerAJdbc,
                    designCompilation = peerACompilation,
                    workspaceId = wsId,
                    siteId = siteId,
                    customerHost = "site.pages1353.test",
                )
            val enrolledEnv =
                Env(
                    port = peerAPort,
                    context = peerA,
                    dataSource = peerADataSource,
                    jdbc = peerAJdbc,
                    compilation = peerACompilation,
                    deliveryService = peerADelivery,
                    workspaceId = wsId,
                    siteId = siteId,
                    pageId = seeded.pageId,
                    bodyHash = seeded.bodyHash,
                    logoHash = seeded.logoHash,
                    postgres = env.postgres,
                    redis = env.redis,
                    ingressFile = ingressFile,
                    handoffPwFile = env.handoffPwFile,
                    recoveryFile = env.recoveryFile,
                    installationId = env.installationId,
                    jdbcUrlOverride = dbUrl,
                )
            val local =
                PagesTwoPeerHelpers.seedAndSignInLocalUser(
                    port = enrolledEnv.port,
                    host = PLATFORM_HOST,
                    jdbc = enrolledEnv.jdbc,
                    pgUrl = enrolledEnv.pgUrl,
                    pgUser = enrolledEnv.pgUser,
                    pgPass = enrolledEnv.pgPass,
                    workspaceId = enrolledEnv.workspaceId,
                    role = "author",
                )
            verifyZeroWritePrePersistenceRefusals(enrolledEnv, local)
            val sess2 = verifyTwoPeerLogoutAndRealSubsequentSignIn(enrolledEnv, peerBPort, peerBFp, local)
            verifyTwoPeerPostExchangeInvalidations(enrolledEnv, peerBPort, peerBFp, local, sess2)
        } finally {
            runCatching { peerA?.close() }
            runCatching { peerB?.close() }
            runCatching { witnessWriter?.close() }
            runCatching {
                DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
                    conn.createStatement().use { it.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""") }
                }
            }
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private fun verifyZeroWritePrePersistenceRefusals(
        env: Env,
        local: SignedInLocalUser,
    ) {
        val staleHash = "0".repeat(64)
        val expiredJwt = issueShortLivedJwt(env.jdbc, local.userId, local.email, ttlSec = -60L)
        assertZeroWritesOnRefusedMint(env) {
            mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", null).status shouldBe 401
            postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", null).status shouldBe 401
        }
        assertZeroWritesOnRefusedMint(env) {
            val tampered = local.sessionJwt.dropLast(2) + "xx"
            mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", tampered).status shouldBe 401
            postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", tampered).status shouldBe 401
        }
        assertZeroWritesOnRefusedMint(env) {
            mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", expiredJwt).status shouldBe 401
            postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", expiredJwt).status shouldBe 401
        }
        assertZeroWritesOnRefusedMint(env) {
            mintJsonPreview(env.port, env.workspaceId, env.pageId, staleHash, "published", local.sessionJwt).status shouldBe 409
            postUiPreviewForm(env.port, env.workspaceId, env.pageId, staleHash, "published", local.sessionJwt).status shouldBe 409
        }
    }

    @Suppress("LongMethod")
    private fun verifyTwoPeerLogoutAndRealSubsequentSignIn(
        env: Env,
        peerBPort: Int,
        peerBFp: String,
        local: SignedInLocalUser,
    ): String {
        val scope = "/preview/${env.pageId}/${env.bodyHash}"
        val sess1 = local.sessionJwt

        // Mint on Peer A via BOTH JSON POST and UI CSRF POST.
        val jsonMinted = mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess1)
        jsonMinted.status shouldBe 200
        val token1 = extractJsonToken(jsonMinted.body)
        val unusedJson = extractJsonToken(mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess1).body)

        val uiGet = getPreviewForm(env.port, env.workspaceId, env.pageId, sess1)
        uiGet.status shouldBe 200
        uiGet.body shouldContain """name="expected_hash""""
        val uiPost = postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess1)
        uiPost.status shouldBe 200
        val unusedUiToken = extractHtmlHandoff(uiPost.body)

        // Exchange on Peer B -> full, fragment, and scoped logo asset succeed (200) on BOTH Peer A and Peer B.
        val cookie1 = exchangeToCookie(peerBPort, token1)
        assertAllPreviewSurfaces(env.port, scope, "intro", env.fingerprint, env.logoHash, cookie1, expectedStatus = 200)
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, cookie1, expectedStatus = 200)

        // Real POST /logout on Peer A invalidates sess1 across mint (0 Redis writes), unused exchange, and active cookie on both peers.
        val logoutResp = postLogout(env.port, sess1)
        (logoutResp.status in listOf(200, 302, 303)) shouldBe true
        val logoutCount =
            env.jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE user_id = ? AND key_id IS NULL AND event = 'auth.logout'",
                Long::class.java,
                local.userId,
            ) ?: 0L
        (logoutCount >= 1L) shouldBe true

        assertSessionInvalidatedTwoPeers(env, peerBPort, peerBFp, scope, cookie1, unusedJson, unusedUiToken, sess1)

        // Real subsequent sign-in (`POST /login` + real TOTP MFA challenge in a strictly later whole second; zero SQL audit inserts).
        val loginsBefore =
            env.jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE user_id = ? AND event = 'auth.login.success'",
                Long::class.java,
                local.userId,
            ) ?: 0L
        Thread.sleep(1_150L)
        val sess2 =
            PagesTwoPeerHelpers.signInLocalWithMfa(
                port = env.port,
                host = PLATFORM_HOST,
                email = local.email,
                password = local.password,
                secret = local.totpSecret,
                pgUrl = env.pgUrl,
                pgUser = env.pgUser,
                pgPass = env.pgPass,
            )
        val loginsAfter =
            env.jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE user_id = ? AND event = 'auth.login.success'",
                Long::class.java,
                local.userId,
            ) ?: 0L
        (loginsAfter > loginsBefore) shouldBe true

        // Earlier session, its unused handoffs, and its active preview cookie remain dead on BOTH peers!
        assertSessionInvalidatedTwoPeers(env, peerBPort, peerBFp, scope, cookie1, unusedJson, unusedUiToken, sess1)

        // Fresh post-logout session succeeds across BOTH JSON & UI CSRF mints on Peer A and full/fragment/asset on BOTH peers!
        val json2 = mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess2)
        json2.status shouldBe 200
        val cookie2 = exchangeToCookie(peerBPort, extractJsonToken(json2.body))
        assertAllPreviewSurfaces(env.port, scope, "intro", env.fingerprint, env.logoHash, cookie2, expectedStatus = 200)
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, cookie2, expectedStatus = 200)

        val ui2 = postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess2)
        ui2.status shouldBe 200
        val uiCookie2 = exchangeToCookie(peerBPort, extractHtmlHandoff(ui2.body))
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, uiCookie2, expectedStatus = 200)
        return sess2
    }

    private fun verifyTwoPeerPostExchangeInvalidations(
        env: Env,
        peerBPort: Int,
        peerBFp: String,
        local: SignedInLocalUser,
        sess2: String,
    ) {
        val scope = "/preview/${env.pageId}/${env.bodyHash}"
        verifySessionExpiryPostExchange(env, peerBPort, peerBFp, local, scope)
        verifyDraftEligibilityLossRetainingPreview(env, peerBPort, peerBFp, local.userId, sess2)
        verifyMfaResetAndDraftEditInvalidation(env, peerBPort, peerBFp, local.userId, scope, sess2)
    }

    private fun verifySessionExpiryPostExchange(
        env: Env,
        peerBPort: Int,
        peerBFp: String,
        local: SignedInLocalUser,
        scope: String,
    ) {
        // Short-TTL dp_session (3s): exchange one handoff before expiry -> 200 positive control on Peer B across all 3 surfaces;
        // after expiry, both unused handoff exchange and active preview cookie return 404 (0 private bytes) across all 3 surfaces.
        val shortJwt = issueShortLivedJwt(env.jdbc, local.userId, local.email, ttlSec = 3L)
        val tokA = extractJsonToken(mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", shortJwt).body)
        val uiMint = postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", shortJwt)
        uiMint.status shouldBe 200
        val unusedTokB = extractHtmlHandoff(uiMint.body)
        val shortCookie = exchangeToCookie(peerBPort, tokA)
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, shortCookie, expectedStatus = 200)

        Thread.sleep(3_600L)
        val exExpired = exchangeHandoff(peerBPort, unusedTokB)
        exExpired.status shouldBe 404
        exExpired.header("set-cookie") shouldBe null
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, shortCookie, expectedStatus = 404)
        assertZeroWritesOnRefusedMint(env) {
            mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", shortJwt).status shouldBe 401
            postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", shortJwt).status shouldBe 401
        }
    }

    private fun verifyDraftEligibilityLossRetainingPreview(
        env: Env,
        peerBPort: Int,
        peerBFp: String,
        actorId: UUID,
        sess2: String,
    ) {
        val draftBody =
            """{"name":"DraftElig1354","site":"community","route":"/draft-elig-1354","title":"DraftElig",""" +
                """"metadata":{"description":"D","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"DraftSecretMarker"}}]},""" +
                """"parameters":{},"bindings":{}}"""
        val (draftPageId, draftHash) = insertPageVersion(env, actorId, "DraftElig1354", draftBody, "DRAFT")
        val draftScope = "/preview/$draftPageId/$draftHash"
        val draftTok = extractJsonToken(mintJsonPreview(env.port, env.workspaceId, draftPageId, draftHash, "published", sess2).body)
        val draftCookie = exchangeToCookie(peerBPort, draftTok)
        assertAllPreviewSurfaces(peerBPort, draftScope, "h1", peerBFp, env.logoHash, draftCookie, expectedStatus = 200)

        // Retain PAGE_PREVIEW while withdrawing PAGE_EDIT (DRAFT eligibility loss) on both peers (same JVM resolver).
        PagesTwoPeerHelpers.withWorkspacePermissionOverride(
            workspaceId = env.workspaceId,
            override = { prev, ws, role, superAdmin, perm ->
                if (perm == Permission.PAGE_EDIT) false else prev.holds(ws, role, superAdmin, perm)
            },
        ) {
            // Active DRAFT preview cookie loses access across full, fragment, and asset on Peer B (404, 0 private bytes).
            assertAllPreviewSurfaces(
                peerBPort,
                draftScope,
                "h1",
                peerBFp,
                env.logoHash,
                draftCookie,
                expectedStatus = 404,
                forbiddenMarker = "DraftSecretMarker",
            )
            // Fresh DRAFT mint refuses (404) with 0 Redis writes on both JSON and UI CSRF, while RELEASED page still mints 200!
            assertZeroWritesOnRefusedMint(env) {
                mintJsonPreview(env.port, env.workspaceId, draftPageId, draftHash, "published", sess2).status shouldBe 404
                postUiPreviewForm(env.port, env.workspaceId, draftPageId, draftHash, "published", sess2).status shouldBe 404
            }
            mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess2).status shouldBe 200
        }
    }

    private fun verifyMfaResetAndDraftEditInvalidation(
        env: Env,
        peerBPort: Int,
        peerBFp: String,
        actorId: UUID,
        scope: String,
        sess2: String,
    ) {
        val tok = extractJsonToken(mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess2).body)
        val cookie2 = exchangeToCookie(peerBPort, tok)
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, cookie2, expectedStatus = 200)

        // (iii) MFA factor reset invalidates existing cookie on Peer B across full/fragment/asset
        // and refuses JSON/UI mint with 0 Redis writes.
        env.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", actorId)
        try {
            assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, cookie2, expectedStatus = 404)
            assertZeroWritesOnRefusedMint(env) {
                mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess2).status shouldBe 401
                postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess2).status shouldBe 401
            }
        } finally {
            env.jdbc.update("UPDATE member_authenticators SET epoch = 1 WHERE member_id = ?", actorId)
        }

        // (iv) Saved draft edit via real HTTP PUT advancing body_hash immediately invalidates old preview cookie across all 3 surfaces.
        val draftV1Body =
            """{"name":"DraftEdit1354","site":"community","route":"/drift-edit-1354","title":"V1",""" +
                """"metadata":{"description":"D","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"DriftV1Secret"}}]},"parameters":{},"bindings":{}}"""
        val (draftPageId, draftHashV1) = insertPageVersion(env, actorId, "DraftEdit1354", draftV1Body, "DRAFT")
        val draftScope = "/preview/$draftPageId/$draftHashV1"
        val draftCookie =
            exchangeToCookie(
                peerBPort,
                extractJsonToken(mintJsonPreview(env.port, env.workspaceId, draftPageId, draftHashV1, "published", sess2).body),
            )
        assertAllPreviewSurfaces(peerBPort, draftScope, "h1", peerBFp, env.logoHash, draftCookie, expectedStatus = 200)

        val updatedBody = draftV1Body.replace("DriftV1Secret", "DriftV2Updated")
        val putResp =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "PUT",
                target = "/api/system/v1/workspaces/${env.workspaceId}/pages/$draftPageId",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = """{"expected_hash":"$draftHashV1","body":$updatedBody}""",
                extraHeaders = sessionHeaders(sess2),
            )
        putResp.status shouldBe 200
        assertAllPreviewSurfaces(
            peerBPort,
            draftScope,
            "h1",
            peerBFp,
            env.logoHash,
            draftCookie,
            expectedStatus = 404,
            forbiddenMarker = "DriftV1Secret",
        )
    }

    @Suppress("LongMethod")
    fun verifyPreviewSelectorAndCanonicalReviewUrl(env: Env) {
        val actorId = UUID.randomUUID()
        val email = "selector-author-${actorId.toString().take(8)}@pages1354.test"
        seedAuthorWithMfa(env, actorId, email)
        val jwt = issueShortLivedJwt(env.jdbc, actorId, email, ttlSec = 600L)

        val pageId = UUID.randomUUID()
        val bodyBase =
            """{"name":"SelectorPage1354","site":"community","route":"/sel-1354","title":"Title",""" +
                """"metadata":{"description":"Sel","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"VER_MARKER"}}]},"parameters":{},"bindings":{}}"""
        val (c1, h1) = compileCanonical(env, pageId, bodyBase.replace("VER_MARKER", "SEL_V1_HISTORICAL"))
        val (c2, h2) = compileCanonical(env, pageId, bodyBase.replace("VER_MARKER", "SEL_V2_CURRENT"))
        val (c3, h3) = compileCanonical(env, pageId, bodyBase.replace("VER_MARKER", "SEL_V3_DRAFT"))
        val (c4, h4) = compileCanonical(env, pageId, bodyBase.replace("VER_MARKER", "SEL_V4_DISCARDED"))
        env.jdbc.update(
            "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) " +
                "VALUES (?, ?, 'SelectorPage1354', NULL, 4, 5)",
            pageId,
            env.workspaceId,
        )
        insertVersionRow(env, pageId, 1, "RELEASED", c1, h1, actorId)
        insertVersionRow(env, pageId, 2, "RELEASED", c2, h2, actorId)
        insertVersionRow(env, pageId, 3, "DRAFT", c3, h3, actorId)
        insertVersionRow(env, pageId, 4, "DISCARDED", c4, h4, actorId)
        env.jdbc.update("UPDATE pages SET current_version = 2 WHERE workspace_id = ? AND id = ?", env.workspaceId, pageId)

        // 1. Canonical review_url round-trips for draft (v3 omitted & explicit), current (v2), and historical (v1):
        //    JSON mint -> exact review_url -> GET review_url (0 Redis handoffs on GET, exact form action & hidden inputs) ->
        //    submit UI CSRF POST -> exchange -> live preview renders exact version marker!
        val cases =
            listOf(
                Triple(null as Int?, 3 to h3, "SEL_V3_DRAFT"),
                Triple(3 as Int?, 3 to h3, "SEL_V3_DRAFT"),
                Triple(2 as Int?, 2 to h2, "SEL_V2_CURRENT"),
                Triple(1 as Int?, 1 to h1, "SEL_V1_HISTORICAL"),
            )
        for ((reqVer, verHash, marker) in cases) {
            val (expectedVer, expectedHash) = verHash
            val jsonBody =
                if (reqVer == null) {
                    """{"expected_hash":"$expectedHash","records":"published"}"""
                } else {
                    """{"version":$reqVer,"expected_hash":"$expectedHash","records":"published"}"""
                }
            val jsonMint =
                PagesHostDispatchTestSupport.rawHttp(
                    port = env.port,
                    method = "POST",
                    target = "/api/system/v1/workspaces/${env.workspaceId}/pages/$pageId/preview",
                    host = PLATFORM_HOST,
                    contentType = "application/json",
                    body = jsonBody,
                    extraHeaders = sessionHeaders(jwt),
                )
            jsonMint.status shouldBe 200
            val reviewUrl =
                mapper
                    .readTree(jsonMint.body)
                    .path("data")
                    .path("review_url")
                    .asText()
            reviewUrl shouldBe "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=$expectedVer"

            // GET review_url must NOT mint any Redis handoff!
            val redisBeforeGet = PagesTwoPeerHelpers.countRedisKeys(env.redisHost, env.redisPort)
            val getReview =
                PagesHostDispatchTestSupport.rawHttp(
                    port = env.port,
                    method = "GET",
                    target = reviewUrl,
                    host = PLATFORM_HOST,
                    extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
                )
            getReview.status shouldBe 200
            PagesTwoPeerHelpers.countRedisKeys(env.redisHost, env.redisPort) shouldBe redisBeforeGet
            getReview.body shouldContain "data-pages-preview-form"
            getReview.body shouldContain """action="/pages-admin/${env.workspaceId}/pages/$pageId/preview""""
            getReview.body shouldContain """name="version" value="$expectedVer""""
            getReview.body shouldContain """name="expected_hash" value="$expectedHash""""

            // Submit the rendered UI CSRF form -> exchange shell -> live preview renders exact version marker!
            val uiPost = postUiPreviewForm(env.port, env.workspaceId, pageId, expectedHash, "published", jwt, version = expectedVer)
            uiPost.status shouldBe 200
            uiPost.body shouldContain "/preview/exchange"
            val cookie = exchangeToCookie(env.port, extractHtmlHandoff(uiPost.body))
            val doc = getPreview(env.port, "/preview/$pageId/$expectedHash", cookie)
            doc.status shouldBe 200
            doc.body shouldContain marker
        }

        // 2. Blank hash (400) & stale hash (409) on BOTH JSON POST and UI CSRF POST with 0 Redis handoffs!
        assertZeroWritesOnRefusedMint(env) {
            val blankJson = mintJsonPreview(env.port, env.workspaceId, pageId, "", "published", jwt, version = 3)
            blankJson.status shouldBe 400
            blankJson.body shouldContain PagesErrorCodes.PAGE_INVALID_REQUEST
            val blankUi = postUiPreviewForm(env.port, env.workspaceId, pageId, "", "published", jwt, version = 3)
            blankUi.status shouldBe 400
            blankUi.body shouldContain PagesErrorCodes.PAGE_INVALID_REQUEST
            val staleJson = mintJsonPreview(env.port, env.workspaceId, pageId, h2, "published", jwt, version = 3)
            staleJson.status shouldBe 409
            staleJson.body shouldContain PagesErrorCodes.PAGE_CONFLICT
            val staleUi = postUiPreviewForm(env.port, env.workspaceId, pageId, h2, "published", jwt, version = 3)
            staleUi.status shouldBe 409
            staleUi.body shouldContain PagesErrorCodes.PAGE_CONFLICT
        }

        // 3. DISCARDED v4 -> opaque 404 across GET, JSON POST, and UI CSRF POST with 0 preview form & 0 handoffs!
        assertZeroWritesOnRefusedMint(env) {
            val getDisc =
                PagesHostDispatchTestSupport.rawHttp(
                    env.port,
                    "GET",
                    "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=4",
                    PLATFORM_HOST,
                    extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
                )
            getDisc.status shouldBe 404
            getDisc.body shouldNotContain "data-pages-preview-form"
            getDisc.body shouldNotContain """name="expected_hash""""
            mintJsonPreview(env.port, env.workspaceId, pageId, h4, "published", jwt, version = 4).status shouldBe 404
            val uiDisc = postUiPreviewForm(env.port, env.workspaceId, pageId, h4, "published", jwt, version = 4)
            uiDisc.status shouldBe 404
            uiDisc.body shouldNotContain "data-pages-preview-form"
            uiDisc.body shouldNotContain "data-preview-exchange-form"
        }

        // 4. Caller with PAGE_PREVIEW but without PAGE_EDIT (canReadDrafts=false):
        //    omitted version selects current v2 (200), while explicit DRAFT v3 refuses opaque 404 on GET & BOTH POSTs!
        PagesTwoPeerHelpers.withWorkspacePermissionOverride(
            env.workspaceId,
            { prev, ws, role, superAdmin, perm ->
                if (perm == Permission.PAGE_EDIT) false else prev.holds(ws, role, superAdmin, perm)
            },
        ) {
            val getOmitted =
                PagesHostDispatchTestSupport.rawHttp(
                    env.port,
                    "GET",
                    "/pages-admin/${env.workspaceId}/pages/$pageId/preview",
                    PLATFORM_HOST,
                    extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
                )
            getOmitted.status shouldBe 200
            getOmitted.body shouldContain """name="version" value="2""""
            getOmitted.body shouldContain """name="expected_hash" value="$h2""""

            assertZeroWritesOnRefusedMint(env) {
                val getDraft =
                    PagesHostDispatchTestSupport.rawHttp(
                        env.port,
                        "GET",
                        "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=3",
                        PLATFORM_HOST,
                        extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
                    )
                getDraft.status shouldBe 404
                getDraft.body shouldNotContain "data-pages-preview-form"
                getDraft.body shouldNotContain """name="expected_hash""""
                mintJsonPreview(env.port, env.workspaceId, pageId, h3, "published", jwt, version = 3).status shouldBe 404
                val uiDraft = postUiPreviewForm(env.port, env.workspaceId, pageId, h3, "published", jwt, version = 3)
                uiDraft.status shouldBe 404
                uiDraft.body shouldNotContain "data-pages-preview-form"
                uiDraft.body shouldNotContain "data-preview-exchange-form"
            }
        }

        // 5. Promoter-invisible page: stock promoter gets 403 (role floor), and a lensed promoter holding PAGE_PREVIEW
        //    gets opaque 404 across GET, JSON POST, & UI CSRF POST with 0 preview form & 0 handoffs!
        val promoId = UUID.randomUUID()
        val promoEmail = "selector-promo-${promoId.toString().take(8)}@pages1354.test"
        env.jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = promoId,
                    email = promoEmail,
                    displayName = "Preview Promoter",
                    provider = "local",
                    providerSubject = promoEmail,
                    isActive = true,
                    isAdmin = false,
                )
            },
        )
        env.jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'promoter')", env.workspaceId, promoId)
        E2eSession.seedAuthenticator(env.pgUrl, env.pgUser, env.pgPass, promoId.toString(), epoch = 1)
        val promoJwt = issueShortLivedJwt(env.jdbc, promoId, promoEmail, ttlSec = 600L)
        assertZeroWritesOnRefusedMint(env) {
            val stockPromoGet =
                PagesHostDispatchTestSupport.rawHttp(
                    env.port,
                    "GET",
                    "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=2",
                    PLATFORM_HOST,
                    extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$promoJwt"),
                )
            stockPromoGet.status shouldBe 403
            stockPromoGet.body shouldNotContain "data-pages-preview-form"
            mintJsonPreview(env.port, env.workspaceId, pageId, h2, "published", promoJwt, version = 2).status shouldBe 403
            postUiPreviewForm(env.port, env.workspaceId, pageId, h2, "published", promoJwt, version = 2).status shouldBe 403
        }
        PagesTwoPeerHelpers.withWorkspacePermissionOverride(
            env.workspaceId,
            { prev, ws, role, superAdmin, perm ->
                if (role == co.datapipelines.auth.WorkspaceRole.PROMOTER && perm == Permission.PAGE_PREVIEW) {
                    true
                } else {
                    prev.holds(ws, role, superAdmin, perm)
                }
            },
        ) {
            assertZeroWritesOnRefusedMint(env) {
                val promoGet =
                    PagesHostDispatchTestSupport.rawHttp(
                        env.port,
                        "GET",
                        "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=2",
                        PLATFORM_HOST,
                        extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$promoJwt"),
                    )
                promoGet.status shouldBe 404
                promoGet.body shouldNotContain "data-pages-preview-form"
                promoGet.body shouldNotContain """name="expected_hash""""
                mintJsonPreview(env.port, env.workspaceId, pageId, h2, "published", promoJwt, version = 2).status shouldBe 404
                val promoUi = postUiPreviewForm(env.port, env.workspaceId, pageId, h2, "published", promoJwt, version = 2)
                promoUi.status shouldBe 404
                promoUi.body shouldNotContain "data-pages-preview-form"
                promoUi.body shouldNotContain "data-preview-exchange-form"
            }
        }

        // 6. Authoring OFF (`datapipelines.deployment.authoring-enabled=false`) enrolled mixed peer:
        //    booted on released-only designs (AuthoringStartupCheck intact), post-start draft seeded ->
        //    omitted selects v2 (200), explicit DRAFT v3 -> 403 page.authoring_disabled (0 forms, 0 handoffs),
        //    and records=working on released v2 stays 200 rendering the working record marker (B:235)!
        verifyAuthoringDisabledPreviewPeer(env)
    }

    @Suppress("LongMethod")
    private fun verifyAuthoringDisabledPreviewPeer(env: Env) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("ao$tag")).toRealPath()
        val dbName = "dp_ao_$tag"
        val dbUrl = "jdbc:postgresql://${env.postgres.host}:${env.postgres.firstMappedPort}/$dbName"
        val schema = "cs_ao_$tag"
        val migRole = "dp_mig_ao_$tag"
        val rdrRole = "dp_rdr_ao_$tag"
        val wtrRole = "dp_wtr_ao_$tag"
        val wsId = UUID.randomUUID()
        val siteId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        var peer: ServletWebServerApplicationContext? = null
        var witnessWriter: AutoCloseable? = null
        try {
            DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
                conn.createStatement().use { it.execute("""CREATE DATABASE "$dbName"""") }
            }
            val distDir = Path.of(requireNotNull(System.getProperty("dp.pagesStore.distDir")))
            val rawSql = Files.readString(distDir.resolve("share/content-store/v1/install.sql"), Charsets.UTF_8)
            PagesHostDispatchBudgetSeeding.provisionContentStoreSchema(
                env.postgres,
                dbName,
                dbUrl,
                rawSql,
                schema,
                migRole,
                rdrRole,
                wtrRole,
                wsId,
                bindingId,
            )
            val witnessDir = Files.createDirectories(tempDir.resolve("w"))
            val custodyDir = Files.createDirectories(tempDir.resolve("c"))
            val enrollFile = custodyDir.resolve("enrollment.json")
            val fleetFile = tempDir.resolve("fleet.json")
            val ingressFile = tempDir.resolve("pages-ingress.json")
            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(fleetFile, fleetBytes)
            val fleetSha = PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes)
            val sysId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(env.postgres)
            val tuple =
                BindingTuple(
                    env.installationId,
                    wsId,
                    bindingId,
                    PhysicalTarget(WitnessLocation.Postgres(env.postgres.host, env.postgres.firstMappedPort, dbName, schema), sysId),
                )
            val (witnessTargetJson, writer) =
                PagesHostDispatchBudgetSeeding.provisionEnrolledWitness(env.installationId, witnessDir, enrollFile, tuple)
            witnessWriter = writer
            val cfg =
                PagesIngressCodec.create(
                    installationId = env.installationId,
                    generation = 1L,
                    platformOrigin = NormalizedOrigin.parse("https://$PLATFORM_HOST"),
                    previewOrigin = NormalizedOrigin.parse("https://$PREVIEW_HOST"),
                    customerOrigins = listOf(CustomerOriginEntry(wsId, siteId, NormalizedOrigin.parse("https://ao.pages1353.test"))),
                    listeners =
                        listOf(
                            IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                            IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                        ),
                )
            Files.write(ingressFile, PagesIngressCodec.encode(cfg))
            PagesTwoSitePreviewSupport.activeLogins.set(
                mapOf(
                    "r1" to co.datapipelines.pages.StoreLogin(rdrRole, "p".toCharArray()),
                    "w1" to co.datapipelines.pages.StoreLogin(wtrRole, "p".toCharArray()),
                ),
            )
            // Boot with datapipelines.deployment.authoring-enabled=false (AuthoringStartupCheck intact on empty/released-only DB!)
            peer =
                PagesTwoPeerHelpers.bootMixedPeer(
                    postgres = env.postgres,
                    redis = env.redis,
                    ingressFile = ingressFile,
                    handoffPwFile = env.handoffPwFile,
                    recoveryFile = env.recoveryFile,
                    platformHost = PLATFORM_HOST,
                    previewHost = PREVIEW_HOST,
                    jwtSecret = JWT_SECRET,
                    extraProperties =
                        mapOf(
                            "DATAPIPELINES_DEPLOYMENT_AUTHORING_ENABLED" to "false",
                            "datapipelines.deployment.authoring-enabled" to "false",
                            "DATAPIPELINES_PAGES_INSTALLATION_ID" to env.installationId.toString(),
                            "DATAPIPELINES_PAGES_WITNESS_TARGET" to witnessTargetJson,
                            "DATAPIPELINES_PAGES_ENROLLMENT_FILE" to enrollFile.toAbsolutePath().toString(),
                            "datapipelines.pages.installation-id" to env.installationId.toString(),
                            "datapipelines.pages.witness-target" to witnessTargetJson,
                            "datapipelines.pages.enrollment-file" to enrollFile.toAbsolutePath().toString(),
                            "DP_PAGES_ADMISSION_MODE" to "enrolled",
                            "DP_PAGES_FLEET_CAPABILITIES_FILE" to fleetFile.toAbsolutePath().toString(),
                            "DP_PAGES_FLEET_CAPABILITIES_SHA256" to fleetSha,
                        ),
                    extraSources = listOf(PagesTwoSitePreviewSupport.TwoSiteCredentialsOnlyConfig::class.java),
                    jdbcUrl = dbUrl,
                )
            peer.getBean(co.datapipelines.pipeline.AuthoringGuard::class.java).developmentPosture shouldBe false
            val port = requireNotNull(peer.webServer).port
            val jdbc = peer.getBean(JdbcOperations::class.java)
            val ds = peer.getBean(DataSource::class.java)
            val comp = peer.getBean(DesignCompilation::class.java)
            val dw = peer.getBean(co.datapipelines.application.pages.DesignWriter::class.java)
            val stores = requireNotNull(peer.getBean(co.datapipelines.application.pages.DesignCompatibility::class.java).contentStores)
            val editorial = requireNotNull(peer.getBean(co.datapipelines.application.pages.EditorialRecordService::class.java))
            PagesHostDispatchBudgetSeeding.seedWorkspaceSiteAndStore(
                jdbc,
                dw,
                stores,
                PagesCapabilities.verifyBuild(fleetBytes),
                wsId,
                siteId,
                bindingId,
                env.postgres,
                dbName,
                schema,
                "ao.pages1353.test",
            )
            jdbc.update("UPDATE workspaces SET name = ? WHERE id = ?", WS_NAME, wsId)
            jdbc.update("UPDATE sites SET name = 'community' WHERE id = ?", siteId)

            val actorId = UUID.randomUUID()
            val email = "ao-author-${actorId.toString().take(8)}@pages1354.test"
            jdbc.execute(
                ConnectionCallback { conn ->
                    SharedE2e.insertHumanUser(
                        connection = conn,
                        id = actorId,
                        email = email,
                        displayName = "AO Author",
                        provider = "local",
                        providerSubject = email,
                        isActive = true,
                        isAdmin = false,
                    )
                },
            )
            jdbc.update("INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')", wsId, actorId)
            E2eSession.seedAuthenticator(dbUrl, env.pgUser, env.pgPass, actorId.toString(), epoch = 1)
            val jwt = issueShortLivedJwt(jdbc, actorId, email, ttlSec = 600L)

            // Seed shape, grant, active editor-shape mapping, and distinct published vs working record!
            val shapeId = UUID.randomUUID()
            val shapeJson =
                """{"fields":[{"id":"title","label":"Title","nullable":false,"type":"STRING"}],""" +
                    """"name":"AoFaq","projections":{"editor":["title"],"public":["title"]}}"""
            val cShape =
                ds.connection.use { conn ->
                    comp.compile(
                        conn,
                        DesignAddress(wsId, DesignKind.SHAPE, shapeId),
                        DesignOperation.VALIDATE,
                        BodyOrigin.SUBMITTED,
                        shapeJson.toByteArray(),
                    )
                } as CompileResult.Compiled
            jdbc.update(
                "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, 'AoFaq', NULL, 1, 2)",
                shapeId,
                wsId,
            )
            jdbc.update(
                "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, " +
                    "body_hash, pins_json, requirements_json, created_by, released_at, released_by) " +
                    "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
                wsId,
                shapeId,
                cShape.design.canonical.toString(StandardCharsets.UTF_8),
                cShape.design.digest,
                actorId,
                actorId,
            )
            jdbc.update("UPDATE shapes SET current_version = 1 WHERE workspace_id = ? AND id = ?", wsId, shapeId)
            jdbc.update(
                "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'faq', ?, 1)",
                wsId,
                siteId,
                shapeId,
            )
            jdbc.update(
                "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                    "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                    "VALUES (?, ?, ?, '{\"type\":\"faq\"}'::jsonb, ?, ?, 1, '[\"title\"]'::jsonb, NULL, " +
                    "'{\"predicate\":\"published_records\",\"record_type\":\"faq\"}'::jsonb, 'public', true, 1)",
                wsId,
                siteId,
                UUID.randomUUID(),
                bindingId,
                shapeId,
            )
            val pin = co.datapipelines.pages.RecordShapePin(shapeId, 1, "AoFaq", cShape.design.digest)
            val scActor =
                co.datapipelines.pages.ScopedActor(
                    wsId,
                    siteId,
                    "faq",
                    "ao-seed",
                    "session",
                    setOf(
                        co.datapipelines.pages.EditorialCapability.READ,
                        co.datapipelines.pages.EditorialCapability.EDIT,
                        co.datapipelines.pages.EditorialCapability.PUBLISH,
                    ),
                    true,
                )
            val createdRec =
                editorial.executeDirect(
                    scActor,
                    co.datapipelines.pages.RecordCommand.Create(
                        "ao-1",
                        pin,
                        mapOf("title" to "AO_PUBLISHED_REC"),
                        "ao-k1",
                    ),
                )
            val pubRec =
                editorial.executeDirect(
                    scActor,
                    co.datapipelines.pages.RecordCommand
                        .Publish(createdRec.id, createdRec.editRevision),
                )
            editorial.executeDirect(
                scActor,
                co.datapipelines.pages.RecordCommand.Replace(
                    createdRec.id,
                    pubRec.editRevision,
                    "ao-1",
                    pin,
                    mapOf("title" to "AO_WORKING_REC"),
                ),
            )

            // Seed released v2 (bound to faq records) + post-start v3 DRAFT!
            val pageId = UUID.randomUUID()
            val v2Body =
                """{"name":"AoPage1354","site":"community","route":"/ao-1354","title":"AO V2",""" +
                    """"metadata":{"description":"AO","index":false},"layout":"single-column@1",""" +
                    """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                    """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"AO_V2_RELEASED"}},""" +
                    """{"id":"t1","component":"table@1","binding":"items",""" +
                    """"props":{"caption":"FAQ","columns":[{"field":"title","label":"Title"}]}}]},""" +
                    """"parameters":{},"bindings":{"items":{"type":"faq","records":"AoFaq@1/public",""" +
                    """"cardinality":"many","required":true}},""" +
                    """"demo":{"inputs":{},"rows":{"items":[{"title":"Demo"}]}}}"""
            val v3Body = v2Body.replace("AO_V2_RELEASED", "AO_V3_DRAFT_SECRET")
            val cV2 =
                ds.connection.use { conn ->
                    comp.compile(
                        conn,
                        DesignAddress(wsId, DesignKind.PAGE, pageId),
                        DesignOperation.VALIDATE,
                        BodyOrigin.SUBMITTED,
                        v2Body.toByteArray(),
                    )
                } as CompileResult.Compiled
            val cV3 =
                ds.connection.use { conn ->
                    comp.compile(
                        conn,
                        DesignAddress(wsId, DesignKind.PAGE, pageId),
                        DesignOperation.VALIDATE,
                        BodyOrigin.SUBMITTED,
                        v3Body.toByteArray(),
                    )
                } as CompileResult.Compiled
            jdbc.update(
                "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) " +
                    "VALUES (?, ?, 'AoPage1354', NULL, 3, 4)",
                pageId,
                wsId,
            )
            val pinsV2 =
                mapper.writeValueAsString(
                    cV2.pins.map {
                        mapOf(
                            "family" to it.family,
                            "name" to it.name,
                            "version" to it.version,
                            "released" to it.released,
                            "digest" to it.digest,
                        )
                    },
                )
            jdbc.update(
                "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, " +
                    "body_hash, pins_json, requirements_json, created_by, released_at, released_by) " +
                    "VALUES (?, ?, 2, 'RELEASED', 2, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), ?)",
                wsId,
                pageId,
                cV2.design.canonical.toString(StandardCharsets.UTF_8),
                cV2.design.digest,
                pinsV2,
                actorId,
                actorId,
            )
            jdbc.update(
                "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, " +
                    "body_hash, pins_json, requirements_json, created_by) " +
                    "VALUES (?, ?, 3, 'DRAFT', 2, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?)",
                wsId,
                pageId,
                cV3.design.canonical.toString(StandardCharsets.UTF_8),
                cV3.design.digest,
                pinsV2,
                actorId,
            )
            jdbc.update("UPDATE pages SET current_version = 2 WHERE workspace_id = ? AND id = ?", wsId, pageId)

            // (a) Omitted version selects current v2 (200) on GET, JSON POST, AND UI CSRF POST!
            val getOmitted =
                PagesHostDispatchTestSupport.rawHttp(
                    port,
                    "GET",
                    "/pages-admin/$wsId/pages/$pageId/preview",
                    PLATFORM_HOST,
                    extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
                )
            getOmitted.status shouldBe 200
            getOmitted.body shouldContain """name="version" value="2""""
            getOmitted.body shouldContain cV2.design.digest

            // (b) records=working on released v2 stays 200 on BOTH JSON POST
            // (omitted & explicit v2) & UI CSRF POST rendering AO_WORKING_REC (B:235)!
            val jsonOmittedWork =
                PagesHostDispatchTestSupport.rawHttp(
                    port = port,
                    method = "POST",
                    target = "/api/system/v1/workspaces/$wsId/pages/$pageId/preview",
                    host = PLATFORM_HOST,
                    contentType = "application/json",
                    body = """{"expected_hash":"${cV2.design.digest}","records":"working"}""",
                    extraHeaders = sessionHeaders(jwt),
                )
            jsonOmittedWork.status shouldBe 200
            val jsonWork = mintJsonPreview(port, wsId, pageId, cV2.design.digest, "working", jwt, version = 2)
            jsonWork.status shouldBe 200
            val workCookie = exchangeToCookie(port, extractJsonToken(jsonWork.body))
            val workDoc = getPreview(port, "/preview/$pageId/${cV2.design.digest}", workCookie)
            workDoc.status shouldBe 200
            workDoc.body shouldContain "AO_V2_RELEASED"
            workDoc.body shouldContain "AO_WORKING_REC"

            val uiWork = postUiPreviewForm(port, wsId, pageId, cV2.design.digest, "working", jwt, version = 2)
            uiWork.status shouldBe 200
            val uiWorkCookie = exchangeToCookie(port, extractHtmlHandoff(uiWork.body))
            getPreview(port, "/preview/$pageId/${cV2.design.digest}", uiWorkCookie).body shouldContain "AO_WORKING_REC"

            // (c) Explicit version=3 (DRAFT) refuses 403 page.authoring_disabled across GET,
            // JSON POST, & UI CSRF POST with 0 forms & 0 handoffs!
            val redisBefore = PagesTwoPeerHelpers.countRedisKeys(env.redisHost, env.redisPort)
            val getV3 =
                PagesHostDispatchTestSupport.rawHttp(
                    port,
                    "GET",
                    "/pages-admin/$wsId/pages/$pageId/preview?version=3",
                    PLATFORM_HOST,
                    extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
                )
            getV3.status shouldBe 403
            getV3.body shouldContain PagesErrorCodes.PAGE_AUTHORING_DISABLED
            getV3.body shouldNotContain "data-pages-preview-form"

            val jsonV3 = mintJsonPreview(port, wsId, pageId, cV3.design.digest, "published", jwt, version = 3)
            jsonV3.status shouldBe 403
            jsonV3.body shouldContain PagesErrorCodes.PAGE_AUTHORING_DISABLED

            val uiV3 = postUiPreviewForm(port, wsId, pageId, cV3.design.digest, "published", jwt, version = 3)
            uiV3.status shouldBe 403
            uiV3.body shouldContain PagesErrorCodes.PAGE_AUTHORING_DISABLED
            uiV3.body shouldNotContain "data-pages-preview-form"
            uiV3.body shouldNotContain "data-preview-exchange-form"
            PagesTwoPeerHelpers.countRedisKeys(env.redisHost, env.redisPort) shouldBe redisBefore
        } finally {
            runCatching { peer?.close() }
            runCatching { witnessWriter?.close() }
            runCatching {
                DriverManager.getConnection(env.pgUrl, env.pgUser, env.pgPass).use { conn ->
                    conn.createStatement().use { st ->
                        runCatching { st.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""") }
                        listOf(rdrRole, wtrRole, migRole).forEach { r -> runCatching { st.execute("""DROP ROLE IF EXISTS "$r"""") } }
                    }
                }
            }
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    @Suppress("LongParameterList")
    private fun assertSessionInvalidatedTwoPeers(
        env: Env,
        peerBPort: Int,
        peerBFp: String,
        scope: String,
        cookie1: String,
        unusedJsonToken: String,
        unusedUiToken: String,
        sess1Jwt: String,
    ) {
        assertAllPreviewSurfaces(env.port, scope, "intro", env.fingerprint, env.logoHash, cookie1, expectedStatus = 404)
        assertAllPreviewSurfaces(peerBPort, scope, "intro", peerBFp, env.logoHash, cookie1, expectedStatus = 404)
        for (tok in listOf(unusedJsonToken, unusedUiToken)) {
            val ex = exchangeHandoff(peerBPort, tok)
            ex.status shouldBe 404
            ex.header("set-cookie") shouldBe null
        }
        assertZeroWritesOnRefusedMint(env) {
            mintJsonPreview(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess1Jwt).status shouldBe 401
            postUiPreviewForm(env.port, env.workspaceId, env.pageId, env.bodyHash, "published", sess1Jwt).status shouldBe 401
            mintJsonPreview(peerBPort, env.workspaceId, env.pageId, env.bodyHash, "published", sess1Jwt).status shouldBe 401
            postUiPreviewForm(peerBPort, env.workspaceId, env.pageId, env.bodyHash, "published", sess1Jwt).status shouldBe 401
        }
    }

    @Suppress("LongParameterList")
    private fun assertAllPreviewSurfaces(
        port: Int,
        scope: String,
        fragmentInstance: String,
        fingerprint: String,
        logoHash: String,
        cookie: String,
        expectedStatus: Int,
        forbiddenMarker: String = "Welcome Mixed Delivery",
    ) {
        val full = getPreview(port, scope, cookie)
        full.status shouldBe expectedStatus
        val frag = getPreview(port, "$scope/fragment/$fragmentInstance/$fingerprint", cookie)
        frag.status shouldBe expectedStatus
        val asset = getPreview(port, "$scope/assets/$logoHash.png", cookie)
        asset.status shouldBe expectedStatus
        if (expectedStatus == 404) {
            full.body shouldNotContain forbiddenMarker
            frag.body shouldNotContain forbiddenMarker
            asset.rawBody.size shouldNotBe 11
        }
    }

    private fun assertZeroWritesOnRefusedMint(
        env: Env,
        block: () -> Unit,
    ) {
        val redisBefore = PagesTwoPeerHelpers.listRedisKeys(env.redisHost, env.redisPort)
        val versionsBefore = env.jdbc.queryForObject("SELECT count(*) FROM page_versions", Long::class.java) ?: 0L
        block()
        (PagesTwoPeerHelpers.listRedisKeys(env.redisHost, env.redisPort) - redisBefore) shouldBe emptySet()
        (env.jdbc.queryForObject("SELECT count(*) FROM page_versions", Long::class.java) ?: 0L) shouldBe versionsBefore
    }

    private fun exchangeToCookie(
        port: Int,
        token: String,
    ): String {
        val ex = exchangeHandoff(port, token)
        ex.status shouldBe 303
        return requireNotNull(ex.header("set-cookie")).substringBefore(';')
    }

    private fun insertVersionRow(
        env: Env,
        pageId: UUID,
        version: Int,
        status: String,
        canonical: String,
        hash: String,
        actorId: UUID,
    ) {
        env.jdbc.update(
            "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, created_at, released_at, released_by, discarded_at, discarded_by) " +
                "VALUES (?, ?, ?, ?, 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), " +
                "CASE WHEN ? <> 'DRAFT' THEN now() ELSE NULL END, CASE WHEN ? <> 'DRAFT' THEN ? ELSE NULL END, " +
                "CASE WHEN ? = 'DISCARDED' THEN now() ELSE NULL END, CASE WHEN ? = 'DISCARDED' THEN ? ELSE NULL END)",
            env.workspaceId,
            pageId,
            version,
            status,
            canonical,
            hash,
            actorId,
            status,
            status,
            actorId,
            status,
            status,
            actorId,
        )
    }

    private fun seedAuthorWithMfa(
        env: Env,
        actorId: UUID,
        email: String,
    ) {
        env.jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = actorId,
                    email = email,
                    displayName = "Preview Author",
                    provider = "local",
                    providerSubject = email,
                    isActive = true,
                    isAdmin = false,
                )
            },
        )
        env.jdbc.update(
            "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')",
            env.workspaceId,
            actorId,
        )
        E2eSession.seedAuthenticator(env.pgUrl, env.pgUser, env.pgPass, actorId.toString(), epoch = 1)
    }

    private fun issueShortLivedJwt(
        jdbc: JdbcOperations,
        actorId: UUID,
        email: String,
        ttlSec: Long,
    ): String {
        val now = Instant.now().epochSecond
        val enc =
            java.util.Base64
                .getUrlEncoder()
                .withoutPadding()
        val header = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val iat = if (ttlSec < 0L) now - 7200L else now
        val exp = now + ttlSec
        val signIn = E2eSession.openSignIn(jdbc as JdbcTemplate, actorId)
        val payload =
            enc.encodeToString(
                (
                    """{"sub":"$actorId","email":"$email","name":"Preview","iss":"datapipelines",""" +
                        """"iat":$iat,"exp":$exp,"active_workspace":"$WS_NAME",""" +
                        """"mfa_at":$iat,"mfa_epoch":1,"primary_at":$iat,"sign_in":"$signIn"}"""
                ).toByteArray(StandardCharsets.UTF_8),
            )
        val mac =
            javax.crypto.Mac.getInstance("HmacSHA256").apply {
                init(
                    javax.crypto.spec.SecretKeySpec(
                        java.util.Base64
                            .getDecoder()
                            .decode(JWT_SECRET),
                        "HmacSHA256",
                    ),
                )
            }
        val sig = enc.encodeToString(mac.doFinal("$header.$payload".toByteArray(StandardCharsets.UTF_8)))
        return "$header.$payload.$sig"
    }

    private fun compileCanonical(
        env: Env,
        pageId: UUID,
        rawJson: String,
    ): Pair<String, String> =
        env.dataSource.connection.use { conn ->
            val res =
                env.compilation.compile(
                    conn,
                    DesignAddress(env.workspaceId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    rawJson.toByteArray(StandardCharsets.UTF_8),
                ) as CompileResult.Compiled
            res.design.canonical.toString(StandardCharsets.UTF_8) to res.design.digest
        }

    private fun insertPageVersion(
        env: Env,
        actorId: UUID,
        name: String,
        rawJson: String,
        status: String,
    ): Pair<UUID, String> {
        val pageId = UUID.randomUUID()
        val compiled =
            env.dataSource.connection.use { conn ->
                env.compilation.compile(
                    conn,
                    DesignAddress(env.workspaceId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    rawJson.toByteArray(StandardCharsets.UTF_8),
                ) as CompileResult.Compiled
            }
        val canonical = compiled.design.canonical.toString(StandardCharsets.UTF_8)
        val hash = compiled.design.digest
        env.jdbc.update(
            "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
            pageId,
            env.workspaceId,
            name,
        )
        insertVersionRow(env, pageId, 1, status, canonical, hash, actorId)
        if (status == "RELEASED") {
            env.jdbc.update("UPDATE pages SET current_version = 1 WHERE workspace_id = ? AND id = ?", env.workspaceId, pageId)
        }
        return pageId to hash
    }

    private fun sessionHeaders(jwt: String?): Map<String, String> =
        buildMap {
            val cookie =
                if (jwt != null) {
                    "${E2eSession.COOKIE}=$jwt; ${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}"
                } else {
                    "${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}"
                }
            put("Cookie", cookie)
            put(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
            put("Origin", "https://$PLATFORM_HOST")
        }

    @Suppress("LongParameterList")
    private fun mintJsonPreview(
        port: Int,
        workspaceId: UUID,
        pageId: UUID,
        expectedHash: String,
        recordsMode: String,
        jwt: String?,
        version: Int = 1,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "POST",
            target = "/api/system/v1/workspaces/$workspaceId/pages/$pageId/preview",
            host = PLATFORM_HOST,
            contentType = "application/json",
            body = """{"version":$version,"expected_hash":"$expectedHash","records":"$recordsMode"}""",
            extraHeaders = sessionHeaders(jwt),
        )

    private fun getPreviewForm(
        port: Int,
        workspaceId: UUID,
        pageId: UUID,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "GET",
            target = "/pages-admin/$workspaceId/pages/$pageId/preview?version=1",
            host = PLATFORM_HOST,
            extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
        )

    @Suppress("LongParameterList")
    private fun postUiPreviewForm(
        port: Int,
        workspaceId: UUID,
        pageId: UUID,
        expectedHash: String,
        recordsMode: String,
        jwt: String?,
        version: Int = 1,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "POST",
            target = "/pages-admin/$workspaceId/pages/$pageId/preview",
            host = PLATFORM_HOST,
            contentType = "application/x-www-form-urlencoded",
            body =
                "version=$version&expected_hash=${URLEncoder.encode(expectedHash, StandardCharsets.UTF_8)}" +
                    "&records=$recordsMode&_csrf=${E2eSession.CSRF_TOKEN}",
            extraHeaders = sessionHeaders(jwt),
        )

    private fun postLogout(
        port: Int,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "POST",
            target = "/logout",
            host = PLATFORM_HOST,
            contentType = "application/x-www-form-urlencoded",
            body = "_csrf=${E2eSession.CSRF_TOKEN}",
            extraHeaders = sessionHeaders(jwt),
        )

    private fun exchangeHandoff(
        port: Int,
        token: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "POST",
            target = "/preview/exchange",
            host = PREVIEW_HOST,
            contentType = "application/x-www-form-urlencoded",
            body = "handoff=$token",
        )

    private fun getPreview(
        port: Int,
        path: String,
        cookie: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = port,
            method = "GET",
            target = path,
            host = PREVIEW_HOST,
            extraHeaders = mapOf("Cookie" to cookie),
        )

    private fun extractJsonToken(body: String): String =
        mapper
            .readTree(body)
            .path("data")
            .path("handoff")
            .asText()

    private fun extractHtmlHandoff(html: String): String =
        requireNotNull(HANDOFF_INPUT_REGEX.find(html)?.groupValues?.get(1)) {
            "Expected hidden handoff input in preview exchange shell"
        }
}
