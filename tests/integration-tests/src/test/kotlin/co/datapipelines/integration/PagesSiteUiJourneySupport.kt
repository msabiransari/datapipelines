package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.WriteSurface
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.ExtractableResponse
import io.restassured.response.Response
import java.sql.DriverManager
import java.util.UUID
import kotlin.reflect.full.primaryConstructor

/**
 * Group 3 (`#1354-r2.8`) rendered-HTML HTTP navigation & Peer B System JSON readback parity walk:
 * parses actual rendered links, no-JS GET launchers, and `<form action>` targets from `/pages-admin/{ws}/sites`
 * across create, 2-key CRUD + no-op + delete-1 (`policies`, `editor_shapes`, `grants`), `Open records` link,
 * unexposed page `activate`, same-name source replacement & `B:269` renewal, `B:530` `diagnostics_pending=true`,
 * invalid setting & held reconcile error redisplay, and `B:531`/`B:324` disable/origin-remove/store-detach rollback.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesSiteUiJourneySupport {
    private val mapper = ObjectMapper()

    @Suppress("LongMethod")
    fun verifyRenderedHtmlSiteJourneyAndParity(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val itemDb = "dp_sj_$tag"
        val dsName = "sj_pg_$tag"
        val pipeName = "sj/items"
        try {
            seedPipelineAndDatasource(c, itemDb, dsName, pipeName)

            // 1. Start from GET /pages-admin/{ws}/sites -> follow rendered /sites/new link -> CSRF POST creating sibling site!
            val sitesListHtml = getHtml(c.portA, "/pages-admin/${c.wsA}/sites", c.adminJwt)
            sitesListHtml shouldContain "/pages-admin/${c.wsA}/sites/new"
            sitesListHtml shouldContain "/pages-admin/${c.wsA}/sites/${c.siteA}"
            val newFormHtml = getHtml(c.portA, "/pages-admin/${c.wsA}/sites/new", c.adminJwt)
            val newAction = extractFormAction(newFormHtml)
            newAction shouldBe "/pages-admin/${c.wsA}/sites"
            val createSibling =
                postForm(c.portA, newAction, mapOf("name" to "sibling-zero"), c.adminJwt)
            createSibling.statusCode() shouldBe 303
            val siblingSiteId = UUID.fromString(createSibling.header("Location").substringAfterLast("/"))

            // 2. Policies on siteA via rendered no-JS GET launcher: create 2 keys, pre-populated edit, no-op, delete 1!
            verifyKeyedPoliciesViaRenderedHtml(c)

            // 3. Editor shapes via rendered no-JS GET launcher: create 2nd key ('guide'), follow Open records, no-op, delete 'guide'!
            verifyEditorShapesViaRenderedHtml(c)

            // 4. Grants via rendered no-JS GET launcher: create 2 keys (pipeline + record), pre-populated no-op, delete record grant,
            //    replace same-name datasource -> data-grant-source-current="false" -> B:269 remove + reapprove -> "true"!
            val pipeGrantId = verifyGrantsAndReplacementViaRenderedHtml(c, dsName, pipeName)

            // 5. Unexposed released workspace page -> follow rendered activate link -> exposed in HTML & Peer B JSON!
            verifyUnexposedPageActivateViaRenderedHtml(c)

            // 6. B:530 diagnostics_pending=true when certification register is unreadable; sibling site with 0 sources stays 200!
            verifyDiagnosticsPendingCompactReceipt(c, siblingSiteId)

            // 7. Invalid setting redisplay (400/409 pages/site-setting-form) & held reconcile redisplay (via site-held.html)!
            verifyErrorRedisplayAndHeldReconcileUi(c)

            // 8. B:531 & B:324: disable -> reserved site name 409 -> remove origin -> store detach 409 (retained record/mapping) ->
            //    incompatible store attach 409 rollback -> clear mappings/records -> clean store removal + sibling readbacks!
            verifyDisableOriginAndStoreDetachRollback(c, siblingSiteId, pipeGrantId)
        } finally {
            runCatching {
                DriverManager.getConnection(c.postgres.jdbcUrl, c.postgres.username, c.postgres.password).use { conn ->
                    conn.createStatement().use { it.execute("""DROP DATABASE IF EXISTS "$itemDb" WITH (FORCE)""") }
                }
            }
        }
    }

    private fun verifyKeyedPoliciesViaRenderedHtml(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val sitePath = "/pages-admin/${c.wsA}/sites/${c.siteA}"
        val detailHtml = getHtml(c.portA, sitePath, c.adminJwt)
        detailHtml shouldContain "data-site-open-policy"

        // Follow no-JS GET launcher for policy #1 ('public-directory') and #2 ('member-portal').
        for ((polKey, polMode) in listOf("public-directory" to "public", "member-portal" to "public")) {
            val editPath = followLauncher(c.portA, sitePath, "policy", polKey, c.adminJwt)
            val formHtml = getHtml(c.portA, editPath, c.adminJwt)
            val action = extractFormAction(formHtml)
            val rev = extractInputValue(formHtml, "expected_revision")
            postForm(c.portA, action, mapOf("expected_revision" to rev, "mode" to polMode), c.adminJwt).statusCode() shouldBe 303
        }
        val revAfterTwo = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val afterTwoHtml = getHtml(c.portA, sitePath, c.adminJwt)
        afterTwoHtml shouldContain """data-site-policy="public-directory""""
        afterTwoHtml shouldContain """data-site-policy="member-portal""""

        // Pre-populated edit + no-op save leaves revision unchanged!
        val editPol1 = extractHref(afterTwoHtml, "/policies/public-directory/edit")
        val editHtml = getHtml(c.portA, editPol1, c.adminJwt)
        extractInputValue(editHtml, "mode") shouldBe "public"
        extractInputValue(editHtml, "expected_revision").toLong() shouldBe revAfterTwo
        postForm(c.portA, extractFormAction(editHtml), mapOf("expected_revision" to revAfterTwo.toString(), "mode" to "public"), c.adminJwt)
            .statusCode() shouldBe 303
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revAfterTwo

        // Delete 'member-portal' (remove=true) -> survives 'public-directory' in rendered HTML AND Peer B JSON!
        val editPol2 = extractHref(afterTwoHtml, "/policies/member-portal/edit")
        val delFormHtml = getHtml(c.portA, editPol2, c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(delFormHtml),
            mapOf("expected_revision" to extractInputValue(delFormHtml, "expected_revision"), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        val postDelHtml = getHtml(c.portA, sitePath, c.adminJwt)
        postDelHtml shouldContain """data-site-policy="public-directory""""
        postDelHtml shouldNotContain """data-site-policy="member-portal""""
        val peerBJson =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        peerBJson.path("settings").path("policies").has("public-directory") shouldBe true
        peerBJson.path("settings").path("policies").has("member-portal") shouldBe false
    }

    private fun verifyEditorShapesViaRenderedHtml(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val sitePath = "/pages-admin/${c.wsA}/sites/${c.siteA}"
        val detailHtml = getHtml(c.portA, sitePath, c.adminJwt)
        detailHtml shouldContain "data-site-open-editor-shape"
        // 'faq' is already mapped; add 2nd mapping 'guide' via rendered no-JS launcher!
        val editGuide = followLauncher(c.portA, sitePath, "editor-shape", "guide", c.adminJwt)
        val guideForm = getHtml(c.portA, editGuide, c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(guideForm),
            mapOf("expected_revision" to extractInputValue(guideForm, "expected_revision"), "shape" to "PeerFaq@1"),
            c.adminJwt,
        ).statusCode() shouldBe 303

        val twoShapesHtml = getHtml(c.portA, sitePath, c.adminJwt)
        twoShapesHtml shouldContain """data-site-editor-shape="faq""""
        twoShapesHtml shouldContain """data-site-editor-shape="guide""""

        // Follow rendered Open records link for 'faq' -> 200!
        val openRecordsHref = extractHref(twoShapesHtml, "/types/faq/records")
        getHtml(c.portA, openRecordsHref, c.adminJwt) shouldContain "data-pages-records-list"

        // Pre-populated edit + no-op save on 'guide', then remove 'guide' keeping 'faq' intact!
        val guideEditHtml = getHtml(c.portA, extractHref(twoShapesHtml, "/editor-shapes/guide/edit"), c.adminJwt)
        extractInputValue(guideEditHtml, "shape") shouldBe "PeerFaq@1"
        val revBeforeNoop = extractInputValue(guideEditHtml, "expected_revision").toLong()
        postForm(
            c.portA,
            extractFormAction(guideEditHtml),
            mapOf("expected_revision" to revBeforeNoop.toString(), "shape" to "PeerFaq@1"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revBeforeNoop

        postForm(
            c.portA,
            extractFormAction(guideEditHtml),
            mapOf("expected_revision" to revBeforeNoop.toString(), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        val afterDelHtml = getHtml(c.portA, sitePath, c.adminJwt)
        afterDelHtml shouldContain """data-site-editor-shape="faq""""
        afterDelHtml shouldNotContain """data-site-editor-shape="guide""""
        val peerBJson =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        peerBJson.path("settings").path("editor_shapes").has("faq") shouldBe true
        peerBJson.path("settings").path("editor_shapes").has("guide") shouldBe false
    }

    @Suppress("LongMethod")
    private fun verifyGrantsAndReplacementViaRenderedHtml(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        dsName: String,
        pipeName: String,
    ): UUID {
        val sitePath = "/pages-admin/${c.wsA}/sites/${c.siteA}"
        val detailHtml = getHtml(c.portA, sitePath, c.adminJwt)
        detailHtml shouldContain "data-site-open-grant"
        val gPipeId = UUID.randomUUID()
        val gRecId = UUID.randomUUID()

        val pipeGrantJson =
            """{"source":"$pipeName@1","datasources":["$dsName"],"shape":"PeerFaq@1",""" +
                """"fields":["title"],"predicate":"all","audience":"public","enabled":true}"""
        val recGrantJson =
            """{"source":"faq","store_binding_id":"${c.bindingA}","shape":"PeerFaq@1",""" +
                """"fields":["title"],"predicate":"published_records","audience":"public","enabled":true}"""

        for ((gid, payload) in listOf(gPipeId to pipeGrantJson, gRecId to recGrantJson)) {
            val editPath = followLauncher(c.portA, sitePath, "grant", gid.toString(), c.adminJwt)
            val formHtml = getHtml(c.portA, editPath, c.adminJwt)
            postForm(
                c.portA,
                extractFormAction(formHtml),
                mapOf("expected_revision" to extractInputValue(formHtml, "expected_revision"), "value" to payload),
                c.adminJwt,
            ).statusCode() shouldBe 303
        }
        val twoGrantsHtml = getHtml(c.portA, sitePath, c.adminJwt)
        twoGrantsHtml shouldContain """data-site-grant="$gPipeId""""
        twoGrantsHtml shouldContain """data-site-grant="$gRecId""""

        // Pre-populated grant edit + no-op save (source_current stripped cleanly!) leaves revision unchanged!
        val editRecHref = extractHref(twoGrantsHtml, "/grants/$gRecId/edit")
        val recEditHtml = getHtml(c.portA, editRecHref, c.adminJwt)
        val prePopulatedValue = extractTextareaValue(recEditHtml, "value")
        prePopulatedValue shouldContain "\"source\":\"faq\""
        prePopulatedValue shouldNotContain "source_current"
        val revNoop = extractInputValue(recEditHtml, "expected_revision").toLong()
        postForm(
            c.portA,
            extractFormAction(recEditHtml),
            mapOf("expected_revision" to revNoop.toString(), "value" to prePopulatedValue),
            c.adminJwt,
        ).statusCode() shouldBe 303
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revNoop

        // Delete record grant (remove=true) -> pipeline grant survives in HTML & Peer B JSON!
        postForm(
            c.portA,
            extractFormAction(recEditHtml),
            mapOf("expected_revision" to revNoop.toString(), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        val oneGrantHtml = getHtml(c.portA, sitePath, c.adminJwt)
        oneGrantHtml shouldContain """data-site-grant="$gPipeId""""
        oneGrantHtml shouldContain """data-grant-source-current="true""""
        oneGrantHtml shouldNotContain """data-site-grant="$gRecId""""

        // Same-name datasource replacement flips rendered data-grant-source-current="false" & Peer B JSON source_current=false!
        val newInc = UUID.randomUUID()
        c.jdbc.update("UPDATE datasources SET incarnation_id = ?, generation = generation + 1 WHERE name = ?", newInc, dsName)
        val newGen = c.jdbc.queryForObject("SELECT generation FROM datasources WHERE name = ?", Long::class.java, dsName) ?: 2L
        insertCertAsOwner(c, newInc, newGen, "sj-replaced")

        val staleHtml = getHtml(c.portA, sitePath, c.adminJwt)
        staleHtml shouldContain """data-site-grant="$gPipeId" data-grant-source-current="false""""
        val stalePeerB =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        stalePeerB
            .path("settings")
            .path("grants")
            .path(gPipeId.toString())
            .path("source_current")
            .asBoolean() shouldBe false

        // B:269 renewal via rendered Edit link: remove stale grant -> approve replacement via rendered launcher -> source_current=true!
        val staleEditHtml = getHtml(c.portA, extractHref(staleHtml, "/grants/$gPipeId/edit"), c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(staleEditHtml),
            mapOf("expected_revision" to extractInputValue(staleEditHtml, "expected_revision"), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303

        val renewedGrantId = UUID.randomUUID()
        val renewEditPath = followLauncher(c.portA, sitePath, "grant", renewedGrantId.toString(), c.adminJwt)
        val renewFormHtml = getHtml(c.portA, renewEditPath, c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(renewFormHtml),
            mapOf("expected_revision" to extractInputValue(renewFormHtml, "expected_revision"), "value" to pipeGrantJson),
            c.adminJwt,
        ).statusCode() shouldBe 303
        val renewedHtml = getHtml(c.portA, sitePath, c.adminJwt)
        renewedHtml shouldContain """data-site-grant="$renewedGrantId" data-grant-source-current="true""""
        val renewedPeerB =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        renewedPeerB
            .path("settings")
            .path("grants")
            .path(renewedGrantId.toString())
            .path("source_current")
            .asBoolean() shouldBe true
        return renewedGrantId
    }

    private fun verifyUnexposedPageActivateViaRenderedHtml(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val sitePath = "/pages-admin/${c.wsA}/sites/${c.siteA}"
        val created =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages",
                """{"body":${PagesTwoPeerEnrolledRig.pageJson("SiteActPage1354", "/site-act-1354")}}""",
                c.authorJwt,
            )
        created.statusCode() shouldBe 201
        val d = mapper.readTree(created.asString()).path("data")
        val pageId = d.path("id").asText()
        PagesTwoPeerEnrolledRig
            .postSys(
                c.portA,
                c.wsA,
                "/pages/$pageId/release",
                """{"version":1,"expected_hash":"${d.path(
                    "hash",
                ).asText()}","expected_revision":${d.path("revision").asLong()},"expose_first":false}""",
                c.authorJwt,
            ).statusCode() shouldBe 200

        // Unexposed released workspace page appears in site-detail.html with rendered activate link!
        val detailHtml = getHtml(c.portA, sitePath, c.adminJwt)
        detailHtml shouldContain """data-site-unexposed-page="$pageId""""
        val activateHref = extractHref(detailHtml, "/pages/$pageId/activate?version=1")
        val confirmHtml = getHtml(c.portA, activateHref, c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(confirmHtml),
            mapOf(
                "version" to extractInputValue(confirmHtml, "version"),
                "expected_revision" to extractInputValue(confirmHtml, "expected_revision"),
            ),
            c.adminJwt,
        ).statusCode() shouldBe 303

        val exposedHtml = getHtml(c.portA, sitePath, c.adminJwt)
        exposedHtml shouldContain """data-site-page="$pageId""""
        val peerBJson =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        peerBJson.path("pages").any { it.path("page_id").asText() == pageId && it.path("exposed_version").asInt() == 1 } shouldBe true
    }

    private fun verifyDiagnosticsPendingCompactReceipt(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        siblingSiteId: UUID,
    ) {
        // Temporarily make public.pages_source_certifications unreadable by renaming it in a controlled owner txn?
        // Even cleaner: rename table during the check and restore in finally!
        DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use {
                it.execute(
                    "ALTER TABLE public.pages_source_certifications RENAME TO pages_source_certifications_paused",
                )
            }
        }
        try {
            // Admissible PUT on siteA (which has a persistent pipeline grant) returns 200 compact receipt with diagnostics_pending=true!
            val rev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
            val compactPut =
                PagesTwoPeerEnrolledRig.putSys(
                    c.portA,
                    c.wsA,
                    "/sites/${c.siteA}/policies/diag-pend",
                    """{"expected_revision":$rev,"value":{"mode":"public"}}""",
                    c.adminJwt,
                )
            compactPut.statusCode() shouldBe 200
            val compactData = mapper.readTree(compactPut.asString()).path("data")
            compactData.path("diagnostics_pending").asBoolean() shouldBe true
            compactData.path("revision").asLong() shouldBe rev + 1L

            // Ordinary GET /sites/{siteA} returns 503 page.unavailable while register is unavailable!
            PagesTwoPeerEnrolledRig.getSys(c.portA, c.wsA, "/sites/${c.siteA}", c.adminJwt).statusCode() shouldBe 503

            // Sibling site with 0 persistent sources STILL returns 200 with 0 register lookups!
            PagesTwoPeerEnrolledRig.getSys(c.portA, c.wsA, "/sites/$siblingSiteId", c.adminJwt).statusCode() shouldBe 200
        } finally {
            DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
                conn.createStatement().use {
                    it.execute(
                        "ALTER TABLE public.pages_source_certifications_paused RENAME TO pages_source_certifications",
                    )
                }
            }
        }
        // Restored -> ordinary GET returns 200 again!
        PagesTwoPeerEnrolledRig.getSys(c.portA, c.wsA, "/sites/${c.siteA}", c.adminJwt).statusCode() shouldBe 200
    }

    @Suppress("LongMethod")
    private fun verifyErrorRedisplayAndHeldReconcileUi(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val sitePath = "/pages-admin/${c.wsA}/sites/${c.siteA}"
        val rev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)

        // (a) Invalid setting over real HTTP redisplays pages/site-setting-form with submitted input & data-error-code!
        val badOrigin =
            postForm(
                c.portA,
                "$sitePath/origin/save",
                mapOf("expected_revision" to rev.toString(), "value" to "http://insecure.invalid/path"),
                c.adminJwt,
            )
        badOrigin.statusCode() shouldBe 400
        badOrigin.asString() shouldContain "data-pages-site-setting-form"
        badOrigin.asString() shouldContain "http://insecure.invalid/path"
        badOrigin.asString() shouldContain "data-error-code"

        // (b) Hold workspace -> GET site detail renders site-held.html with <a href=".../reconcile">
        // -> invalid reconcile POST redisplays pages/site-reconcile -> settle!
        val custodyAuth = WorkspaceAuthority(DirectoryWitness(c.witnessDir, c.witnessIdentity))
        val scope = ContinuityScope(c.installationId, c.wsA)
        val held = custodyAuth.close(custodyAuth.observe(scope))
        held.state shouldBe WorkspacePrefix.State.HELD
        val markers = requireNotNull(held.markers)
        val participants =
            buildList {
                add(ReportParticipant("metadata", null, 0L, true))
                markers.metadata.store?.let { add(ReportParticipant("content", it.bindingId, it.generation, true)) }
            }
        val evidenceId = UUID.randomUUID()
        val custody = DirectoryCustodyExtension(c.witnessDir, c.witnessIdentity)
        custody.recordReport(
            RecordReportRequest(
                expectedHead = DirectoryWitness(c.witnessDir, c.witnessIdentity).read().head,
                evidenceId = evidenceId,
                workspaceId = c.wsA,
                holdGeneration = requireNotNull(held.holdGeneration),
                holdPosition = requireNotNull(held.position),
                markers = markers,
                participants = participants,
                manifestDigest = PagesHostDispatchBudgetSeeding.sha256Hex("sj-hold".toByteArray()),
            ),
        )
        PagesTwoPeerEnrolledRig.setReconcileDecision { co.datapipelines.application.pages.ReconcileAuthority.Decision.ADMINISTRATOR }
        try {
            val heldHtml = getHtml(c.portA, sitePath, c.adminJwt)
            heldHtml shouldContain "data-pages-site-held"
            val reconcileHref = extractHref(heldHtml, "/reconcile")
            val reconcileFormHtml = getHtml(c.portA, reconcileHref, c.adminJwt)
            reconcileFormHtml shouldContain "data-pages-site-reconcile"

            // Invalid evidence_id redisplays pages/site-reconcile with submitted value & data-error-code!
            val badRec =
                postForm(
                    c.portA,
                    extractFormAction(reconcileFormHtml),
                    mapOf("expected_revision" to rev.toString(), "evidence_id" to "not-a-uuid"),
                    c.adminJwt,
                )
            badRec.statusCode() shouldBe 400
            badRec.asString() shouldContain "data-pages-site-reconcile"
            badRec.asString() shouldContain "not-a-uuid"
            badRec.asString() shouldContain "data-error-code"

            // Valid reconcile lifts hold and redirects 303 back to site detail!
            postForm(
                c.portA,
                extractFormAction(reconcileFormHtml),
                mapOf("expected_revision" to rev.toString(), "evidence_id" to evidenceId.toString()),
                c.adminJwt,
            ).statusCode() shouldBe 303
        } finally {
            PagesTwoPeerEnrolledRig.setReconcileDecision { co.datapipelines.application.pages.ReconcileAuthority.Decision.UNAVAILABLE }
        }
    }

    @Suppress("LongMethod")
    private fun verifyDisableOriginAndStoreDetachRollback(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        siblingSiteId: UUID,
        pipeGrantId: UUID,
    ) {
        val sitePath = "/pages-admin/${c.wsA}/sites/${c.siteA}"
        val sibRevBefore = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, siblingSiteId)

        // Seed 1 retained editorial record so B:324 store detach refusal is proven!
        val recResp =
            given()
                .port(c.portA)
                .asSession(c.authorJwt)
                .header("Idempotency-Key", "sj-retain-1")
                .contentType(ContentType.JSON)
                .body("""{"slug":"sj-retain","shape_version":"PeerFaq@1","values":{"title":"Retain"}}""")
                .post("/api/system/v1/workspaces/${c.wsA}/sites/${c.siteA}/types/faq/records")
                .then()
                .extract()
        recResp.statusCode() shouldBe 201

        // 1. Disable site via rendered enabled form (enabled=false) & verify reserved site name POST /sites refuses 409!
        val enEdit = getHtml(c.portA, "$sitePath/enabled/edit", c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(enEdit),
            mapOf("expected_revision" to extractInputValue(enEdit, "expected_revision"), "value" to "false"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        PagesTwoPeerEnrolledRig.postSys(c.portA, c.wsA, "/sites", """{"name":"community"}""", c.adminJwt).statusCode() shouldBe 409

        // 2. Remove origin via rendered origin form (remove=true) ->
        // cleared origin, exposures & grants, +1 revision, sibling settings intact!
        val origEdit = getHtml(c.portA, "$sitePath/origin/edit", c.adminJwt)
        val revBeforeOrig = extractInputValue(origEdit, "expected_revision").toLong()
        postForm(
            c.portA,
            extractFormAction(origEdit),
            mapOf("expected_revision" to revBeforeOrig.toString(), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revBeforeOrig + 1L
        val afterOrigPeerB =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        afterOrigPeerB.path("origin").let { it.isMissingNode || it.isNull } shouldBe true
        afterOrigPeerB.path("pages").isEmpty shouldBe true
        afterOrigPeerB.path("settings").path("grants").has(pipeGrantId.toString()) shouldBe false
        afterOrigPeerB.path("settings").path("policies").has("public-directory") shouldBe true
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, siblingSiteId) shouldBe sibRevBefore

        // 3. B:324 store detach refuses 409 page.conflict while retained record/editor mapping exists!
        val storeEdit = getHtml(c.portA, "$sitePath/store/edit", c.adminJwt)
        val revBeforeStore = extractInputValue(storeEdit, "expected_revision").toLong()
        val refuseDetach =
            postForm(
                c.portA,
                extractFormAction(storeEdit),
                mapOf("expected_revision" to revBeforeStore.toString(), "remove" to "true"),
                c.adminJwt,
            )
        refuseDetach.statusCode() shouldBe 409
        refuseDetach.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revBeforeStore

        // 4. B:324 sibling-marker mismatch attach on siblingSiteId refuses 409 page.incompatible cleanly and rolls back!
        val dbName = c.dbUrl.substringAfterLast("/")
        val storeMeta =
            c.jdbc.queryForMap(
                "SELECT cs.binding_id, cs.schema_name FROM sites s JOIN site_content_stores cs " +
                    "ON cs.workspace_id = s.workspace_id AND cs.binding_id = s.binding_id WHERE s.id = ?",
                c.siteA,
            )
        val activeBindingId = storeMeta["binding_id"] as UUID
        val schema = storeMeta["schema_name"] as String
        val sibStoreEdit = getHtml(c.portA, "/pages-admin/${c.wsA}/sites/$siblingSiteId/store/edit", c.adminJwt)
        val sibStoreJson =
            """{"binding_id":"$activeBindingId","host":"${c.postgres.host}","port":${c.postgres.firstMappedPort},""" +
                """"database":"$dbName","schema":"$schema","reader_secret_ref":"r1","writer_secret_ref":"w1"}"""
        DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use {
                it.execute("""UPDATE "$schema".content_store_state SET committed_sequence = committed_sequence + 1""")
            }
        }
        try {
            val incompat =
                postForm(
                    c.portA,
                    extractFormAction(sibStoreEdit),
                    mapOf("expected_revision" to sibRevBefore.toString(), "value" to sibStoreJson),
                    c.adminJwt,
                )
            io.kotest.assertions.withClue(incompat.asString()) {
                incompat.statusCode() shouldBe 409
                incompat.asString() shouldContain PagesErrorCodes.PAGE_INCOMPATIBLE
            }
            PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, siblingSiteId) shouldBe sibRevBefore
            PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe revBeforeStore
        } finally {
            DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
                conn.createStatement().use {
                    it.execute("""UPDATE "$schema".content_store_state SET committed_sequence = committed_sequence - 1""")
                }
            }
        }

        // 5. Clear retained records & editor mapping -> remove store cleanly via rendered form -> Peer B JSON + HTML agree!
        DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use {
                it.execute(
                    """TRUNCATE TABLE "$schema".published_content_records, "$schema".content_record_revisions, """ +
                        """"$schema".content_create_requests, "$schema".content_records CASCADE""",
                )
            }
        }
        val faqEdit = getHtml(c.portA, "$sitePath/editor-shapes/faq/edit", c.adminJwt)
        postForm(
            c.portA,
            extractFormAction(faqEdit),
            mapOf("expected_revision" to extractInputValue(faqEdit, "expected_revision"), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303

        val storeEditClean = getHtml(c.portA, "$sitePath/store/edit", c.adminJwt)
        val revBeforeCleanDetach = extractInputValue(storeEditClean, "expected_revision").toLong()
        postForm(
            c.portA,
            extractFormAction(storeEditClean),
            mapOf("expected_revision" to revBeforeCleanDetach.toString(), "remove" to "true"),
            c.adminJwt,
        ).statusCode() shouldBe 303
        val afterDetachPeerB =
            mapper
                .readTree(
                    PagesTwoPeerEnrolledRig.getSys(c.portB, c.wsA, "/sites/${c.siteA}", c.adminJwt).asString(),
                ).path("data")
        afterDetachPeerB.path("settings").path("store_binding_id").let { it.isMissingNode || it.isNull } shouldBe true
        afterDetachPeerB.path("settings").path("policies").has("public-directory") shouldBe true
        afterDetachPeerB.path("settings").path("editor_shapes").isEmpty shouldBe true
        getHtml(c.portB, sitePath, c.adminJwt) shouldContain "public-directory"
        PagesTwoPeerEnrolledRig.postSys(c.portA, c.wsA, "/sites", """{"name":"community"}""", c.adminJwt).statusCode() shouldBe 409
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, siblingSiteId) shouldBe sibRevBefore
    }

    private fun followLauncher(
        port: Int,
        sitePath: String,
        kind: String,
        key: String,
        jwt: String,
    ): String {
        val resp =
            given()
                .port(port)
                .asSession(jwt)
                .redirects()
                .follow(false)
                .queryParam("open_kind", kind)
                .queryParam("open_key", key)
                .get(sitePath)
                .then()
                .extract()
        resp.statusCode() shouldBe 303
        return requireNotNull(resp.header("Location"))
    }

    private fun getHtml(
        port: Int,
        path: String,
        jwt: String,
    ): String {
        val resp =
            given()
                .port(port)
                .asSession(jwt)
                .get(path)
                .then()
                .extract()
        resp.statusCode() shouldBe 200
        return resp.asString()
    }

    private fun postForm(
        port: Int,
        path: String,
        params: Map<String, String>,
        jwt: String,
    ): ExtractableResponse<Response> {
        val req =
            given()
                .port(port)
                .asSession(jwt)
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
        for ((k, v) in params) req.formParam(k, v)
        return req.post(path).then().extract()
    }

    private fun extractFormAction(html: String): String {
        val m =
            Regex("""<form\b[^>]*method="post"[^>]*action="([^"]+)"""").find(html)
                ?: Regex("""<form\b[^>]*action="([^"]+)"[^>]*method="post"""").find(html)
        return requireNotNull(m?.groupValues?.get(1)) { "Missing POST form action in HTML" }
    }

    private fun extractHref(
        html: String,
        endsWith: String,
    ): String {
        val matches = Regex("""href="([^"]+)"""").findAll(html).map { it.groupValues[1] }.toList()
        return requireNotNull(matches.firstOrNull { it.endsWith(endsWith) }) { "Missing href ending with '$endsWith' in $matches" }
    }

    private fun extractInputValue(
        html: String,
        name: String,
    ): String {
        val tag = requireNotNull(Regex("""<input\b[^>]*\bname="$name"[^>]*>""").find(html)?.value) { "Missing input $name" }
        return requireNotNull(Regex("""\bvalue="([^"]*)"""").find(tag)?.groupValues?.get(1)) { "Missing value on $name" }
    }

    private fun extractTextareaValue(
        html: String,
        name: String,
    ): String {
        val m = Regex("""<textarea\b[^>]*\bname="$name"[^>]*>(.*?)</textarea>""", RegexOption.DOT_MATCHES_ALL).find(html)
        val raw = requireNotNull(m?.groupValues?.get(1)) { "Missing textarea $name" }
        return raw
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
    }

    @Suppress("LongMethod")
    private fun seedPipelineAndDatasource(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        itemDb: String,
        dsName: String,
        pipeName: String,
    ) {
        val itemUrl = "jdbc:postgresql://${c.postgres.host}:${c.postgres.firstMappedPort}/$itemDb"
        DriverManager.getConnection(c.postgres.jdbcUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use { it.execute("""CREATE DATABASE "$itemDb"""") }
        }
        DriverManager.getConnection(itemUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE sj_items(item_id INT PRIMARY KEY, title_col TEXT NOT NULL)")
                st.execute("INSERT INTO sj_items VALUES (1, 'SjRow1')")
            }
        }
        val type = Class.forName("co.datapipelines.datasources.Datasource")
        val ctor = requireNotNull(type.kotlin.primaryConstructor)
        val dialect = Class.forName("co.datapipelines.typesystem.Dialect").enumConstants.single { (it as Enum<*>).name == "POSTGRES" }
        val args =
            mapOf(
                "name" to dsName,
                "displayName" to "SJ PG",
                "dialect" to dialect,
                "jdbcUrl" to itemUrl,
                "username" to c.postgres.username,
                "secret" to c.postgres.password,
                "isReadonly" to true,
                "ownerWorkspaceId" to c.wsA,
            )
        val ds = ctor.callBy(ctor.parameters.filter { it.name in args }.associateWith { args[it.name] })
        val api = Class.forName("co.datapipelines.datasources.DatasourceRegistry")
        api.getMethod("save", type, UUID::class.java).invoke(c.peerA.getBean(api), ds, c.authorId)
        c.jdbc.update(
            "INSERT INTO datasource_workspaces(datasource_name, workspace_id, granted_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            dsName,
            c.wsA,
            c.authorId,
        )
        val facts = c.jdbc.queryForMap("SELECT incarnation_id, generation FROM datasources WHERE name = ?", dsName)
        insertCertAsOwner(c, facts["incarnation_id"] as UUID, (facts["generation"] as Number).toLong(), "sj-cert")

        val tplId = UUID.randomUUID()
        val tplName = "sj/items-q"
        val sql = "SELECT item_id, title_col FROM sj_items ORDER BY item_id OFFSET :start_row LIMIT :fetch_rows"
        c.jdbc.update(
            "INSERT INTO templates(id, name, display_name, description, current_version, workspace_id, created_by) " +
                "VALUES (?, ?, ?, '', 1, ?, ?)",
            tplId,
            tplName,
            tplName,
            c.wsA,
            c.authorId,
        )
        c.jdbc.update(
            "INSERT INTO template_versions(template_id, version, engine, dialect, is_library, imports_json, body, body_hash, status, " +
                "created_by, released_by, released_at) " +
                "VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())",
            tplId,
            sql,
            PagesHostDispatchBudgetSeeding.sha256Hex(sql.toByteArray()),
            c.authorId,
            c.authorId,
        )
        val pipeBody =
            """{"schema_version":1,"name":"$pipeName","display_name":"$pipeName","description":"SJ","settings":{},""" +
                """"parameters":{"start_row":{"type":"INTEGER","required":true},"fetch_rows":{"type":"INTEGER","required":true}},""" +
                """"nodes":[{"id":"q","type":"DQL","description":"Read","source":"$dsName","template":{"id":"$tplName","version":1},""" +
                """"depends_on":[],"output":{"target":"caller"}}]}"""
        c.peerA.getBean(PipelineRepository::class.java).create(
            workspaceId = c.wsA,
            pipeline = NewPipeline(UUID.randomUUID(), pipeName, pipeName, "SJ", c.authorId),
            bodyJson = pipeBody,
            createdBy = c.authorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
    }

    private fun insertCertAsOwner(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        incarnationId: UUID,
        generation: Long,
        ref: String,
    ) {
        DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO public.pages_source_certifications(incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
                ).use { ps ->
                    ps.setObject(1, incarnationId)
                    ps.setLong(2, generation)
                    ps.setString(3, ref)
                    ps.executeUpdate()
                }
        }
    }
}
