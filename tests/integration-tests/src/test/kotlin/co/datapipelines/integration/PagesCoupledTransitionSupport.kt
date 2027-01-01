package co.datapipelines.integration

import co.datapipelines.application.pages.PagesAdmissionAcquireResult
import co.datapipelines.integration.E2eSession.asSession
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.DirectoryWitness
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
 * Group 2 (`#1354-r2.5`) real-HTTP System JSON & UI CSRF coupled `RELEASE + expose_first=true` and
 * exposed `SWITCH` verification across two enrolled peers sharing PostgreSQL and `DirectoryWitness`.
 *
 * Every refusal and success asserts BOTH direct PostgreSQL readbacks (`pages.current_version`,
 * `pages.revision`, `page_versions.status`, `site_routes.exposed_version`, `sites.revision`, witness
 * sequence) AND fresh HTTP API readbacks (`GET .../pages/{id}` + `GET .../sites/{site}`).
 */
@Suppress("TooManyFunctions", "LargeClass")
internal object PagesCoupledTransitionSupport {
    private val mapper = ObjectMapper()

    private data class ProbeRig(
        val itemDb: String,
        val dsName: String,
        val okPipe: String,
        val failPipe: String,
    )

    private data class CreatedPage(
        val id: UUID,
        val hash: String,
        val revision: Long,
    )

    @Suppress("LongMethod")
    fun verifyCoupledReleaseAndSwitchMatrix(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val probeRig = seedProbePipelinesAndGrants(c)
        try {
            // 1. Absent (400) & stale (409) expected_site_revision on coupled RELEASE + expose_first=true (JSON & UI CSRF).
            val p1 = createPage(c, boundPageJson("CoupledP1", "/coupled-p1", probeRig.okPipe))
            verifyAbsentAndStaleSiteRevisionOnRelease(c, p1)

            // 2. Failed required P6 probe (SQL fault -> 409/503 + withheld admission -> 503), 1 P7 lease, 0 advances.
            val pFail = createPage(c, boundPageJson("CoupledFail", "/coupled-fail", probeRig.failPipe))
            verifyFailedRequiredProbeRollback(c, pFail)

            // 3. Positive coupled RELEASE + expose_first=true over JSON (p1, 3-row multi-slice probe under 1 P7 lease!)
            //    and over UI confirmation GET + CSRF POST (p2)!
            val p1AfterRel = verifyPositiveCoupledReleaseJson(c, p1)
            val p2 = createPage(c, boundPageJson("CoupledP2", "/coupled-p2", probeRig.okPipe))
            verifyPositiveCoupledReleaseUi(c, p2)

            // 4. Late competing site revision update (paused on Peer A while Peer B updates site -> 409)
            //    AND route skeleton conflict on /coupled-p1 (409) across JSON & UI CSRF!
            verifyLateRevisionAndRouteConflicts(c)

            // 5. Lost final authority paused after probe (Peer B demotes author -> viewer -> 403) on RELEASE & exposed SWITCH!
            verifyLostFinalAuthorityRollback(c, p1AfterRel)

            // 6. Later private RELEASE (expose_first=false) retains prior exposed_version; exposed SWITCH matrix
            //    (absent 400, stale 409, valid JSON + immediate site_revision reuse in site PUT, valid UI CSRF + reuse)!
            verifyPrivateReleaseAndExposedSwitchMatrix(c, p1AfterRel, probeRig.okPipe)

            // 7. Concurrent activatePage exposure racing design-only SWITCH (expected_site_revision omitted -> 409)!
            verifyConcurrentActivationRacingUnexposedSwitch(c)

            // 8. Private-release fallback (B:532) on Peer B (unmet policy): current_version advances, exposed_version stays null!
            verifyPrivateReleaseFallbackWhenPolicyUnmet(c)
        } finally {
            runCatching {
                DriverManager.getConnection(c.postgres.jdbcUrl, c.postgres.username, c.postgres.password).use { conn ->
                    conn.createStatement().use { st ->
                        st.execute("""DROP DATABASE IF EXISTS "${probeRig.itemDb}" WITH (FORCE)""")
                    }
                }
            }
        }
    }

    private fun verifyAbsentAndStaleSiteRevisionOnRelease(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        p1: CreatedPage,
    ) {
        val siteRev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val seqBefore = witnessSeq(c)

        // JSON absent expected_site_revision -> 400 page.invalid_request.
        val absJson =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/release",
                """{"version":1,"expected_hash":"${p1.hash}","expected_revision":${p1.revision},"expose_first":true}""",
                c.authorJwt,
            )
        absJson.statusCode() shouldBe 400
        absJson.asString() shouldContain PagesErrorCodes.PAGE_INVALID_REQUEST
        assertDualState(c, p1.id, null, p1.revision, "DRAFT", null, siteRev, seqBefore)

        // UI CSRF absent expected_site_revision -> 400 page.invalid_request.
        val absUi = postUiLifecycle(c.portA, c.wsA, p1.id, "release", 1, p1.hash, p1.revision, null, true, c.authorJwt)
        absUi.statusCode() shouldBe 400
        absUi.asString() shouldContain PagesErrorCodes.PAGE_INVALID_REQUEST
        assertDualState(c, p1.id, null, p1.revision, "DRAFT", null, siteRev, seqBefore)

        // JSON stale expected_site_revision -> 409 page.conflict.
        val staleJson =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/release",
                """{"version":1,"expected_hash":"${p1.hash}","expected_revision":${p1.revision},""" +
                    """"expected_site_revision":${siteRev + 99},"expose_first":true}""",
                c.authorJwt,
            )
        staleJson.statusCode() shouldBe 409
        staleJson.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        assertDualState(c, p1.id, null, p1.revision, "DRAFT", null, siteRev, seqBefore)

        // UI CSRF stale expected_site_revision -> 409 page.conflict.
        val staleUi = postUiLifecycle(c.portA, c.wsA, p1.id, "release", 1, p1.hash, p1.revision, siteRev + 99, true, c.authorJwt)
        staleUi.statusCode() shouldBe 409
        staleUi.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        assertDualState(c, p1.id, null, p1.revision, "DRAFT", null, siteRev, seqBefore)
    }

    private fun verifyFailedRequiredProbeRollback(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        pFail: CreatedPage,
    ) {
        val siteRev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val seqBefore = witnessSeq(c)

        // (a) Real P6 SQL fault on required binding: acquires 1 capacity-only P7 lease, releases it, refuses 409/503, 0 advances!
        PagesTwoPeerEnrolledRig.admissionAcquires.set(0)
        PagesTwoPeerEnrolledRig.admissionCloses.set(0)
        val failJson =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${pFail.id}/release",
                """{"version":1,"expected_hash":"${pFail.hash}","expected_revision":${pFail.revision},""" +
                    """"expected_site_revision":$siteRev,"expose_first":true}""",
                c.authorJwt,
            )
        (failJson.statusCode() in listOf(409, 503)) shouldBe true
        PagesTwoPeerEnrolledRig.admissionAcquires.get() shouldBe 1
        PagesTwoPeerEnrolledRig.admissionCloses.get() shouldBe 1
        assertDualState(c, pFail.id, null, pFail.revision, "DRAFT", null, siteRev, seqBefore)

        PagesTwoPeerEnrolledRig.admissionAcquires.set(0)
        PagesTwoPeerEnrolledRig.admissionCloses.set(0)
        val failUi = postUiLifecycle(c.portA, c.wsA, pFail.id, "release", 1, pFail.hash, pFail.revision, siteRev, true, c.authorJwt)
        (failUi.statusCode() in listOf(409, 503)) shouldBe true
        PagesTwoPeerEnrolledRig.admissionAcquires.get() shouldBe 1
        PagesTwoPeerEnrolledRig.admissionCloses.get() shouldBe 1
        assertDualState(c, pFail.id, null, pFail.revision, "DRAFT", null, siteRev, seqBefore)

        // (b) Withheld P7 admission lease -> 503 page.unavailable on JSON & UI CSRF, 0 advances!
        PagesTwoPeerEnrolledRig.admissionOverride.set(PagesAdmissionAcquireResult.Refused)
        try {
            val withheldJson =
                PagesTwoPeerEnrolledRig.postSys(
                    c.portA,
                    c.wsA,
                    "/pages/${pFail.id}/release",
                    """{"version":1,"expected_hash":"${pFail.hash}","expected_revision":${pFail.revision},""" +
                        """"expected_site_revision":$siteRev,"expose_first":true}""",
                    c.authorJwt,
                )
            withheldJson.statusCode() shouldBe 503
            withheldJson.asString() shouldContain PagesErrorCodes.PAGE_UNAVAILABLE
            val withheldUi = postUiLifecycle(c.portA, c.wsA, pFail.id, "release", 1, pFail.hash, pFail.revision, siteRev, true, c.authorJwt)
            withheldUi.statusCode() shouldBe 503
            assertDualState(c, pFail.id, null, pFail.revision, "DRAFT", null, siteRev, seqBefore)
        } finally {
            PagesTwoPeerEnrolledRig.admissionOverride.set(null)
        }
    }

    private fun verifyPositiveCoupledReleaseJson(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        p1: CreatedPage,
    ): CreatedPage {
        val siteRev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val seqBefore = witnessSeq(c)
        PagesTwoPeerEnrolledRig.admissionAcquires.set(0)
        PagesTwoPeerEnrolledRig.admissionCloses.set(0)

        val relJson =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/release",
                """{"version":1,"expected_hash":"${p1.hash}","expected_revision":${p1.revision},""" +
                    """"expected_site_revision":$siteRev,"expose_first":true}""",
                c.authorJwt,
            )
        relJson.statusCode() shouldBe 200
        // Multi-row paged probe (3 rows -> 2 slices) ran under ONE P7 capacity-only admission lease!
        PagesTwoPeerEnrolledRig.admissionAcquires.get() shouldBe 1
        PagesTwoPeerEnrolledRig.admissionCloses.get() shouldBe 1
        val data = mapper.readTree(relJson.asString()).path("data")
        val newDesignRev = data.path("design_revision").asLong()
        val newSiteRev = data.path("site_revision").asLong()
        data.path("current_version").asInt() shouldBe 1
        data.path("exposed_version").asInt() shouldBe 1
        newSiteRev shouldBe siteRev + 1L
        val seqAfter = witnessSeq(c)
        (seqAfter > seqBefore) shouldBe true
        assertDualState(c, p1.id, 1, newDesignRev, "RELEASED", 1, newSiteRev, seqAfter)
        return CreatedPage(p1.id, p1.hash, newDesignRev)
    }

    private fun verifyPositiveCoupledReleaseUi(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        p2: CreatedPage,
    ) {
        val siteRev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val seqBefore = witnessSeq(c)
        val formResp = PagesTwoPeerEnrolledRig.getUi(c.portA, c.wsA, "/pages/${p2.id}/release?version=1", c.authorJwt)
        formResp.statusCode() shouldBe 200
        val formHtml = formResp.asString()
        val hash = extractInputValue(formHtml, "expected_hash")
        val rev = extractInputValue(formHtml, "expected_revision").toLong()
        val formSiteRev = extractInputValue(formHtml, "expected_site_revision").toLong()
        hash shouldBe p2.hash
        rev shouldBe p2.revision
        formSiteRev shouldBe siteRev

        val submit = postUiLifecycle(c.portA, c.wsA, p2.id, "release", 1, hash, rev, formSiteRev, true, c.authorJwt)
        submit.statusCode() shouldBe 303
        val seqAfter = witnessSeq(c)
        (seqAfter > seqBefore) shouldBe true
        assertDualState(c, p2.id, 1, p2.revision + 1L, "RELEASED", 1, siteRev + 1L, seqAfter)
    }

    @Suppress("LongMethod")
    private fun verifyLateRevisionAndRouteConflicts(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        // (a) Pause coupled RELEASE + expose_first=true after initial check (call #4), bump site rev on Peer B -> 409 rollback!
        val pLate = createPage(c, PagesTwoPeerEnrolledRig.pageJson("CoupledLateRev", "/coupled-late-rev"))
        val siteRevBefore = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val lateJson =
            PagesTwoPeerEnrolledRig.runPaused(
                c.authorId,
                targetCall = 2,
                onPaused = {
                    PagesTwoPeerEnrolledRig
                        .putSys(
                            c.portB,
                            c.wsA,
                            "/sites/${c.siteA}/policies/late-bump-json",
                            """{"expected_revision":$siteRevBefore,"value":{"mode":"public"}}""",
                            c.adminJwt,
                        ).statusCode() shouldBe 200
                },
            ) {
                PagesTwoPeerEnrolledRig.postSys(
                    c.portA,
                    c.wsA,
                    "/pages/${pLate.id}/release",
                    """{"version":1,"expected_hash":"${pLate.hash}","expected_revision":${pLate.revision},""" +
                        """"expected_site_revision":$siteRevBefore,"expose_first":true}""",
                    c.authorJwt,
                )
            }
        lateJson.statusCode() shouldBe 409
        lateJson.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        val revAfterBump = siteRevBefore + 1L
        assertDualState(c, pLate.id, null, pLate.revision, "DRAFT", null, revAfterBump, witnessSeq(c))

        // Same late revision conflict over UI CSRF POST!
        val lateUi =
            PagesTwoPeerEnrolledRig.runPaused(
                c.authorId,
                targetCall = 2,
                onPaused = {
                    PagesTwoPeerEnrolledRig
                        .putSys(
                            c.portB,
                            c.wsA,
                            "/sites/${c.siteA}/policies/late-bump-ui",
                            """{"expected_revision":$revAfterBump,"value":{"mode":"public"}}""",
                            c.adminJwt,
                        ).statusCode() shouldBe 200
                },
            ) {
                postUiLifecycle(c.portA, c.wsA, pLate.id, "release", 1, pLate.hash, pLate.revision, revAfterBump, true, c.authorJwt)
            }
        lateUi.statusCode() shouldBe 409
        val revAfterUiBump = revAfterBump + 1L
        assertDualState(c, pLate.id, null, pLate.revision, "DRAFT", null, revAfterUiBump, witnessSeq(c))

        // (b) Route skeleton conflict against already-exposed /coupled-p1 -> 409 rollback on BOTH JSON & UI CSRF!
        val pConflict = createPage(c, PagesTwoPeerEnrolledRig.pageJson("CoupledRouteClash", "/coupled-p1"))
        val seqClash = witnessSeq(c)
        val clashJson =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${pConflict.id}/release",
                """{"version":1,"expected_hash":"${pConflict.hash}","expected_revision":${pConflict.revision},""" +
                    """"expected_site_revision":$revAfterUiBump,"expose_first":true}""",
                c.authorJwt,
            )
        clashJson.statusCode() shouldBe 409
        clashJson.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        val clashUi =
            postUiLifecycle(
                c.portA,
                c.wsA,
                pConflict.id,
                "release",
                1,
                pConflict.hash,
                pConflict.revision,
                revAfterUiBump,
                true,
                c.authorJwt,
            )
        clashUi.statusCode() shouldBe 409
        assertDualState(c, pConflict.id, null, pConflict.revision, "DRAFT", null, revAfterUiBump, seqClash)
    }

    private fun verifyLostFinalAuthorityRollback(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        p1Exposed: CreatedPage,
    ) {
        val pAuth = createPage(c, PagesTwoPeerEnrolledRig.pageJson("CoupledAuthLost", "/coupled-auth-lost"))
        val siteRev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val seqBefore = witnessSeq(c)

        // Pause coupled RELEASE + expose_first=true inside final tx (call #5) while Peer B demotes author -> viewer -> 403!
        val relDenied =
            PagesTwoPeerEnrolledRig.runPaused(
                c.authorId,
                targetCall = 5,
                onPaused = { PagesTwoPeerEnrolledRig.setRole(c.jdbc, c.wsA, c.authorId, "viewer") },
            ) {
                PagesTwoPeerEnrolledRig.postSys(
                    c.portA,
                    c.wsA,
                    "/pages/${pAuth.id}/release",
                    """{"version":1,"expected_hash":"${pAuth.hash}","expected_revision":${pAuth.revision},""" +
                        """"expected_site_revision":$siteRev,"expose_first":true}""",
                    c.authorJwt,
                )
            }
        relDenied.statusCode() shouldBe 403
        PagesTwoPeerEnrolledRig.setRole(c.jdbc, c.wsA, c.authorId, "author")
        assertDualState(c, pAuth.id, null, pAuth.revision, "DRAFT", null, siteRev, seqBefore)

        // Pause exposed SWITCH over UI CSRF inside final tx (call #5) while Peer B demotes author -> viewer -> 403!
        val swDenied =
            PagesTwoPeerEnrolledRig.runPaused(
                c.authorId,
                targetCall = 5,
                onPaused = { PagesTwoPeerEnrolledRig.setRole(c.jdbc, c.wsA, c.authorId, "viewer") },
            ) {
                postUiLifecycle(c.portA, c.wsA, p1Exposed.id, "switch", 1, p1Exposed.hash, p1Exposed.revision, siteRev, false, c.authorJwt)
            }
        swDenied.statusCode() shouldBe 403
        PagesTwoPeerEnrolledRig.setRole(c.jdbc, c.wsA, c.authorId, "author")
        assertDualState(c, p1Exposed.id, 1, p1Exposed.revision, "RELEASED", 1, siteRev, seqBefore)
    }

    @Suppress("LongMethod")
    private fun verifyPrivateReleaseAndExposedSwitchMatrix(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        p1: CreatedPage,
        okPipe: String,
    ) {
        // Save v2 on exposed p1 and release v2 privately (expose_first=false) -> current_version=2 while exposed_version STAYS 1!
        val v2Put =
            PagesTwoPeerEnrolledRig.putSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}",
                """{"body":${boundPageJson("CoupledP1", "/coupled-p1-v2", okPipe)}}""",
                c.authorJwt,
            )
        v2Put.statusCode() shouldBe 200
        val v2Data = mapper.readTree(v2Put.asString()).path("data")
        val v2Hash = v2Data.path("hash").asText()
        val v2Rev = v2Data.path("revision").asLong()
        val siteRevBefore = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)

        val privRel =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/release",
                """{"version":2,"expected_hash":"$v2Hash","expected_revision":$v2Rev,"expose_first":false}""",
                c.authorJwt,
            )
        privRel.statusCode() shouldBe 200
        val afterPrivDesignRev =
            mapper
                .readTree(privRel.asString())
                .path("data")
                .path("design_revision")
                .asLong()
        assertDualState(c, p1.id, 2, afterPrivDesignRev, "RELEASED", 1, siteRevBefore, witnessSeq(c))

        // Exposed SWITCH absent expected_site_revision -> 400 (JSON & UI CSRF); stale -> 409 (JSON & UI CSRF).
        val seqPreSw = witnessSeq(c)
        PagesTwoPeerEnrolledRig
            .postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/switch",
                """{"version":2,"expected_hash":"$v2Hash","expected_revision":$afterPrivDesignRev}""",
                c.authorJwt,
            ).statusCode() shouldBe 400
        postUiLifecycle(c.portA, c.wsA, p1.id, "switch", 2, v2Hash, afterPrivDesignRev, null, false, c.authorJwt)
            .statusCode() shouldBe 400
        PagesTwoPeerEnrolledRig
            .postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/switch",
                """{"version":2,"expected_hash":"$v2Hash","expected_revision":$afterPrivDesignRev,""" +
                    """"expected_site_revision":${siteRevBefore + 50}}""",
                c.authorJwt,
            ).statusCode() shouldBe 409
        postUiLifecycle(c.portA, c.wsA, p1.id, "switch", 2, v2Hash, afterPrivDesignRev, siteRevBefore + 50, false, c.authorJwt)
            .statusCode() shouldBe 409
        assertDualState(c, p1.id, 2, afterPrivDesignRev, "RELEASED", 1, siteRevBefore, seqPreSw)

        // Valid coupled exposed SWITCH over JSON (v1 -> v2) + immediate reuse of returned site_revision in keyed site PUT!
        val swJson =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p1.id}/switch",
                """{"version":2,"expected_hash":"$v2Hash","expected_revision":$afterPrivDesignRev,""" +
                    """"expected_site_revision":$siteRevBefore}""",
                c.authorJwt,
            )
        swJson.statusCode() shouldBe 200
        val swData = mapper.readTree(swJson.asString()).path("data")
        val swDesignRev = swData.path("design_revision").asLong()
        val returnedSiteRev = swData.path("site_revision").asLong()
        swData.path("exposed_version").asInt() shouldBe 2
        returnedSiteRev shouldBe siteRevBefore + 1L
        assertDualState(c, p1.id, 2, swDesignRev, "RELEASED", 2, returnedSiteRev, witnessSeq(c))

        // Immediately use returnedSiteRev in a subsequent keyed site PUT -> 200!
        PagesTwoPeerEnrolledRig
            .putSys(
                c.portA,
                c.wsA,
                "/sites/${c.siteA}/policies/after-switch-json",
                """{"expected_revision":$returnedSiteRev,"value":{"mode":"public"}}""",
                c.adminJwt,
            ).statusCode() shouldBe 200

        // Valid coupled exposed SWITCH back to v1 via UI confirmation GET + CSRF POST + immediate keyed site PUT reuse!
        val swGet = PagesTwoPeerEnrolledRig.getUi(c.portA, c.wsA, "/pages/${p1.id}/switch?version=1", c.authorJwt)
        swGet.statusCode() shouldBe 200
        val swHtml = swGet.asString()
        val formHash = extractInputValue(swHtml, "expected_hash")
        val formDesignRev = extractInputValue(swHtml, "expected_revision").toLong()
        val formSiteRev = extractInputValue(swHtml, "expected_site_revision").toLong()
        formHash shouldBe p1.hash
        formDesignRev shouldBe swDesignRev
        formSiteRev shouldBe returnedSiteRev + 1L

        val swUi = postUiLifecycle(c.portA, c.wsA, p1.id, "switch", 1, formHash, formDesignRev, formSiteRev, false, c.authorJwt)
        swUi.statusCode() shouldBe 303
        val siteRevAfterUiSw = formSiteRev + 1L
        assertDualState(c, p1.id, 1, swDesignRev + 1L, "RELEASED", 1, siteRevAfterUiSw, witnessSeq(c))
        PagesTwoPeerEnrolledRig
            .putSys(
                c.portA,
                c.wsA,
                "/sites/${c.siteA}/policies/after-switch-ui",
                """{"expected_revision":$siteRevAfterUiSw,"value":{"mode":"public"}}""",
                c.adminJwt,
            ).statusCode() shouldBe 200
    }

    @Suppress("LongMethod")
    private fun verifyConcurrentActivationRacingUnexposedSwitch(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        val p3 = createPage(c, PagesTwoPeerEnrolledRig.pageJson("CoupledRaceAct", "/coupled-race-act"))
        val r1 =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p3.id}/release",
                """{"version":1,"expected_hash":"${p3.hash}","expected_revision":${p3.revision},"expose_first":false}""",
                c.authorJwt,
            )
        r1.statusCode() shouldBe 200
        val v2Put =
            PagesTwoPeerEnrolledRig.putSys(
                c.portA,
                c.wsA,
                "/pages/${p3.id}",
                """{"body":${PagesTwoPeerEnrolledRig.pageJson("CoupledRaceAct", "/coupled-race-act-v2")}}""",
                c.authorJwt,
            )
        v2Put.statusCode() shouldBe 200
        val v2Data = mapper.readTree(v2Put.asString()).path("data")
        val r2 =
            PagesTwoPeerEnrolledRig.postSys(
                c.portA,
                c.wsA,
                "/pages/${p3.id}/release",
                """{"version":2,"expected_hash":"${v2Data.path(
                    "hash",
                ).asText()}","expected_revision":${v2Data.path("revision").asLong()},"expose_first":false}""",
                c.authorJwt,
            )
        r2.statusCode() shouldBe 200
        val designRevBefore =
            mapper
                .readTree(r2.asString())
                .path("data")
                .path("design_revision")
                .asLong()

        // Confirm UI GET /switch?version=1 omits expected_site_revision because page is unexposed!
        val unexpForm = PagesTwoPeerEnrolledRig.getUi(c.portA, c.wsA, "/pages/${p3.id}/switch?version=1", c.authorJwt)
        unexpForm.statusCode() shouldBe 200
        unexpForm.asString() shouldNotContain """name="expected_site_revision""""

        // Pause design-only SWITCH (expected_site_revision omitted) at call #3
        // (after readPageSiteState saw unexposed, before lock) while admin activates p3 v2!
        val siteRevBefore = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val raced =
            PagesTwoPeerEnrolledRig.runPaused(
                c.authorId,
                targetCall = 3,
                onPaused = {
                    val act =
                        PagesTwoPeerEnrolledRig.postSys(
                            c.portA,
                            c.wsA,
                            "/sites/${c.siteA}/pages/${p3.id}/activate",
                            """{"version":2,"expected_revision":$siteRevBefore}""",
                            c.adminJwt,
                        )
                    act.statusCode() shouldBe 200
                },
            ) {
                postUiLifecycle(c.portA, c.wsA, p3.id, "switch", 1, p3.hash, designRevBefore, null, false, c.authorJwt)
            }
        raced.statusCode() shouldBe 409
        raced.asString() shouldContain PagesErrorCodes.PAGE_CONFLICT
        assertDualState(c, p3.id, 2, designRevBefore, "RELEASED", 2, siteRevBefore + 1L, witnessSeq(c))
    }

    private fun verifyPrivateReleaseFallbackWhenPolicyUnmet(c: PagesTwoPeerEnrolledRig.TwoPeerCluster) {
        // Peer B runs with stock RefusingPolicyPort: RELEASE + expose_first=true releases privately (current=1, exposed=null)!
        val pJson = createPage(c, PagesTwoPeerEnrolledRig.pageJson("CoupledPrivJson", "/coupled-priv-json"))
        val siteRevBefore = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
        val relB =
            PagesTwoPeerEnrolledRig.postSys(
                c.portB,
                c.wsA,
                "/pages/${pJson.id}/release",
                """{"version":1,"expected_hash":"${pJson.hash}","expected_revision":${pJson.revision},""" +
                    """"expected_site_revision":$siteRevBefore,"expose_first":true}""",
                c.authorJwt,
            )
        relB.statusCode() shouldBe 200
        val data = mapper.readTree(relB.asString()).path("data")
        data.path("current_version").asInt() shouldBe 1
        data.path("exposed_version").let { it.isMissingNode || it.isNull } shouldBe true
        data.path("site_revision").asLong() shouldBe siteRevBefore
        assertDualState(c, pJson.id, 1, data.path("design_revision").asLong(), "RELEASED", null, siteRevBefore, witnessSeq(c))

        // Same private-release fallback via UI CSRF POST on Peer B!
        val pUi = createPage(c, PagesTwoPeerEnrolledRig.pageJson("CoupledPrivUi", "/coupled-priv-ui"))
        val relUiB = postUiLifecycle(c.portB, c.wsA, pUi.id, "release", 1, pUi.hash, pUi.revision, siteRevBefore, true, c.authorJwt)
        relUiB.statusCode() shouldBe 303
        assertDualState(c, pUi.id, 1, pUi.revision + 1L, "RELEASED", null, siteRevBefore, witnessSeq(c))
    }

    @Suppress("LongParameterList")
    private fun assertDualState(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        pageId: UUID,
        expectedCurrentVer: Int?,
        expectedDesignRev: Long,
        expectedV1Status: String,
        expectedExposedVer: Int?,
        expectedSiteRev: Long,
        expectedWitnessSeq: Long,
    ) {
        // 1. Direct PostgreSQL readbacks + DirectoryWitness sequence!
        c.jdbc.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, pageId) shouldBe expectedCurrentVer
        c.jdbc.queryForObject("SELECT revision FROM pages WHERE id = ?", Long::class.java, pageId) shouldBe expectedDesignRev
        c.jdbc.queryForObject("SELECT status FROM page_versions WHERE object_id = ? AND version = 1", String::class.java, pageId) shouldBe
            expectedV1Status
        val dbExposed =
            c.jdbc
                .query(
                    "SELECT exposed_version FROM site_routes WHERE page_id = ? AND active = true",
                    { rs, _ -> rs.getInt(1) },
                    pageId,
                ).firstOrNull()
        dbExposed shouldBe expectedExposedVer
        PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA) shouldBe expectedSiteRev
        witnessSeq(c) shouldBe expectedWitnessSeq

        // 2. Fresh HTTP API readbacks (GET .../pages/{id} and GET .../sites/{site})!
        val pageApi = PagesTwoPeerEnrolledRig.getSys(c.portA, c.wsA, "/pages/$pageId", c.authorJwt)
        pageApi.statusCode() shouldBe 200
        val pNode = mapper.readTree(pageApi.asString()).path("data")
        pNode.path("revision").asLong() shouldBe expectedDesignRev
        if (expectedCurrentVer == null) {
            pNode.path("status").asText() shouldBe "DRAFT"
            pNode.path("exposed_version").let { it.isMissingNode || it.isNull } shouldBe true
        } else {
            pNode.path("version").asInt() shouldBe expectedCurrentVer
            pNode.path("status").asText() shouldBe "RELEASED"
            val pExp = pNode.path("exposed_version").takeIf { !it.isMissingNode && !it.isNull }?.asInt()
            pExp shouldBe expectedExposedVer
        }
        pNode.path("site_revision").asLong() shouldBe expectedSiteRev

        val siteApi = PagesTwoPeerEnrolledRig.getSys(c.portA, c.wsA, "/sites/${c.siteA}", c.adminJwt)
        siteApi.statusCode() shouldBe 200
        val sNode = mapper.readTree(siteApi.asString()).path("data")
        sNode.path("revision").asLong() shouldBe expectedSiteRev
        val apiExposed =
            sNode
                .path("pages")
                .firstOrNull { it.path("page_id").asText() == pageId.toString() }
                ?.path("exposed_version")
                ?.takeIf { !it.isMissingNode && !it.isNull }
                ?.asInt()
        apiExposed shouldBe expectedExposedVer
    }

    private fun extractInputValue(
        html: String,
        name: String,
    ): String {
        val tagRegex = Regex("""<input\b[^>]*\bname="$name"[^>]*>""")
        val tag = requireNotNull(tagRegex.find(html)?.value) { "Missing <input name=\"$name\"> in rendered HTML" }
        val valRegex = Regex("""\bvalue="([^"]*)"""")
        return requireNotNull(valRegex.find(tag)?.groupValues?.get(1)) { "Missing value attribute on input $name: $tag" }
    }

    private fun witnessSeq(c: PagesTwoPeerEnrolledRig.TwoPeerCluster): Long =
        DirectoryWitness(c.witnessDir, c.witnessIdentity).read().head.sequence

    private fun createPage(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        bodyJson: String,
    ): CreatedPage {
        val resp = PagesTwoPeerEnrolledRig.postSys(c.portA, c.wsA, "/pages", """{"body":$bodyJson}""", c.authorJwt)
        resp.statusCode() shouldBe 201
        val d = mapper.readTree(resp.asString()).path("data")
        return CreatedPage(UUID.fromString(d.path("id").asText()), d.path("hash").asText(), d.path("revision").asLong())
    }

    private fun boundPageJson(
        name: String,
        route: String,
        pipeName: String,
    ): String =
        """{"name":"$name","site":"community","route":"$route","title":"$name",""" +
            """"metadata":{"description":"$name","index":false},"layout":"single-column@1",""" +
            """"theme":{"preset":"light"},"access_policy":"public-directory",""" +
            """"slots":{"main":[{"id":"tbl","component":"table@1","binding":"rows",""" +
            """"props":{"caption":"Items","columns":[{"field":"title","label":"Title"}]}}]},""" +
            """"parameters":{},"bindings":{"rows":{"pipeline":"$pipeName@1",""" +
            """"shape":"PeerFaq@1/public","cardinality":"many","required":true,""" +
            """"inputs":{},"fields":{"title":"title_col"},""" +
            """"paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}}},""" +
            """"demo":{"inputs":{},"rows":{"rows":[{"title":"DemoRow"}]}}}"""

    @Suppress("LongParameterList")
    private fun postUiLifecycle(
        port: Int,
        wsId: UUID,
        pageId: UUID,
        verb: String,
        version: Int,
        expectedHash: String,
        expectedRevision: Long,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        jwt: String,
    ): ExtractableResponse<Response> {
        val req =
            given()
                .port(port)
                .asSession(jwt)
                .redirects()
                .follow(false)
                .contentType(ContentType.URLENC)
                .formParam("version", version.toString())
                .formParam("expected_hash", expectedHash)
                .formParam("expected_revision", expectedRevision.toString())
        if (expectedSiteRevision != null) {
            req.formParam("expected_site_revision", expectedSiteRevision.toString())
        }
        if (exposeFirst) {
            req.formParam("expose_first", "true")
        }
        return req.post("/pages-admin/$wsId/pages/$pageId/$verb").then().extract()
    }

    @Suppress("LongMethod")
    private fun seedProbePipelinesAndGrants(c: PagesTwoPeerEnrolledRig.TwoPeerCluster): ProbeRig {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val itemDb = "dp_cp_$tag"
        val itemUrl = "jdbc:postgresql://${c.postgres.host}:${c.postgres.firstMappedPort}/$itemDb"
        DriverManager.getConnection(c.postgres.jdbcUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use { it.execute("""CREATE DATABASE "$itemDb"""") }
        }
        DriverManager.getConnection(itemUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE probe_items(item_id INT PRIMARY KEY, title_col TEXT NOT NULL)")
                st.execute("INSERT INTO probe_items VALUES (1, 'Row1'), (2, 'Row2'), (3, 'Row3')")
            }
        }
        val dsName = "cp_pg_$tag"
        val type = Class.forName("co.datapipelines.datasources.Datasource")
        val ctor = requireNotNull(type.kotlin.primaryConstructor)
        val dialect = Class.forName("co.datapipelines.typesystem.Dialect").enumConstants.single { (it as Enum<*>).name == "POSTGRES" }
        val args =
            mapOf(
                "name" to dsName,
                "displayName" to "Coupled Probe PG",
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
        DriverManager.getConnection(c.dbUrl, c.postgres.username, c.postgres.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO public.pages_source_certifications(incarnation_id, generation, evidence_ref) VALUES (?, ?, 'cp-cert')",
                ).use { ps ->
                    ps.setObject(1, facts["incarnation_id"])
                    ps.setLong(2, (facts["generation"] as Number).toLong())
                    ps.executeUpdate()
                }
        }

        val okPipe = "coupled/items"
        val failPipe = "coupled/fail"
        seedReleasedPipe(
            c,
            dsName,
            "coupled/items-q",
            okPipe,
            "SELECT item_id, title_col FROM probe_items ORDER BY item_id OFFSET :start_row LIMIT :fetch_rows",
        )
        seedReleasedPipe(
            c,
            dsName,
            "coupled/fail-q",
            failPipe,
            "SELECT item_id, title_col FROM nonexistent_probe_table ORDER BY item_id OFFSET :start_row LIMIT :fetch_rows",
        )

        // Approve pipeline grants for both okPipe and failPipe over real HTTP!
        for (pipe in listOf(okPipe, failPipe)) {
            val rev = PagesTwoPeerEnrolledRig.readSiteRev(c.jdbc, c.wsA, c.siteA)
            val body =
                """{"expected_revision":$rev,"value":{"source":"$pipe@1","datasources":["$dsName"],""" +
                    """"shape":"PeerFaq@1","fields":["title"],"predicate":"all","audience":"public","enabled":true}}"""
            PagesTwoPeerEnrolledRig
                .putSys(c.portA, c.wsA, "/sites/${c.siteA}/grants/${UUID.randomUUID()}", body, c.adminJwt)
                .statusCode() shouldBe 200
        }
        return ProbeRig(itemDb, dsName, okPipe, failPipe)
    }

    private fun seedReleasedPipe(
        c: PagesTwoPeerEnrolledRig.TwoPeerCluster,
        dsName: String,
        tplName: String,
        pipeName: String,
        sql: String,
    ) {
        val tplId = UUID.randomUUID()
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
            """{"schema_version":1,"name":"$pipeName","display_name":"$pipeName","description":"Probe","settings":{},""" +
                """"parameters":{"start_row":{"type":"INTEGER","required":true},"fetch_rows":{"type":"INTEGER","required":true}},""" +
                """"nodes":[{"id":"q","type":"DQL","description":"Read","source":"$dsName","template":{"id":"$tplName","version":1},""" +
                """"depends_on":[],"output":{"target":"caller"}}]}"""
        c.peerA.getBean(PipelineRepository::class.java).create(
            workspaceId = c.wsA,
            pipeline = NewPipeline(UUID.randomUUID(), pipeName, pipeName, "Probe", c.authorId),
            bodyJson = pipeBody,
            createdBy = c.authorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
    }
}
