package co.datapipelines.application.pages

import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PreviewSnapshot
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID

/**
 * Real PostgreSQL + real content-store + real [PagesDeliveryService] shared budget, lookahead,
 * fragment isolation, and monotonic deadline cancellation tests (`1353-r4.1`).
 */
class PagesDeliveryBudgetPostgresTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `two record bindings share cumulative projected-byte budget including lookahead, optional overflow, and fragment isolation`() {
        PagesDeliveryBudgetRig(root.resolve("r41-two-rec")).use { rig ->
            rig.seedPublishedRecord("alpha", "a-1", "AlphaOneValue123456")
            rig.seedPublishedRecord("beta", "b-1", "BetaOneValue1234567")
            rig.seedPublishedRecord("beta", "b-2", "BetaLookahead123456")
            val rowA = rig.canonicalRowBytes("AlphaOneValue123456")
            val exactTwoBindings =
                rowA + rig.canonicalRowBytes("BetaOneValue1234567") + rig.canonicalRowBytes("BetaLookahead123456")
            val (pageId, digest) = rig.seedPage("TwoRecs", "/two-recs", twoRecsPageJson())
            val snap = rig.previewSnapshot(pageId, digest)

            assertTwoRecExactAndOver(rig, snap, exactTwoBindings)
            assertTwoRecFragmentIsolation(rig, pageId, snap, rowA, exactTwoBindings)
        }
    }

    @Test
    fun `mixed pipeline and record bindings share cumulative projected-byte budget in both orders`() {
        PagesDeliveryBudgetRig(root.resolve("r41-mixed")).use { rig ->
            rig.seedPublishedRecord("gamma", "g-1", "RecordGammaValue123")
            val recBytes = rig.canonicalRowBytes("RecordGammaValue123")
            val pipeTitle = "PipelineItemValue12"
            val exactTotal = recBytes + rig.canonicalRowBytes(pipeTitle)
            rig.pipelineRowsByBinding["a_pipe"] = listOf(mapOf("title" to PagesValue.Text(pipeTitle)))
            rig.pipelineRowsByBinding["b_pipe"] = listOf(mapOf("title" to PagesValue.Text(pipeTitle)))

            val (pfId, pfDig) = rig.seedPage("PipeFirst", "/pipe-first", mixedPipeFirstPageJson())
            assertMixedExactAndOver(rig, pfId, pfDig, "/pipe-first", exactTotal)

            val (rfId, rfDig) = rig.seedPage("RecFirst", "/rec-first", mixedRecFirstPageJson())
            assertMixedExactAndOver(rig, rfId, rfDig, "/rec-first", exactTotal)
        }
    }

    @Test
    fun `first-read deadline expiry cancels active Postgres query and prevents subsequent binding starts with 503 and clean recovery`() {
        PagesDeliveryBudgetRig(root.resolve("r41-deadline")).use { rig ->
            rig.seedPublishedRecord("slowrec", "s-1", "SlowRecordTitle")
            rig.pipelineRowsByBinding["a_pipe"] = listOf(mapOf("title" to PagesValue.Text("PipeOkTitle")))
            rig.pipelineRowsByBinding["b_pipe"] = listOf(mapOf("title" to PagesValue.Text("PipeSecondTitle")))
            val shortSvc = rig.deliveryService(maxProjectedBytes = 10_000L, deadlineMs = 200L)
            val recoverySvc = rig.deliveryService(maxProjectedBytes = 10_000L, deadlineMs = 3_000L)

            assertSlowPipelineDeadlineCancelsRecord(rig, shortSvc, recoverySvc)
            assertLockedRecordDeadlineCancelsPipeline(rig, shortSvc, recoverySvc)
        }
    }

    private fun assertTwoRecExactAndOver(
        rig: PagesDeliveryBudgetRig,
        snap: PreviewSnapshot,
        exactTwoBindings: Long,
    ) {
        val fitSvc = rig.deliveryService(maxProjectedBytes = exactTwoBindings)
        val fitCust = fitSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/two-recs", emptyMap())
        val fitHtml = (fitCust as PagesDeliveryOutcome.Html).body.toString(Charsets.UTF_8)
        fitHtml shouldContain "AlphaOneValue123456"
        fitHtml shouldContain "BetaOneValue1234567"
        val fitPrev = fitSvc.renderPreview(snap, emptyMap()) as PagesDeliveryOutcome.Html
        fitPrev.body.toString(Charsets.UTF_8) shouldContain "BetaOneValue1234567"

        val overSvc = rig.deliveryService(maxProjectedBytes = exactTwoBindings - 1L)
        val overCust =
            overSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/two-recs", emptyMap())
                as PagesDeliveryOutcome.Refused
        overCust.status shouldBe 413
        overCust.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        overCust.setting shouldBe LimitSetting.MAX_PROJECTED_BYTES.key

        val overPrev = overSvc.renderPreview(snap, emptyMap()) as PagesDeliveryOutcome.Refused
        overPrev.status shouldBe 413
        overPrev.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        overPrev.setting shouldBe LimitSetting.MAX_PROJECTED_BYTES.key
    }

    private fun assertTwoRecFragmentIsolation(
        rig: PagesDeliveryBudgetRig,
        pageId: UUID,
        snap: PreviewSnapshot,
        rowA: Long,
        exactTwoBindings: Long,
    ) {
        val fragSvc = rig.deliveryService(maxProjectedBytes = rowA)
        val fullRefused =
            fragSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/two-recs", emptyMap())
                as PagesDeliveryOutcome.Refused
        fullRefused.status shouldBe 413

        val fp = fragSvc.currentFingerprint
        val readsBeforeCust =
            rig.recordService.counters.publishedReads
                .get()
        val fragCust =
            fragSvc.renderCustomer(
                rig.workspaceId,
                rig.siteId,
                rig.customerOrigin,
                "/two-recs",
                emptyMap(),
                fragmentInstance = "list_a",
                fragmentFingerprint = fp,
                fragmentPageId = pageId,
                fragmentVersion = 1,
            ) as PagesDeliveryOutcome.Html
        fragCust.status shouldBe 200
        fragCust.body.toString(Charsets.UTF_8) shouldContain "AlphaOneValue123456"
        (
            rig.recordService.counters.publishedReads
                .get() - readsBeforeCust
        ) shouldBe 1L

        val readsBeforePrev =
            rig.recordService.counters.publishedReads
                .get()
        val fragPrev =
            fragSvc.renderPreview(snap, emptyMap(), fragmentInstance = "list_a", fragmentFingerprint = fp)
                as PagesDeliveryOutcome.Html
        fragPrev.status shouldBe 200
        fragPrev.body.toString(Charsets.UTF_8) shouldContain "AlphaOneValue123456"
        (
            rig.recordService.counters.publishedReads
                .get() - readsBeforePrev
        ) shouldBe 1L

        assertStaticAndUnknownFragmentsZeroReads(rig, fragSvc, pageId, snap, fp)

        val fitSvc = rig.deliveryService(maxProjectedBytes = exactTwoBindings)
        val retry =
            fitSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/two-recs", emptyMap())
                as PagesDeliveryOutcome.Html
        retry.status shouldBe 200
    }

    private fun assertStaticAndUnknownFragmentsZeroReads(
        rig: PagesDeliveryBudgetRig,
        fragSvc: PagesDeliveryService,
        pageId: UUID,
        snap: PreviewSnapshot,
        fp: String,
    ) {
        val readsBefore =
            rig.recordService.counters.publishedReads
                .get()
        val custStatic =
            fragSvc.renderCustomer(
                rig.workspaceId,
                rig.siteId,
                rig.customerOrigin,
                "/two-recs",
                emptyMap(),
                fragmentInstance = "hdr",
                fragmentFingerprint = fp,
                fragmentPageId = pageId,
                fragmentVersion = 1,
            ) as PagesDeliveryOutcome.Html
        custStatic.status shouldBe 200
        val prevStatic =
            fragSvc.renderPreview(snap, emptyMap(), fragmentInstance = "hdr", fragmentFingerprint = fp)
                as PagesDeliveryOutcome.Html
        prevStatic.status shouldBe 200
        val custUnknown =
            fragSvc.renderCustomer(
                rig.workspaceId,
                rig.siteId,
                rig.customerOrigin,
                "/two-recs",
                emptyMap(),
                fragmentInstance = "nonexistent_comp",
                fragmentFingerprint = fp,
                fragmentPageId = pageId,
                fragmentVersion = 1,
            ) as PagesDeliveryOutcome.Refused
        custUnknown.status shouldBe 404
        val prevUnknown =
            fragSvc.renderPreview(snap, emptyMap(), fragmentInstance = "nonexistent_comp", fragmentFingerprint = fp)
                as PagesDeliveryOutcome.Refused
        prevUnknown.status shouldBe 404
        rig.recordService.counters.publishedReads
            .get() shouldBe readsBefore
    }

    private fun assertMixedExactAndOver(
        rig: PagesDeliveryBudgetRig,
        pageId: UUID,
        digest: String,
        route: String,
        exactTotal: Long,
    ) {
        val snap = rig.previewSnapshot(pageId, digest)
        val fit = rig.deliveryService(maxProjectedBytes = exactTotal)
        val fitCust =
            fit.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, route, emptyMap())
                as PagesDeliveryOutcome.Html
        fitCust.body.toString(Charsets.UTF_8) shouldContain "RecordGammaValue123"
        fitCust.body.toString(Charsets.UTF_8) shouldContain "PipelineItemValue12"
        (fit.renderPreview(snap, emptyMap()) as PagesDeliveryOutcome.Html).status shouldBe 200

        val over = rig.deliveryService(maxProjectedBytes = exactTotal - 1L)
        val overCust =
            over.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, route, emptyMap())
                as PagesDeliveryOutcome.Refused
        overCust.status shouldBe 413
        overCust.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        overCust.setting shouldBe LimitSetting.MAX_PROJECTED_BYTES.key

        val overPrev = over.renderPreview(snap, emptyMap()) as PagesDeliveryOutcome.Refused
        overPrev.status shouldBe 413
        overPrev.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        overPrev.setting shouldBe LimitSetting.MAX_PROJECTED_BYTES.key
    }

    private fun assertSlowPipelineDeadlineCancelsRecord(
        rig: PagesDeliveryBudgetRig,
        shortSvc: PagesDeliveryService,
        recoverySvc: PagesDeliveryService,
    ) {
        val (pfId, pfDig) = rig.seedPage("SlowPipe", "/slow-pipe", slowPipePageJson())
        val pfSnap = rig.previewSnapshot(pfId, pfDig)
        rig.pipelineRowSqlSleepSeconds = 2.0
        val readsBefore =
            rig.recordService.counters.publishedReads
                .get()
        try {
            val c503 =
                shortSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/slow-pipe", emptyMap())
                    as PagesDeliveryOutcome.Refused
            c503.status shouldBe 503
            c503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            val p503 = shortSvc.renderPreview(pfSnap, emptyMap()) as PagesDeliveryOutcome.Refused
            p503.status shouldBe 503
            p503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.recordService.counters.publishedReads
                .get() shouldBe readsBefore
        } finally {
            rig.pipelineRowSqlSleepSeconds = 0.0
        }
        val ok =
            recoverySvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/slow-pipe", emptyMap())
                as PagesDeliveryOutcome.Html
        ok.status shouldBe 200
    }

    private fun assertLockedRecordDeadlineCancelsPipeline(
        rig: PagesDeliveryBudgetRig,
        shortSvc: PagesDeliveryService,
        recoverySvc: PagesDeliveryService,
    ) {
        val (rfId, rfDig) = rig.seedPage("LockedRec", "/locked-rec", lockedRecPageJson())
        val rfSnap = rig.previewSnapshot(rfId, rfDig)
        val pipesBefore = rig.pipelineCalls.get()
        rig.holdContentTableLock().use { lockConn ->
            val c503 =
                shortSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/locked-rec", emptyMap())
                    as PagesDeliveryOutcome.Refused
            c503.status shouldBe 503
            c503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            val p503 = shortSvc.renderPreview(rfSnap, emptyMap()) as PagesDeliveryOutcome.Refused
            p503.status shouldBe 503
            p503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.pipelineCalls.get() shouldBe pipesBefore
            lockConn.rollback()
        }
        val recovered =
            recoverySvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/locked-rec", emptyMap())
                as PagesDeliveryOutcome.Html
        recovered.status shouldBe 200
        recovered.body.toString(Charsets.UTF_8) shouldContain "SlowRecordTitle"
        recovered.body.toString(Charsets.UTF_8) shouldContain "PipeSecondTitle"
        (recoverySvc.renderPreview(rfSnap, emptyMap()) as PagesDeliveryOutcome.Html).status shouldBe 200
    }

    private fun twoRecsPageJson(): String =
        """
        {"name":"TwoRecs","site":"budget-site","route":"/two-recs","title":"Two Records",
         "metadata":{"description":"Budget test","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"hdr","component":"heading@1","props":{"text":"Static Header"}},
           {"id":"list_a","component":"table@1","binding":"a_rec",
            "props":{"caption":"A","columns":[{"field":"title","label":"Title"}]}},
           {"id":"list_b","component":"table@1","binding":"b_rec",
            "props":{"caption":"B","columns":[{"field":"title","label":"Title"}]}}]},
         "parameters":{},
         "bindings":{
           "a_rec":{"type":"alpha","records":"ItemShape@1/public","cardinality":"many","required":true},
           "b_rec":{"type":"beta","records":"ItemShape@1/public","cardinality":"many","required":false,"paging":{"size":1}}}}
        """.trimIndent()

    private fun mixedPipeFirstPageJson(): String =
        """
        {"name":"PipeFirst","site":"budget-site","route":"/pipe-first","title":"Pipe First",
         "metadata":{"description":"Mixed order 1","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"p1","component":"table@1","binding":"a_pipe",
            "props":{"caption":"P","columns":[{"field":"title","label":"Title"}]}},
           {"id":"r1","component":"table@1","binding":"b_rec",
            "props":{"caption":"R","columns":[{"field":"title","label":"Title"}]}}]},
         "parameters":{},
         "bindings":{
           "a_pipe":{"pipeline":"team/items@1","shape":"ItemShape@1/public","cardinality":"many",
                     "required":true,"inputs":{},"fields":{"title":"title_col"}},
           "b_rec":{"type":"gamma","records":"ItemShape@1/public","cardinality":"many","required":false}}}
        """.trimIndent()

    private fun mixedRecFirstPageJson(): String =
        """
        {"name":"RecFirst","site":"budget-site","route":"/rec-first","title":"Rec First",
         "metadata":{"description":"Mixed order 2","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"r2","component":"table@1","binding":"a_rec",
            "props":{"caption":"R","columns":[{"field":"title","label":"Title"}]}},
           {"id":"p2","component":"table@1","binding":"b_pipe",
            "props":{"caption":"P","columns":[{"field":"title","label":"Title"}]}}]},
         "parameters":{},
         "bindings":{
           "a_rec":{"type":"gamma","records":"ItemShape@1/public","cardinality":"many","required":true},
           "b_pipe":{"pipeline":"team/items@1","shape":"ItemShape@1/public","cardinality":"many",
                     "required":false,"inputs":{},"fields":{"title":"title_col"}}}}
        """.trimIndent()

    private fun slowPipePageJson(): String =
        """
        {"name":"SlowPipe","site":"budget-site","route":"/slow-pipe","title":"Slow Pipe",
         "metadata":{"description":"Deadline A","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"p1","component":"table@1","binding":"a_pipe",
            "props":{"caption":"P","columns":[{"field":"title","label":"Title"}]}},
           {"id":"r1","component":"table@1","binding":"b_rec",
            "props":{"caption":"R","columns":[{"field":"title","label":"Title"}]}}]},
         "parameters":{},
         "bindings":{
           "a_pipe":{"pipeline":"team/items@1","shape":"ItemShape@1/public","cardinality":"many",
                     "required":false,"inputs":{},"fields":{"title":"title_col"}},
           "b_rec":{"type":"slowrec","records":"ItemShape@1/public","cardinality":"many","required":true}}}
        """.trimIndent()

    private fun lockedRecPageJson(): String =
        """
        {"name":"LockedRec","site":"budget-site","route":"/locked-rec","title":"Locked Rec",
         "metadata":{"description":"Deadline B","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"r1","component":"table@1","binding":"a_rec",
            "props":{"caption":"R","columns":[{"field":"title","label":"Title"}]}},
           {"id":"p1","component":"table@1","binding":"b_pipe",
            "props":{"caption":"P","columns":[{"field":"title","label":"Title"}]}}]},
         "parameters":{},
         "bindings":{
           "a_rec":{"type":"slowrec","records":"ItemShape@1/public","cardinality":"many","required":false},
           "b_pipe":{"pipeline":"team/items@1","shape":"ItemShape@1/public","cardinality":"many",
                     "required":true,"inputs":{},"fields":{"title":"title_col"}}}}
        """.trimIndent()
}
