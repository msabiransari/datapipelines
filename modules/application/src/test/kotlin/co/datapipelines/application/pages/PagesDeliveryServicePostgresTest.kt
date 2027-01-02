package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.MeasurementDeployment
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.PageRenderer
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewConsumeResult
import co.datapipelines.pages.PreviewCookieResult
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RenderAssets
import co.datapipelines.pages.RenderResult
import co.datapipelines.pages.RuntimeAsset
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.StaticSelection
import co.datapipelines.pages.StaticSizes
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * Postgres-backed verification of [PagesDeliveryService] and [LivePreviewCommand] inside `:modules:application`
 * covering customer full/detail/fragment delivery, immutable assets, zero-render sitemaps, live preview minting
 * and rendering, and refusal/deadline branches (#1353).
 */
@Suppress("LargeClass")
class PagesDeliveryServicePostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val buildBytes = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val presentation = PagesPresentations.productionDefault("USD")
    private val compilation =
        DesignCompilation(Pages.compiler(), mockk(relaxed = true), ClosedDesignReader(), DesignLimits(), presentation)
    private val buildDigest = "a".repeat(64)
    private val fingerprint = PagesPresentationFingerprint(buildDigest)
    private val runtimeAsset = RuntimeAsset("console.log('rt');".toByteArray(), "b".repeat(64))
    private val customerOrigin = NormalizedOrigin.parse("https://site.example.test")
    private val previewOrigin = NormalizedOrigin.parse("https://preview.example.test")

    private lateinit var identity: WitnessIdentity
    private lateinit var workspaceId: UUID
    private lateinit var siteId: UUID
    private lateinit var literalPageId: UUID
    private lateinit var detailPageId: UUID
    private lateinit var literalDigest: String
    private lateinit var detailDigest: String
    private lateinit var logoHash: String
    private lateinit var logoBytes: ByteArray
    private lateinit var continuity: WorkspaceContinuity
    private lateinit var compatibility: DesignCompatibility

    @BeforeEach
    fun setUp() {
        identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        workspaceId = UUID.randomUUID()
        siteId = UUID.randomUUID()
        literalPageId = UUID.randomUUID()
        detailPageId = UUID.randomUUID()

        val journal = Files.createDirectory(root.resolve("journal-${UUID.randomUUID()}"))
        Files.createFile(journal.resolve("writer.lock"))
        val history = DirectoryWitness(journal, identity).apply { provision(1L, "enrolled".toByteArray()) }
        val peer = WorkspaceAuthority(history)
        continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    checkNotNull(
                        jdbc.execute(
                            ConnectionCallback { db ->
                                ServingParticipants.captured(db, identity.installation, key.workspaceId)
                            },
                        ),
                    )
                },
            )
        compatibility = DesignCompatibility(PagesCapabilities.verifyBuild(buildBytes), continuity, peer)
        seedSiteAndPages()
    }

    @Test
    fun `renderCustomer serves literal, detail, and fragment HTML, redirects stale fragments, and enforces limits`() {
        val svc = deliveryService()
        val full = svc.renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap()) as PagesDeliveryOutcome.Html
        full.status shouldBe 200
        full.body.toString(Charsets.UTF_8) shouldContain "Delivery Heading"

        (
            svc.renderCustomer(
                workspaceId,
                siteId,
                customerOrigin,
                "/faq/BAD_SLUG!",
                emptyMap(),
            ) as PagesDeliveryOutcome.Refused
        ).status shouldBe
            404
        (svc.renderCustomer(workspaceId, siteId, customerOrigin, "/missing", emptyMap()) as PagesDeliveryOutcome.Refused).status shouldBe
            404

        val freshFrag =
            svc.renderCustomer(
                workspaceId,
                siteId,
                customerOrigin,
                "/about",
                emptyMap(),
                fragmentInstance = "intro",
                fragmentFingerprint = svc.currentFingerprint,
                fragmentPageId = literalPageId,
                fragmentVersion = 1,
            ) as PagesDeliveryOutcome.Html
        freshFrag.status shouldBe 200

        val stale =
            svc.renderCustomer(
                workspaceId,
                siteId,
                customerOrigin,
                "/about",
                mapOf("p" to listOf("2")),
                fragmentInstance = "intro",
                fragmentFingerprint = "stale-fp",
                fragmentPageId = literalPageId,
                fragmentVersion = 1,
            ) as PagesDeliveryOutcome.StaleFragmentRedirect
        stale.location shouldBe "/about?p=2"
    }

    @Test
    fun `customer and preview cancel blocked route metadata before the lock is released`() {
        val service = deliveryService(deadlineMs = 600L)
        val snapshot = sampleSnapshot(literalPageId, 1, literalDigest)
        val recovery = deliveryService()
        PagesDeliveryBudgetAssertions.verifyRouteLockExpiry(
            source,
            customer = { service.renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap()) },
            preview = { service.renderPreview(snapshot, emptyMap()) },
            recoverCustomer = { recovery.renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap()) },
            recoverPreview = { recovery.renderPreview(snapshot, emptyMap()) },
        )
    }

    @Test
    fun `renderCustomer enforces response overflow, deadline expiry, and coordinator busy refusals`() {
        val overflow = deliveryService(maxResponseBytes = 8L).renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap())
        (overflow as PagesDeliveryOutcome.Refused).status shouldBe 413

        var tick = 0L
        val timedOut =
            deliveryService(nanoClock = {
                tick += 10_000_000_000L
                tick
            }).renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap())
        (timedOut as PagesDeliveryOutcome.Refused).status shouldBe 503

        val busyCoord = mockk<PagesReadCoordinator>()
        every { busyCoord.read(any()) } returns PagesCoordinatorReadResult.Refused(429, PagesErrorCodes.PAGE_BUSY, retryAfterSeconds = 1)
        val busy = deliveryService(coordinator = busyCoord).renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap())
        (busy as PagesDeliveryOutcome.Refused).status shouldBe 429
        busy.retryAfterSeconds shouldBe 1
    }

    @Test
    fun `renderPreview serves HTML and fragments, redirects stale fingerprints, and refuses conflicts or suspension`() {
        val svc = deliveryService()
        val snap = sampleSnapshot(literalPageId, 1, literalDigest)
        val ok = svc.renderPreview(snap, emptyMap()) as PagesDeliveryOutcome.Html
        ok.status shouldBe 200
        ok.body.toString(Charsets.UTF_8) shouldContain "Delivery Heading"

        val stale = svc.renderPreview(snap, mapOf("a" to listOf("1")), "intro", "old-fp") as PagesDeliveryOutcome.StaleFragmentRedirect
        stale.location shouldBe "${snap.scopePath}?a=1"

        val badDigest = svc.renderPreview(sampleSnapshot(literalPageId, 1, "0".repeat(64)), emptyMap()) as PagesDeliveryOutcome.Refused
        badDigest.status shouldBe 409

        jdbc.update("UPDATE workspaces SET deactivated_at = now() WHERE id = ?", workspaceId)
        try {
            (svc.renderPreview(snap, emptyMap()) as PagesDeliveryOutcome.Refused).status shouldBe 404
            (svc.renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap()) as PagesDeliveryOutcome.Refused).status shouldBe
                404
        } finally {
            jdbc.update("UPDATE workspaces SET deactivated_at = NULL WHERE id = ?", workspaceId)
        }
    }

    @Test
    fun `loadSiteAsset and buildSitemap enforce live release references, measured static sizes, and bounds`() {
        val svc = deliveryService()
        val asset = svc.loadSiteAsset(siteId, logoHash)
        asset shouldNotBe null
        asset!!.bytes.contentEquals(logoBytes) shouldBe true
        svc.loadSiteAsset(siteId, "0".repeat(64)) shouldBe null

        // Unmeasured route -> empty sitemap with zero renders.
        val emptyMap = svc.buildSitemap(workspaceId, siteId, customerOrigin)!!
        emptyMap.urlCount shouldBe 0
        emptyMap.truncated shouldBe false

        // Insert measured Fits entry matching the exact StaticSelection key -> appears in sitemap!
        val deployment = MeasurementDeployment(buildDigest, 1_048_576L, fingerprint)
        val compiled = compileStored(literalPageId, 1)
        val sel =
            StaticSelection(
                siteId,
                literalPageId,
                1,
                customerOrigin.url,
                "/about",
                literalDigest,
                emptySet(),
                RenderAssets(null, null, runtimeAsset.path()),
                presentation,
                compiled.plan!!,
            )
        val key = sel.key(deployment)
        jdbc.update(
            """
            INSERT INTO site_static_sizes (site_id, page_id, exposed_version, input_digest, byte_count, overflow)
            VALUES (?, ?, ?, ?, 256, false)
            """.trimIndent(),
            key.siteId,
            key.pageId,
            key.version,
            key.digest,
        )

        val fullMap = svc.buildSitemap(workspaceId, siteId, customerOrigin)!!
        fullMap.urlCount shouldBe 1
        fullMap.truncated shouldBe false
        fullMap.xml.toString(Charsets.UTF_8) shouldContain "<loc>https://site.example.test/about</loc>"

        val truncUrls = svc.buildSitemap(workspaceId, siteId, customerOrigin, SitemapLimits(maxUrls = 0))!!
        truncUrls.urlCount shouldBe 0
        truncUrls.truncated shouldBe true

        val truncBytes = svc.buildSitemap(workspaceId, siteId, customerOrigin, SitemapLimits(maxBytes = 130L))!!
        truncBytes.urlCount shouldBe 0
        truncBytes.truncated shouldBe true

        var tick = 0L
        deliveryService(nanoClock = {
            tick += 10_000_000_000L
            tick
        }).buildSitemap(workspaceId, siteId, customerOrigin, SitemapLimits(deadlineMs = 1L)) shouldBe null
    }

    @Test
    fun `LivePreviewCommand mints valid tokens and enforces hold, stale hash, detail slug, and store outcomes`() {
        val admitted =
            LivePreviewAuthorizationPort { _, _, _, _, _ ->
                LivePreviewAuthResult.Admitted(UUID.randomUUID(), "sess-1", PagesChannel.UI, true, null)
            }
        val baseReq = LivePreviewMintRequest(workspaceId, siteId, literalPageId)

        val minted = previewCommand(admitted).mint(baseReq) as LivePreviewMintOutcome.Minted
        minted.token shouldBe "tok-minted"
        minted.snapshot.bodyHash shouldBe literalDigest

        val held = previewCommand(admitted, continuityHeld = { true }).mint(baseReq) as LivePreviewMintOutcome.Refused
        held.status shouldBe 409
        held.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD

        val staleHash = previewCommand(admitted).mint(baseReq.copy(expectedBodyHash = "0".repeat(64))) as LivePreviewMintOutcome.Refused
        staleHash.status shouldBe 409

        val detailOnLiteral = previewCommand(admitted).mint(baseReq.copy(detail = "abc")) as LivePreviewMintOutcome.Refused
        detailOnLiteral.status shouldBe 400

        val badSlug =
            previewCommand(admitted).mint(LivePreviewMintRequest(workspaceId, siteId, detailPageId, detail = "BAD_SLUG!"))
        (badSlug as LivePreviewMintOutcome.Refused).status shouldBe 400

        val busy = previewCommand(admitted, mintResult = PreviewMintResult.Busy).mint(baseReq) as LivePreviewMintOutcome.Refused
        busy.status shouldBe 429

        val unavail = previewCommand(admitted, mintResult = PreviewMintResult.Unavailable).mint(baseReq) as LivePreviewMintOutcome.Refused
        unavail.status shouldBe 503

        val unauth =
            previewCommand(LivePreviewAuthorizationPort { _, _, _, _, _ -> LivePreviewAuthResult.Unauthenticated })
                .mint(baseReq) as LivePreviewMintOutcome.Refused
        unauth.status shouldBe 401

        val hidden =
            previewCommand(LivePreviewAuthorizationPort { _, _, _, _, _ -> LivePreviewAuthResult.NotVisible })
                .mint(baseReq) as LivePreviewMintOutcome.Refused
        hidden.status shouldBe 404
    }

    @Test
    fun `delivery service and preview command cover continuity pinning, render errors, and draft-visibility rules`() {
        val mixedCoord =
            mockk<PagesReadCoordinator>().also {
                every { it.read(any()) } returns
                    PagesCoordinatorReadResult.Success(
                        mapOf(
                            "a" to PagesBindingReadOutcome.Rows("a", emptyList(), false, 0),
                            "b" to PagesBindingReadOutcome.OptionalUnavailable("b", "offline"),
                            "c" to PagesBindingReadOutcome.MissingDetail("c"),
                        ),
                    )
            }
        val pinned = deliveryService(coordinator = mixedCoord, useContinuity = true)
        (pinned.renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap()) as PagesDeliveryOutcome.Refused).status shouldBe
            503
        val mixedSvc = deliveryService(coordinator = mixedCoord)
        (mixedSvc.renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap()) as PagesDeliveryOutcome.Html).status shouldBe
            200
        val badQuery = mixedSvc.renderCustomer(workspaceId, siteId, customerOrigin, "/about", mapOf("unknown_param" to listOf("x")))
        (badQuery as PagesDeliveryOutcome.Refused).status shouldBe 400

        val invalidAssetRenderer = mockk<PageRenderer>().also { every { it.render(any()) } returns RenderResult.InvalidAsset("bad") }
        val invalidAsset =
            deliveryService(renderer = invalidAssetRenderer).renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap())
        (invalidAsset as PagesDeliveryOutcome.Refused).status shouldBe 400

        val rejectedRenderer = mockk<PageRenderer>().also { every { it.render(any()) } returns RenderResult.ValueRejected("b", "f") }
        val rejected =
            deliveryService(renderer = rejectedRenderer).renderCustomer(workspaceId, siteId, customerOrigin, "/about", emptyMap())
        (rejected as PagesDeliveryOutcome.Refused).status shouldBe 500

        val admitted =
            LivePreviewAuthorizationPort { _, _, _, _, _ ->
                LivePreviewAuthResult.Admitted(UUID.randomUUID(), "sess-1", PagesChannel.UI, true, setOf("About"))
            }
        val req = LivePreviewMintRequest(workspaceId, siteId, literalPageId, requestedVersion = 1)
        (previewCommand(admitted).mint(req) as LivePreviewMintOutcome.Minted).snapshot.pageVersion shouldBe 1
        (previewCommand(admitted).mint(req.copy(requestedVersion = 99)) as LivePreviewMintOutcome.Refused).status shouldBe 404

        val narrowed =
            LivePreviewAuthorizationPort { _, _, _, _, _ ->
                LivePreviewAuthResult.Admitted(UUID.randomUUID(), "sess-1", PagesChannel.UI, true, emptySet())
            }
        (previewCommand(narrowed).mint(req) as LivePreviewMintOutcome.Refused).status shouldBe 404

        jdbc.update("UPDATE page_versions SET status = 'DRAFT', released_at = NULL, released_by = NULL WHERE object_id = ?", literalPageId)
        val noAuthor = previewCommand(admitted, authoringEnabled = false).mint(req) as LivePreviewMintOutcome.Refused
        noAuthor.status shouldBe 403
        val noDraftRead =
            LivePreviewAuthorizationPort { _, _, _, _, _ ->
                LivePreviewAuthResult.Admitted(UUID.randomUUID(), "sess-1", PagesChannel.UI, false, null)
            }
        (previewCommand(noDraftRead).mint(req) as LivePreviewMintOutcome.Refused).status shouldBe 404
    }

    @Test
    fun `verifyPreviewSnapshot enforces compiled scope, expiry, draft visibility, and plain port fallback`() {
        val svc = deliveryService()
        val snap = sampleSnapshot(literalPageId, 1, literalDigest)

        // Plain LivePreviewAuthorizationPort fallback: admitted, expired session, invisible name.
        val plainAdmit =
            LivePreviewAuthorizationPort { _, _, _, s, a ->
                LivePreviewAuthResult.Admitted(a ?: UUID.randomUUID(), s ?: "s", PagesChannel.UI, true, null, 200L)
            }
        (svc.verifyPreviewSnapshot(snap, plainAdmit, nowEpochSeconds = 150L) is LivePreviewAuthResult.Admitted) shouldBe true
        svc.verifyPreviewSnapshot(snap, plainAdmit, nowEpochSeconds = 200L) shouldBe LivePreviewAuthResult.Unauthenticated

        val hiddenName =
            LivePreviewAuthorizationPort { _, _, _, s, a ->
                LivePreviewAuthResult.Admitted(a ?: UUID.randomUUID(), s ?: "s", PagesChannel.UI, true, setOf("OtherPage"), 500L)
            }
        svc.verifyPreviewSnapshot(snap, hiddenName, nowEpochSeconds = 150L) shouldBe LivePreviewAuthResult.NotVisible

        // LivePreviewModeAuthorizationPort compiled scope path + mismatched digest.
        val modePort =
            object : LivePreviewModeAuthorizationPort {
                override fun authorize(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    sessionId: String?,
                    actorId: UUID?,
                ): LivePreviewAuthResult = LivePreviewAuthResult.RoleDenied

                override fun authorizeForMode(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    sessionId: String?,
                    actorId: UUID?,
                    recordsMode: PreviewRecordsMode,
                    requiredTypes: Set<String>,
                    requiredSources: Set<String>,
                ): LivePreviewAuthResult = LivePreviewAuthResult.RoleDenied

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
                    LivePreviewAuthResult.Admitted(actorId ?: UUID.randomUUID(), sessionId ?: "s", PagesChannel.UI, false, null)
            }
        (svc.verifyPreviewSnapshot(snap, modePort, nowEpochSeconds = 150L) is LivePreviewAuthResult.Admitted) shouldBe true
        svc.verifyPreviewSnapshot(snap.copy(bodyHash = "0".repeat(64)), modePort, nowEpochSeconds = 150L) shouldBe
            LivePreviewAuthResult.NotVisible

        // Draft page with canReadDrafts == false -> NotVisible.
        val draftId = UUID.randomUUID()
        val draftDigest = seedPage(draftId, "VerifyDraft", "/verify-draft", UUID.randomUUID())
        jdbc.update("UPDATE pages SET current_version = NULL WHERE id = ?", draftId)
        jdbc.update("UPDATE page_versions SET status = 'DRAFT', released_at = NULL, released_by = NULL WHERE object_id = ?", draftId)
        val draftSnap = sampleSnapshot(draftId, 1, draftDigest)
        svc.verifyPreviewSnapshot(draftSnap, modePort, nowEpochSeconds = 150L) shouldBe LivePreviewAuthResult.NotVisible

        // Working preview render path with workingPrincipalResolver.
        val workingSnap = snap.copy(recordsMode = PreviewRecordsMode.WORKING)
        (svc.renderPreview(workingSnap, emptyMap()) is PagesDeliveryOutcome.Html) shouldBe true
    }

    private fun deliveryService(
        maxResponseBytes: Long = 1_048_576L,
        coordinator: PagesReadCoordinator = emptyCoordinator(),
        pres: PagesPresentation = presentation,
        nanoClock: () -> Long = System::nanoTime,
        renderer: PageRenderer = Pages.renderer(),
        useContinuity: Boolean = false,
        deadlineMs: Long = 3_000L,
    ): PagesDeliveryService =
        PagesDeliveryService(
            jdbc = jdbc,
            compilation = compilation,
            compatibility = compatibility,
            coordinator = coordinator,
            renderer = renderer,
            presentation = pres,
            fingerprint = fingerprint,
            runtimeAsset = runtimeAsset,
            maxResponseBytes = maxResponseBytes,
            readLimits =
                PagesReadLimits(
                    deadlineMs = deadlineMs,
                    maxProjectedBytes = 1_048_576L,
                    maxSourceBytes = 1_048_576L,
                    parallelBindings = 2,
                ),
            continuity = if (useContinuity) continuity else null,
            nanoClock = nanoClock,
        )

    private fun emptyCoordinator(): PagesReadCoordinator =
        mockk<PagesReadCoordinator>().also {
            every { it.read(any()) } returns PagesCoordinatorReadResult.Success(emptyMap())
        }

    private fun previewCommand(
        authPort: LivePreviewAuthorizationPort,
        continuityHeld: (UUID) -> Boolean = { false },
        mintResult: PreviewMintResult? = null,
        authoringEnabled: Boolean = true,
    ): LivePreviewCommand =
        LivePreviewCommand(
            jdbc = jdbc,
            compilation = compilation,
            compatibility = compatibility,
            presentation = presentation,
            authoringEnabled = authoringEnabled,
            installationId = identity.installation,
            previewOrigin = previewOrigin,
            handoffPort =
                object : PreviewHandoffPort {
                    override fun currentGeneration(): Long = 1L

                    override fun mint(
                        snapshot: PreviewSnapshot,
                        ttlSeconds: Long,
                    ): PreviewMintResult = mintResult ?: PreviewMintResult.Minted("tok-minted", snapshot.expiresAtEpochSeconds, 1L)

                    override fun consume(
                        token: String,
                        nowEpochSeconds: Long,
                        cookieTtlSeconds: Long,
                    ): PreviewConsumeResult = PreviewConsumeResult.InvalidOrExpired

                    override fun lookupCookie(
                        cookieToken: String,
                        nowEpochSeconds: Long,
                    ): PreviewCookieResult = PreviewCookieResult.InvalidOrExpired

                    override fun isHealthy(): Boolean = true
                },
            authPort = authPort,
            continuityHeld = continuityHeld,
        )

    private fun sampleSnapshot(
        pageId: UUID,
        version: Int,
        digest: String,
    ): PreviewSnapshot =
        PreviewSnapshot(
            handoffId = UUID.randomUUID(),
            installationId = identity.installation,
            workspaceId = workspaceId,
            siteId = siteId,
            pageId = pageId,
            pageVersion = version,
            bodyHash = digest,
            actorId = UUID.randomUUID(),
            sessionId = "sess-1",
            channel = PagesChannel.UI,
            query = emptyMap(),
            positions = emptyMap(),
            detail = null,
            createdAtEpochSeconds = 100L,
            expiresAtEpochSeconds = 400L,
            recoveryGeneration = 1L,
        )

    private fun compileStored(
        pageId: UUID,
        version: Int,
    ): CompileResult.Compiled =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val saved =
                        co.datapipelines.pages
                            .PostgresDesignRepository(db, compatibility, false)
                            .find(DesignAddress(workspaceId, DesignKind.PAGE, pageId), version)!!
                    compilation.compile(db, saved.head.address, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
                        as CompileResult.Compiled
                },
            ),
        )

    private fun seedSiteAndPages() {
        val actorId = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Delivery WS')", workspaceId, "dlv-$workspaceId")
        literalDigest = seedPage(literalPageId, "About", "/about", actorId)
        detailDigest = seedPage(detailPageId, "FaqDetail", "/faq", actorId)

        jdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'community', true, 1, '{}'::jsonb, '{}'::jsonb)",
            siteId,
            workspaceId,
        )
        jdbc.update(
            "INSERT INTO site_routes(workspace_id, site_id, page_id, exposed_version, route, skeleton, active) " +
                "VALUES (?, ?, ?, 1, '/about', '/about', true)",
            workspaceId,
            siteId,
            literalPageId,
        )
        jdbc.update(
            "INSERT INTO site_routes(workspace_id, site_id, page_id, exposed_version, route, skeleton, active) " +
                "VALUES (?, ?, ?, 1, '/faq/{slug}', '/faq/{}', true)",
            workspaceId,
            siteId,
            detailPageId,
        )
        logoBytes = byteArrayOf(1, 2, 3, 4)
        logoHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(logoBytes))
        jdbc.update(
            "INSERT INTO site_assets(site_id, asset_hash, media_type, bytes, byte_count) VALUES (?, ?, 'image/png', ?, ?)",
            siteId,
            logoHash,
            logoBytes,
            logoBytes.size.toLong(),
        )
        jdbc.update(
            "INSERT INTO site_release_assets(site_id, asset_hash, page_id, exposed_version, branding_revision) VALUES (?, ?, ?, 1, NULL)",
            siteId,
            logoHash,
            literalPageId,
        )
    }

    private fun seedPage(
        pageId: UUID,
        name: String,
        route: String,
        actorId: UUID,
    ): String {
        val json =
            """
            {"name":"$name","site":"community","route":"$route","title":"$name",
             "metadata":{"description":"Desc","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Delivery Heading"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()
        val compiled =
            checkNotNull(
                jdbc.execute(
                    ConnectionCallback { db ->
                        compilation.compile(
                            db,
                            DesignAddress(workspaceId, DesignKind.PAGE, pageId),
                            DesignOperation.VALIDATE,
                            BodyOrigin.SUBMITTED,
                            json.toByteArray(Charsets.UTF_8),
                        ) as CompileResult.Compiled
                    },
                ),
            )
        jdbc.update(
            "INSERT INTO pages(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
            pageId,
            workspaceId,
            name,
        )
        jdbc.update(
            """
            INSERT INTO page_versions(
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            """.trimIndent(),
            workspaceId,
            pageId,
            compiled.design.canonical.toString(Charsets.UTF_8),
            compiled.design.digest,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE pages SET current_version = 1 WHERE id = ?", pageId)
        return compiled.design.digest
    }

    @Test
    fun `loadSiteAsset serves bundled logo on active site, refuses suspended workspace, and loads exposure grants`() {
        val svc = deliveryService()
        co.datapipelines.pages.Pages
            .bundledLogoPng("0".repeat(64)) shouldBe null

        val probeClass = Class.forName("co.datapipelines.components.BundledLogo")
        val png = probeClass.getMethod("getPng").invoke(probeClass.getField("INSTANCE").get(null))
        val sha = png.javaClass.getMethod("getSha256Hex").invoke(png) as String

        val active = svc.loadSiteAsset(siteId, sha)
        (active != null && active.mediaType == "image/png" && active.bytes.isNotEmpty()) shouldBe true

        val dsIdObj = UUID.randomUUID()
        val dsIdArr = UUID.randomUUID()
        val shapeId = seedReleasedShape("grant-shape")
        jdbc.update(
            """
            INSERT INTO site_exposure_grants(
                workspace_id, site_id, grant_id, sources_json, binding_id,
                shape_id, shape_version, fields_json, pipeline_pin_json,
                predicate_json, audience, enabled, revision
            ) VALUES
                (?, ?, ?, ?::jsonb, NULL, ?, 1, '["name"]'::jsonb, NULL, '{}'::jsonb, 'public', true, 1),
                (?, ?, ?, ?::jsonb, NULL, ?, 1, '["name"]'::jsonb, NULL, '{}'::jsonb, 'public', true, 1)
            """.trimIndent(),
            workspaceId,
            siteId,
            UUID.randomUUID(),
            """{"primary_db":"$dsIdObj"}""",
            shapeId,
            workspaceId,
            siteId,
            UUID.randomUUID(),
            """[{"name":"secondary_db","incarnation_id":"$dsIdArr"}]""",
            shapeId,
        )
        val approved = PagesDeliveryServiceSupport.loadApprovedPipelineSources(jdbc, workspaceId, siteId)
        approved["primary_db"] shouldBe dsIdObj
        approved["secondary_db"] shouldBe dsIdArr

        jdbc.update("UPDATE workspaces SET deactivated_at = now() WHERE id = ?", workspaceId)
        try {
            svc.loadSiteAsset(siteId, sha) shouldBe null
        } finally {
            jdbc.update("UPDATE workspaces SET deactivated_at = NULL WHERE id = ?", workspaceId)
        }
    }

    private fun seedReleasedShape(name: String): UUID {
        val shapeId = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO shapes(id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
            shapeId,
            workspaceId,
            name,
        )
        jdbc.update(
            """
            INSERT INTO shape_versions(
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            ) VALUES (?, ?, 1, 'RELEASED', 1, '{}'::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            """.trimIndent(),
            workspaceId,
            shapeId,
            "c".repeat(64),
            actorId,
            actorId,
        )
        jdbc.update("UPDATE shapes SET current_version = 1 WHERE id = ?", shapeId)
        return shapeId
    }

    @Test
    fun `readSingleRecordBinding maps rows, optional failures, missing shapes, and exceptions`() {
        seedReleasedShape("article-shape")
        val desc = sampleRecordBinding("article-shape")
        val query =
            co.datapipelines.pages.LiveQueryValidationResult
                .Valid(emptyMap(), mapOf("articles" to 1))
        val editorial = mockk<EditorialRecordService>()
        val row =
            co.datapipelines.pages.RecordBindingRow(
                UUID.randomUUID(),
                "hello",
                mapOf(
                    "title" to
                        co.datapipelines.pages.PagesValue
                            .Text("Hello"),
                ),
            )
        io.mockk.every { editorial.readPublicBinding(any(), any(), any(), any(), any(), any()) } returnsMany
            listOf(
                co.datapipelines.pages.RecordBindingResult(listOf(row), true, 10L, 10L),
                co.datapipelines.pages.RecordBindingResult(emptyList(), false, 0L, 0L, optionalBindingFailed = true),
            )
        val out = linkedMapOf<String, co.datapipelines.pages.BindingValues>()
        val call = { d: co.datapipelines.pages.RecordBindingDescriptor ->
            PagesDeliveryServiceSupport.readSingleRecordBinding(
                jdbc,
                editorial,
                PagesReadLimits(),
                workspaceId,
                siteId,
                d,
                query,
                co.datapipelines.pages.ReadPurpose.SITE_READ,
                out,
            )
        }
        call(desc) shouldBe null
        (out["articles"] as co.datapipelines.pages.BindingValues.Rows).hasNext shouldBe true
        call(desc) shouldBe null
        out["articles"] shouldBe co.datapipelines.pages.BindingValues.Unavailable
        call(sampleRecordBinding("missing-shape"))?.status shouldBe 404

        io.mockk.every { editorial.readPublicBinding(any(), any(), any(), any(), any(), any()) } throws
            co.datapipelines.typesystem.DatapipelinesException(co.datapipelines.pages.PagesErrorCodes.PAGE_UNAVAILABLE, "busy")
        call(desc)?.status shouldBe 503

        // ContentStoreBusyException preserves 429 + retryAfterSeconds=1;
        // optional PAGE_BINDING_INVALID degrades only with budget/time remaining.
        io.mockk.every { editorial.readPublicBinding(any(), any(), any(), any(), any(), any()) } throws
            co.datapipelines.pages.ContentStoreBusyException(1L, "pool saturated")
        val busyRefusal = call(desc)
        busyRefusal?.status shouldBe 429
        busyRefusal?.retryAfterSeconds shouldBe 1

        io.mockk.every { editorial.readPublicBinding(any(), any(), any(), any(), any(), any()) } throws
            co.datapipelines.typesystem.DatapipelinesException(co.datapipelines.pages.PagesErrorCodes.PAGE_BINDING_INVALID, "bad row")
        call(desc.copy(required = false)) shouldBe null
        out["articles"] shouldBe co.datapipelines.pages.BindingValues.Unavailable
    }

    @Test
    fun `two record bindings share cumulative projected-byte budget including lookahead, optional overflow, and fragment isolation`() {
        PagesDeliveryBudgetAssertions.verifyTwoRecordBudgetAndFragmentIsolation(root)
    }

    @Test
    fun `mixed pipeline and record bindings share cumulative projected-byte budget in both orders`() {
        PagesDeliveryBudgetAssertions.verifyMixedPipelineAndRecordBudget(root)
    }

    @Test
    fun `optional record prefix is charged before a pipeline sibling on source and cardinality failures`() {
        PagesDeliveryBudgetAssertions.verifyOptionalPrefix(root)
    }

    @Test
    fun `first-read deadline expiry cancels active Postgres query and prevents subsequent binding starts with 503 and clean recovery`() {
        PagesDeliveryBudgetAssertions.verifyDeadlineCancellationAndRecovery(root)
    }

    private fun sampleRecordBinding(shapeName: String): co.datapipelines.pages.RecordBindingDescriptor =
        co.datapipelines.pages.RecordBindingDescriptor(
            id = "articles",
            recordType = "article",
            shapePin = co.datapipelines.pages.DesignPin("shape", shapeName, 1, true, "c".repeat(64)),
            publicFields =
                listOf(co.datapipelines.pages.PagesField("title", "Title", co.datapipelines.pages.PagesType.STRING, nullable = false)),
            many = true,
            required = true,
            pageSize = 5,
            slugParameter = null,
        )
}
