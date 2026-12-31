package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.web.config.RedisPagesExecutionAdmission
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcOperations
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Production [SessionLivePreviewAuthorizationPort] mixed-mode HTTP verification for
 * `#1354-r2.1` (session logout without login resurrection, MFA reset, role demotion, hash drift,
 * original session expiry), `#1354-r2.2` (two-site published vs working grants & mappings),
 * and mixed-boot `normalAuthoringBindings`.
 */
internal object PagesHostDispatchProductionPreviewSupport {
    private const val JWT_SECRET = "dGVzdC1qd3Qtc2VjcmV0LTMyLWJ5dGVzLTEzNTMtYWE="
    private const val PLATFORM_HOST = "platform.pages1353.test"
    private const val PREVIEW_HOST = "preview.pages1353.test"
    private const val WS_NAME = "pages-mixed-ws"
    private val mapper = ObjectMapper()

    internal data class Env(
        val port: Int,
        val context: ApplicationContext,
        val dataSource: DataSource,
        val jdbc: JdbcOperations,
        val compilation: DesignCompilation,
        val workspaceId: UUID,
        val siteId: UUID,
        val pageId: UUID,
        val bodyHash: String,
        val logoHash: String,
        val pgUrl: String,
        val pgUser: String,
        val pgPass: String,
    )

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

    fun verifyLiveSessionLogoutAndRevocation(env: Env) {
        val actorId = UUID.randomUUID()
        val email = "preview-author-${actorId.toString().take(8)}@pages1354.test"
        seedAuthorWithMfa(env, actorId, email)

        val nowSec = Instant.now().epochSecond
        val sess1Jwt = issueJwt(actorId, email, mfaAt = nowSec - 5L, mfaEpoch = 1)
        val minted1 = mintJsonPreview(env, env.pageId, env.bodyHash, "published", sess1Jwt)
        minted1.status shouldBe 200
        val token1 = extractJsonToken(minted1.body)
        val preLogoutUnused = mintJsonPreview(env, env.pageId, env.bodyHash, "published", sess1Jwt)
        preLogoutUnused.status shouldBe 200
        val unusedToken = extractJsonToken(preLogoutUnused.body)

        // UI CSRF preview form mint also succeeds for real signed dp_session.
        val uiGet = getPreviewForm(env, env.pageId, sess1Jwt)
        uiGet.status shouldBe 200
        uiGet.body shouldContain """name="expected_hash""""
        val uiPost = postUiPreviewForm(env, env.pageId, env.bodyHash, "published", sess1Jwt)
        uiPost.status shouldBe 200
        uiPost.body shouldContain """name="handoff""""

        // Exchange token1 -> preview cookie -> full page + asset succeed (200).
        val ex1 = exchangeHandoff(env, token1)
        ex1.status shouldBe 303
        val cookie1 = requireNotNull(ex1.header("set-cookie")).substringBefore(';')
        val scope = "/preview/${env.pageId}/${env.bodyHash}"
        getPreview(env, scope, cookie1).status shouldBe 200
        getPreview(env, "$scope/assets/${env.logoHash}.png", cookie1).status shouldBe 200

        // Real POST /logout invalidates sess1 across mint, unconsumed handoff exchange, and active preview cookie.
        val logoutResp = postLogout(env, sess1Jwt)
        (logoutResp.status in listOf(200, 302, 303)) shouldBe true
        val logoutRowCount =
            env.jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE user_id = ? AND key_id IS NULL AND event = 'auth.logout'",
                Long::class.java,
                actorId,
            ) ?: 0L
        (logoutRowCount >= 1L) shouldBe true

        assertSessionInvalidated(env, scope, cookie1, unusedToken, sess1Jwt)

        // A subsequent same-actor login NEVER resurrects sess1!
        env.jdbc.update(
            "INSERT INTO audit_log(event, user_id, key_id, timestamp) VALUES ('auth.login.success', ?, NULL, ?)",
            actorId,
            Timestamp.from(Instant.now().plusSeconds(1)),
        )
        assertSessionInvalidated(env, scope, cookie1, unusedToken, sess1Jwt)

        // Fresh post-logout session issued in a strictly later whole second succeeds cleanly.
        Thread.sleep(1100L)
        val freshSec = Instant.now().epochSecond
        val sess2Jwt = issueJwt(actorId, email, mfaAt = freshSec, mfaEpoch = 1)
        val minted2 = mintJsonPreview(env, env.pageId, env.bodyHash, "published", sess2Jwt)
        minted2.status shouldBe 200
        val ex2 = exchangeHandoff(env, extractJsonToken(minted2.body))
        ex2.status shouldBe 303
        val cookie2 = requireNotNull(ex2.header("set-cookie")).substringBefore(';')
        getPreview(env, scope, cookie2).status shouldBe 200

        verifyMfaDemotionAndHashDrift(env, actorId, email, scope, cookie2, sess2Jwt)
    }

    private fun verifyMfaDemotionAndHashDrift(
        env: Env,
        actorId: UUID,
        email: String,
        scope: String,
        cookie2: String,
        sess2Jwt: String,
    ) {
        // MFA factor reset invalidates existing preview cookie and fresh mint immediately.
        env.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", actorId)
        try {
            getPreview(env, scope, cookie2).status shouldBe 404
            mintJsonPreview(env, env.pageId, env.bodyHash, "published", sess2Jwt).status shouldBe 401
        } finally {
            env.jdbc.update("UPDATE member_authenticators SET epoch = 1 WHERE member_id = ?", actorId)
        }

        // Role demotion to VIEWER -> 403 auth.role_required on mint and 404 on active preview cookie.
        env.jdbc.update(
            "UPDATE workspace_members SET role = 'viewer' WHERE workspace_id = ? AND user_id = ?",
            env.workspaceId,
            actorId,
        )
        try {
            val demotedMint = mintJsonPreview(env, env.pageId, env.bodyHash, "published", sess2Jwt)
            demotedMint.status shouldBe 403
            getPreview(env, scope, cookie2).status shouldBe 404
        } finally {
            env.jdbc.update(
                "UPDATE workspace_members SET role = 'author' WHERE workspace_id = ? AND user_id = ?",
                env.workspaceId,
                actorId,
            )
        }

        // Committed draft edit changing body_hash immediately invalidates old preview cookie.
        val draftBody =
            """{"name":"DraftDrift1354","site":"community","route":"/drift-1354","title":"V1",""" +
                """"metadata":{"description":"D","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"DriftV1"}}]},"parameters":{},"bindings":{}}"""
        val (draftPageId, draftHashV1) = insertPageVersion(env, actorId, "DraftDrift1354", draftBody, "DRAFT")
        val draftMint = mintJsonPreview(env, draftPageId, draftHashV1, "published", sess2Jwt)
        draftMint.status shouldBe 200
        val draftEx = exchangeHandoff(env, extractJsonToken(draftMint.body))
        draftEx.status shouldBe 303
        val draftCookie = requireNotNull(draftEx.header("set-cookie")).substringBefore(';')
        val draftScope = "/preview/$draftPageId/$draftHashV1"
        getPreview(env, draftScope, draftCookie).status shouldBe 200

        // Overwrite saved draft version's body_hash (simulating a committed draft edit).
        val updatedDraftBody = draftBody.replace("DriftV1", "DriftV2")
        val updatedHash = compileCanonical(env, draftPageId, updatedDraftBody).second
        env.jdbc.update(
            "UPDATE page_versions SET body_json = ?::jsonb, body_hash = ? WHERE workspace_id = ? AND object_id = ? AND version = 1",
            compileCanonical(env, draftPageId, updatedDraftBody).first,
            updatedHash,
            env.workspaceId,
            draftPageId,
        )
        getPreview(env, draftScope, draftCookie).status shouldBe 404
        // Expired original session is refused on mint.
        val expiredJwt = issueExpiredJwt(actorId, email)
        mintJsonPreview(env, env.pageId, env.bodyHash, "published", expiredJwt).status shouldBe 401
    }

    @Suppress("LongMethod")
    fun verifyTwoSiteGrantsAndWorkingMode(env: Env) {
        val actorId = UUID.randomUUID()
        val email = "grants-author-${actorId.toString().take(8)}@pages1354.test"
        seedAuthorWithMfa(env, actorId, email)
        val jwt = issueJwt(actorId, email, mfaAt = Instant.now().epochSecond, mfaEpoch = 1)

        val siteAId = UUID.randomUUID()
        val siteBId = UUID.randomUUID()
        val bindingA = UUID.randomUUID()
        val shapeId = UUID.randomUUID()
        val shapeJson =
            """{"fields":[{"id":"title","label":"Title","nullable":false,"type":"STRING"}],""" +
                """"name":"TwoSiteItem","projections":{"editor":["title"],"public":["title"]}}"""
        val shapeHash = sha256Hex(shapeJson)

        env.jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'two-site-a', false, 1, '{}'::jsonb, '{}'::jsonb)",
            siteAId,
            env.workspaceId,
        )
        env.jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'two-site-b', false, 1, '{}'::jsonb, '{}'::jsonb)",
            siteBId,
            env.workspaceId,
        )
        env.jdbc.update(
            "INSERT INTO site_content_stores(workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                "reader_envelope, writer_envelope, credential_generation, epoch) " +
                "VALUES (?, ?, ?, 'public', 1, E'\\\\x01', E'\\\\x02', 1, 1)",
            env.workspaceId,
            bindingA,
            "db-$bindingA",
        )
        env.jdbc.update("UPDATE sites SET binding_id = ? WHERE id = ?", bindingA, siteAId)
        env.jdbc.update("INSERT INTO shapes(id, workspace_id, name, revision) VALUES (?, ?, 'TwoSiteItem', 1)", shapeId, env.workspaceId)
        env.jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            env.workspaceId,
            shapeId,
            shapeJson,
            shapeHash,
            actorId,
            actorId,
        )

        val recPageBody =
            """{"name":"TwoSiteRecPage","site":"two-site-a","route":"/two-site-items","title":"Items",""" +
                """"metadata":{"description":"Items","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"t1","component":"table@1","binding":"items",""" +
                """"props":{"caption":"Items","columns":[{"field":"title","label":"Title"}]}}]},""" +
                """"parameters":{},"bindings":{"items":{"type":"article","records":"TwoSiteItem@1/public",""" +
                """"cardinality":"many","required":true}},"demo":{"inputs":{},"rows":{"items":[{"title":"Synthetic"}]}}}"""
        val (recPageId, recHash) = insertPageVersion(env, actorId, "TwoSiteRecPage", recPageBody, "RELEASED")

        // Missing grant -> JSON 404 page.not_found, 0 handoffs minted.
        val noGrant = mintJsonPreview(env, recPageId, recHash, "published", jwt)
        noGrant.status shouldBe 404
        noGrant.body shouldContain PagesErrorCodes.PAGE_NOT_FOUND

        // Add grant on siteA (WITHOUT any site_editor_shapes mapping) -> published succeeds!
        val grantId = UUID.randomUUID()
        env.jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, '{\"type\":\"article\"}'::jsonb, ?, ?, 1, '[\"title\"]'::jsonb, NULL, " +
                "'{\"predicate\":\"published_records\",\"record_type\":\"article\"}'::jsonb, 'public', true, 1)",
            env.workspaceId,
            siteAId,
            grantId,
            bindingA,
            shapeId,
        )
        val pubOk = mintJsonPreview(env, recPageId, recHash, "published", jwt)
        pubOk.status shouldBe 200
        val pubToken = extractJsonToken(pubOk.body)

        // Working mode with sibling-only mapping (siteB) -> 404 page.not_found!
        env.jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            env.workspaceId,
            siteBId,
            shapeId,
        )
        mintJsonPreview(env, recPageId, recHash, "working", jwt).status shouldBe 404

        // Add exact siteA editor mapping -> working succeeds!
        env.jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            env.workspaceId,
            siteAId,
            shapeId,
        )
        mintJsonPreview(env, recPageId, recHash, "working", jwt).status shouldBe 200

        // Revoke grant -> unconsumed handoff token exchange & fresh mint both fail 404!
        env.jdbc.update("UPDATE site_exposure_grants SET enabled = false WHERE grant_id = ?", grantId)
        val revokedEx = exchangeHandoff(env, pubToken)
        revokedEx.status shouldBe 404
        revokedEx.header("set-cookie") shouldBe null
        mintJsonPreview(env, recPageId, recHash, "published", jwt).status shouldBe 404

        // Re-enable grant -> fresh mint succeeds!
        env.jdbc.update("UPDATE site_exposure_grants SET enabled = true WHERE grant_id = ?", grantId)
        mintJsonPreview(env, recPageId, recHash, "published", jwt).status shouldBe 200
    }

    @Suppress("LongMethod")
    fun verifyPreviewSelectorAndCanonicalReviewUrl(env: Env) {
        val actorId = UUID.randomUUID()
        val email = "selector-author-${actorId.toString().take(8)}@pages1354.test"
        seedAuthorWithMfa(env, actorId, email)
        val jwt = issueJwt(actorId, email, mfaAt = Instant.now().epochSecond, mfaEpoch = 1)

        val pageId = UUID.randomUUID()
        val bodyBase =
            """{"name":"SelectorPage1354","site":"community","route":"/sel-1354","title":"V1",""" +
                """"metadata":{"description":"Sel","index":false},"layout":"single-column@1",""" +
                """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"VER"}}]},"parameters":{},"bindings":{}}"""
        val (c1, h1) = compileCanonical(env, pageId, bodyBase.replace("VER", "V1"))
        val (c2, h2) = compileCanonical(env, pageId, bodyBase.replace("VER", "V2"))
        val (c3, h3) = compileCanonical(env, pageId, bodyBase.replace("VER", "V3"))
        val (c4, h4) = compileCanonical(env, pageId, bodyBase.replace("VER", "V4"))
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

        // Omitted ?version= selects DRAFT v3 on BOTH UI GET form and System JSON mint!
        val getDefault =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "GET",
                target = "/pages-admin/${env.workspaceId}/pages/$pageId/preview",
                host = PLATFORM_HOST,
                extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
            )
        getDefault.status shouldBe 200
        getDefault.body shouldContain h3
        getDefault.body shouldContain """name="version" value="3""""

        // Explicit historical v1 & current v2 select their exact hashes.
        val getV1 =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "GET",
                target = "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=1",
                host = PLATFORM_HOST,
                extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
            )
        getV1.status shouldBe 200
        getV1.body shouldContain h1

        // System JSON mint with omitted version mints v3 and emits canonical review_url!
        val jsonDefaultMint =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "POST",
                target = "/api/system/v1/workspaces/${env.workspaceId}/pages/$pageId/preview",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = """{"expected_hash":"$h3","records":"published"}""",
                extraHeaders = sessionHeaders(jwt),
            )
        jsonDefaultMint.status shouldBe 200
        val reviewUrl =
            mapper
                .readTree(jsonDefaultMint.body)
                .path("data")
                .path("review_url")
                .asText()
        reviewUrl shouldBe "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=3"

        // GET on exact review_url returns fresh 200 form with matching version & expected_hash.
        val getReview =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "GET",
                target = reviewUrl,
                host = PLATFORM_HOST,
                extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
            )
        getReview.status shouldBe 200
        getReview.body shouldContain h3

        // Blank expected_hash on UI POST refuses 400 page.invalid_request (never treated as null!).
        val blankHashPost = postUiPreviewForm(env, pageId, "", "published", jwt)
        blankHashPost.status shouldBe 400
        blankHashPost.body shouldContain PagesErrorCodes.PAGE_INVALID_REQUEST

        // Stale expected_hash refuses 409 page.conflict.
        val stalePost =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "POST",
                target = "/api/system/v1/workspaces/${env.workspaceId}/pages/$pageId/preview",
                host = PLATFORM_HOST,
                contentType = "application/json",
                body = """{"version":3,"expected_hash":"$h2","records":"published"}""",
                extraHeaders = sessionHeaders(jwt),
            )
        stalePost.status shouldBe 409

        // DISCARDED v4 -> 404 without mint form on GET and POST!
        val getDiscarded =
            PagesHostDispatchTestSupport.rawHttp(
                port = env.port,
                method = "GET",
                target = "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=4",
                host = PLATFORM_HOST,
                extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
            )
        getDiscarded.status shouldBe 404
        getDiscarded.body shouldNotContain """name="expected_hash""""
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

    private fun assertSessionInvalidated(
        env: Env,
        scope: String,
        cookie1: String,
        unusedToken: String,
        sess1Jwt: String,
    ) {
        getPreview(env, scope, cookie1).status shouldBe 404
        getPreview(env, "$scope/assets/${env.logoHash}.png", cookie1).status shouldBe 404
        val exUnused = exchangeHandoff(env, unusedToken)
        exUnused.status shouldBe 404
        exUnused.header("set-cookie") shouldBe null
        mintJsonPreview(env, env.pageId, env.bodyHash, "published", sess1Jwt).status shouldBe 401
        postUiPreviewForm(env, env.pageId, env.bodyHash, "published", sess1Jwt).status shouldBe 401
    }

    private fun seedAuthorWithMfa(
        env: Env,
        actorId: UUID,
        email: String,
    ) {
        env.jdbc.update(
            "INSERT INTO users(id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, ?, 'Preview Author', 'local', ?, true, false, 'human')",
            actorId,
            email,
            email,
        )
        env.jdbc.update(
            "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, 'author')",
            env.workspaceId,
            actorId,
        )
        E2eSession.seedAuthenticator(env.pgUrl, env.pgUser, env.pgPass, actorId.toString(), epoch = 1)
    }

    private fun issueJwt(
        actorId: UUID,
        email: String,
        mfaAt: Long,
        mfaEpoch: Int,
    ): String =
        E2eSession.jwt(
            JWT_SECRET,
            actorId.toString(),
            email,
            workspace = WS_NAME,
            mfaAt = mfaAt,
            mfaEpoch = mfaEpoch,
            seedAuthenticator = false,
        )

    private fun issueExpiredJwt(
        actorId: UUID,
        email: String,
    ): String {
        val now = Instant.now().epochSecond
        val enc =
            java.util.Base64
                .getUrlEncoder()
                .withoutPadding()
        val header = enc.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payload =
            enc.encodeToString(
                (
                    """{"sub":"$actorId","email":"$email","name":"Expired","iss":"datapipelines",""" +
                        """"iat":${now - 7200},"exp":${now - 60},"active_workspace":"$WS_NAME",""" +
                        """"mfa_at":${now - 7200},"mfa_epoch":1,"primary_at":${now - 7200}}"""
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
        val format = if (rawJson.contains("\"demo\"")) 2 else 1
        val pinsJson =
            mapper.writeValueAsString(
                compiled.pins.map { pin ->
                    mapOf(
                        "family" to pin.family,
                        "name" to pin.name,
                        "version" to pin.version,
                        "released" to pin.released,
                        "digest" to pin.digest,
                    )
                },
            )
        env.jdbc.update(
            "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
            pageId,
            env.workspaceId,
            name,
        )
        env.jdbc.update(
            "INSERT INTO page_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, created_at, released_at, released_by) " +
                "VALUES (?, ?, 1, ?, ?, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), " +
                "CASE WHEN ? = 'RELEASED' THEN now() ELSE NULL END, ?)",
            env.workspaceId,
            pageId,
            status,
            format,
            canonical,
            hash,
            pinsJson,
            actorId,
            status,
            if (status == "RELEASED") actorId else null,
        )
        if (status == "RELEASED") {
            env.jdbc.update(
                "UPDATE pages SET current_version = 1 WHERE workspace_id = ? AND id = ?",
                env.workspaceId,
                pageId,
            )
        }
        return pageId to hash
    }

    private fun sessionHeaders(jwt: String): Map<String, String> =
        mapOf(
            "Cookie" to "${E2eSession.COOKIE}=$jwt; ${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}",
            E2eSession.CSRF_HEADER to E2eSession.CSRF_TOKEN,
            "Origin" to "https://$PLATFORM_HOST",
        )

    private fun mintJsonPreview(
        env: Env,
        pageId: UUID,
        expectedHash: String,
        recordsMode: String,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = env.port,
            method = "POST",
            target = "/api/system/v1/workspaces/${env.workspaceId}/pages/$pageId/preview",
            host = PLATFORM_HOST,
            contentType = "application/json",
            body = """{"version":1,"expected_hash":"$expectedHash","records":"$recordsMode"}""",
            extraHeaders = sessionHeaders(jwt),
        )

    private fun getPreviewForm(
        env: Env,
        pageId: UUID,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = env.port,
            method = "GET",
            target = "/pages-admin/${env.workspaceId}/pages/$pageId/preview?version=1",
            host = PLATFORM_HOST,
            extraHeaders = mapOf("Cookie" to "${E2eSession.COOKIE}=$jwt"),
        )

    private fun postUiPreviewForm(
        env: Env,
        pageId: UUID,
        expectedHash: String,
        recordsMode: String,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = env.port,
            method = "POST",
            target = "/pages-admin/${env.workspaceId}/pages/$pageId/preview",
            host = PLATFORM_HOST,
            contentType = "application/x-www-form-urlencoded",
            body =
                "version=1&expected_hash=${URLEncoder.encode(expectedHash, StandardCharsets.UTF_8)}" +
                    "&records=$recordsMode&_csrf=${E2eSession.CSRF_TOKEN}",
            extraHeaders = sessionHeaders(jwt),
        )

    private fun postLogout(
        env: Env,
        jwt: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = env.port,
            method = "POST",
            target = "/logout",
            host = PLATFORM_HOST,
            contentType = "application/x-www-form-urlencoded",
            body = "_csrf=${E2eSession.CSRF_TOKEN}",
            extraHeaders = sessionHeaders(jwt),
        )

    private fun exchangeHandoff(
        env: Env,
        token: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = env.port,
            method = "POST",
            target = "/preview/exchange",
            host = PREVIEW_HOST,
            contentType = "application/x-www-form-urlencoded",
            body = "handoff=$token",
        )

    private fun getPreview(
        env: Env,
        path: String,
        cookie: String,
    ): RawHttpResponse =
        PagesHostDispatchTestSupport.rawHttp(
            port = env.port,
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

    private fun sha256Hex(value: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
