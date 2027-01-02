package co.datapipelines.application.pages

import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RecordBindingQuery
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.util.UUID

/**
 * Shared projected-byte budget, lookahead, fragment isolation, and monotonic deadline cancellation
 * assertions for [PagesDeliveryServicePostgresTest] (`1353-r4.1`).
 */
internal object PagesDeliveryBudgetAssertions {
    fun verifyTwoRecordBudgetAndFragmentIsolation(root: Path) {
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

    fun verifyMixedPipelineAndRecordBudget(root: Path) {
        PagesDeliveryBudgetRig(root.resolve("r41-mixed")).use { rig ->
            rig.seedPublishedRecord("gamma", "g-1", "RecordGammaValue123")
            val recBytes = rig.canonicalRowBytes("RecordGammaValue123")
            val pipeTitle = "PipelineItemValue12"
            val exactTotal = recBytes + rig.canonicalRowBytes(pipeTitle)

            val (pfId, pfDig) = rig.seedPage("PipeFirst", "/pipe-first", mixedPipeFirstPageJson())
            assertMixedExactAndOver(rig, pfId, pfDig, "/pipe-first", exactTotal)

            val (rfId, rfDig) = rig.seedPage("RecFirst", "/rec-first", mixedRecFirstPageJson())
            assertMixedExactAndOver(rig, rfId, rfDig, "/rec-first", exactTotal)
        }
    }

    fun verifyDeadlineCancellationAndRecovery(root: Path) {
        PagesDeliveryBudgetRig(root.resolve("r41-deadline")).use { rig ->
            rig.seedPublishedRecord("slowrec", "s-1", "SlowRecordTitle")
            val shortSvc = rig.deliveryService(maxProjectedBytes = 10_000L, deadlineMs = 600L)
            val recoverySvc = rig.deliveryService(maxProjectedBytes = 10_000L, deadlineMs = 3_000L)

            rig.replacePipelineTitle("PipeOkTitle")
            assertSlowPipelineDeadlineCancelsRecord(rig, shortSvc, recoverySvc)
            rig.replacePipelineTitle("PipeSecondTitle")
            assertLockedRecordDeadlineCancelsPipeline(rig, shortSvc, recoverySvc)
            assertMetadataAndPartialDeadline(rig, shortSvc, recoverySvc)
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

    fun verifyRouteLockExpiry(
        source: javax.sql.DataSource,
        customer: () -> PagesDeliveryOutcome,
        preview: () -> PagesDeliveryOutcome,
        recoverCustomer: () -> PagesDeliveryOutcome,
        recoverPreview: () -> PagesDeliveryOutcome,
    ) {
        val arms =
            listOf(
                RouteArm("customer", "site_routes", customer, recoverCustomer),
                RouteArm("preview", "workspaces", preview, recoverPreview),
            )
        for (arm in arms) {
            source.connection.use { locker -> holdRouteLock(locker, arm) }
            val outcome = arm.recover()
            check(outcome is PagesDeliveryOutcome.Html && outcome.status == 200) {
                "${arm.name}: after release of ${arm.table}: $outcome"
            }
        }
    }

    private fun holdRouteLock(
        locker: java.sql.Connection,
        arm: RouteArm,
    ) {
        locker.autoCommit = false
        try {
            locker.createStatement().use { it.execute("LOCK TABLE ${arm.table} IN ACCESS EXCLUSIVE MODE") }
            assertRouteBlocked(locker, arm)
        } finally {
            locker.rollback()
        }
    }

    private data class RouteArm(
        val name: String,
        val table: String,
        val request: () -> PagesDeliveryOutcome,
        val recover: () -> PagesDeliveryOutcome,
    )

    private fun assertRouteBlocked(
        locker: java.sql.Connection,
        arm: RouteArm,
    ) {
        val answer =
            java.util.concurrent.atomic
                .AtomicReference<PagesDeliveryOutcome>()
        val stage = "${arm.name}: under lock of ${arm.table}"
        try {
            blockedRead(locker, { arm.request().also(answer::set) })
        } catch (failure: Exception) {
            throw AssertionError("$stage: ${failure.message} outcome=${answer.get()}", failure)
        } catch (failure: AssertionError) {
            throw AssertionError("$stage: ${failure.message} outcome=${answer.get()}", failure)
        }
    }

    fun verifyOptionalPrefix(root: Path) {
        PagesDeliveryBudgetRig(root.resolve("optional-prefix")).use { rig ->
            val first = "FirstVisible"
            rig.seedPublishedRecord("slowrec", "a", first)
            rig.seedPublishedRecord("slowrec", "b", "X".repeat(512))
            assertOptionalLookahead(rig, first)
            val (id, digest) = rig.seedPage("LockedRec", "/locked-rec", lockedRecPageJson())
            val snapshot = rig.previewSnapshot(id, digest)
            val total = rig.canonicalRowBytes(first) + rig.canonicalRowBytes("PipelineItemValue12")
            for (sourceCap in listOf(120L, 1_048_576L)) {
                val rowCap = if (sourceCap == 120L) 100 else 1
                val exact = rig.deliveryService(total, maxSourceBytes = sourceCap, maxRows = rowCap)
                val over = rig.deliveryService(total - 1L, maxSourceBytes = sourceCap, maxRows = rowCap)
                assertOptionalPrefix(rig, snapshot, first, exact, over)
            }
        }
    }

    private fun assertOptionalLookahead(
        rig: PagesDeliveryBudgetRig,
        first: String,
    ) {
        val query =
            RecordBindingQuery(rig.siteId, "slowrec", rig.itemShape, listOf("title"), many = true, required = true, pageSize = 1)
        rig.openContentReader().use { db ->
            val paged = rig.recordService.readPublished(db, rig.contentSchema, query, rig.presentation)
            paged.rows.size shouldBe 1
            val optional = query.copy(required = false, maxSourceBytes = paged.sourceBytes - 1)
            val degraded = rig.recordService.readPublished(db, rig.contentSchema, optional, rig.presentation)
            degraded.optionalBindingFailed shouldBe true
            degraded.projectedBytes shouldBe EditorialValidation.canonicalRowBytes(paged.rows.first().values)
            degraded.projectedBytes shouldBe rig.canonicalRowBytes(first)
        }
    }

    private fun assertOptionalPrefix(
        rig: PagesDeliveryBudgetRig,
        snapshot: PreviewSnapshot,
        first: String,
        exact: PagesDeliveryService,
        over: PagesDeliveryService,
    ) {
        for (preview in listOf(false, true)) {
            fun read(service: PagesDeliveryService): PagesDeliveryOutcome =
                if (preview) {
                    service.renderPreview(snapshot, emptyMap())
                } else {
                    service.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/locked-rec", emptyMap())
                }
            val calls = rig.pipelineCalls.get()
            val fit = read(exact) as PagesDeliveryOutcome.Html
            rig.pipelineCalls.get() - calls shouldBe 1
            val html = fit.body.toString(Charsets.UTF_8)
            html shouldContain "PipelineItemValue12"
            check(first !in html)
            val overflow = read(over) as PagesDeliveryOutcome.Refused
            overflow.status shouldBe 413
            overflow.setting shouldBe LimitSetting.MAX_PROJECTED_BYTES.key
        }
    }

    private fun assertMetadataAndPartialDeadline(
        rig: PagesDeliveryBudgetRig,
        shortSvc: PagesDeliveryService,
        recoverySvc: PagesDeliveryService,
    ) {
        val pipeDesign = slowPipePageJson().replace("SlowPipe", "PartialPipe").replace("/slow-pipe", "/partial-pipe")
        val (slowPageId, slowPageHash) = rig.seedPage("PartialPipe", "/partial-pipe", pipeDesign)
        val recordDesign = lockedRecPageJson().replace("LockedRec", "Partial").replace("/locked-rec", "/partial")
        val (id, digest) = rig.seedPage("Partial", "/partial", recordDesign)
        val preview = rig.previewSnapshot(id, digest)
        val customer = { shortSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/partial", emptyMap()) }
        val requests =
            listOf(
                customer to { recoverySvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/partial", emptyMap()) },
                { shortSvc.renderPreview(preview, emptyMap()) } to { recoverySvc.renderPreview(preview, emptyMap()) },
            )
        for ((request, recover) in requests) {
            (recover() as PagesDeliveryOutcome.Html).status shouldBe 200
            for (table in listOf("shapes", "site_exposure_grants")) {
                rig.holdMetadataLock(table).use { lock ->
                    blockedRead(lock, request)
                    lock.rollback()
                }
            }
            (recover() as PagesDeliveryOutcome.Html).status shouldBe 200
            rig.holdMarkerLock().use { marker ->
                rig.holdContentTableLock().use { rows ->
                    blockedRead(rows, request, marker)
                    rows.rollback()
                }
            }
            rig.holdContentTableLock().use { first ->
                rig.holdPipelineLock().use { second ->
                    blockedRead(second, request, first)
                    second.rollback()
                }
            }
            rig.holdPipelineLock().use { first ->
                rig.holdContentTableLock().use { second ->
                    val pipelineFirst = rig.previewSnapshot(slowPageId, slowPageHash)
                    blockedRead(second, {
                        if (request === customer) {
                            shortSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/partial-pipe", emptyMap())
                        } else {
                            shortSvc.renderPreview(pipelineFirst, emptyMap())
                        }
                    }, first)
                    second.rollback()
                }
            }
        }
        (recoverySvc.renderPreview(preview, emptyMap()) as PagesDeliveryOutcome.Html).status shouldBe 200
    }

    private fun blockedRead(
        lock: java.sql.Connection,
        request: () -> PagesDeliveryOutcome,
        first: java.sql.Connection? = null,
    ): PagesDeliveryOutcome.Refused {
        val start = System.nanoTime()
        val task =
            java.util.concurrent.CompletableFuture
                .supplyAsync(request)
        if (first != null) {
            val firstPid = awaitBlockedBackend(first, task, start)
            val entered =
                java.util.concurrent.TimeUnit.NANOSECONDS
                    .toMillis(System.nanoTime() - start)
            println("First lock entered at ${entered}ms")
            println("Partial budget phase entered by backend=$firstPid")
            val delay =
                350L -
                    java.util.concurrent.TimeUnit.NANOSECONDS
                        .toMillis(System.nanoTime() - start)
            if (delay > 0) Thread.sleep(delay)
            first.rollback()
            println("First lock released at ${java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)}ms")
        }
        val pid = awaitBlockedBackend(lock, task, start)
        val result = task.get(850L, java.util.concurrent.TimeUnit.MILLISECONDS) as PagesDeliveryOutcome.Refused
        result.status shouldBe 503
        result.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        lock.createStatement().use { st ->
            var active: Int
            do {
                st.execute("SELECT pg_stat_clear_snapshot()")
                active =
                    st
                        .executeQuery(
                            "SELECT count(*) FROM pg_stat_activity WHERE pid = $pid AND (state = 'active' OR xact_start IS NOT NULL)",
                        ).use { rs ->
                            check(rs.next())
                            rs.getInt(1)
                        }
                if (active > 0) Thread.sleep(5)
            } while (active > 0 && System.nanoTime() - start < 850_000_000L)
            active shouldBe 0
        }
        check(System.nanoTime() - start < 850_000_000L) { "Read exceeded original deadline window" }
        val elapsedMs =
            java.util.concurrent.TimeUnit.NANOSECONDS
                .toMillis(System.nanoTime() - start)
        println("SQL lock witness backend=$pid status=${result.status} elapsedMs=$elapsedMs activeOrInTransaction=0")
        return result
    }

    private fun awaitBlockedBackend(
        lock: java.sql.Connection,
        task: java.util.concurrent.CompletableFuture<PagesDeliveryOutcome>,
        start: Long,
    ): Int {
        val stop = start + 800_000_000L
        lock.createStatement().use { st ->
            while (System.nanoTime() < stop && !task.isDone) {
                st.execute("SELECT pg_stat_clear_snapshot()")
                val pid = blockedPid(st)
                if (pid != null) return pid
                Thread.sleep(5)
            }
        }
        val outcome = task.getNow(null)
        val spentMs =
            java.util.concurrent.TimeUnit.NANOSECONDS
                .toMillis(System.nanoTime() - start)
        val code = (outcome as? PagesDeliveryOutcome.Refused)?.code
        error("Expected lock wait after ${spentMs}ms, got ${outcome?.javaClass?.simpleName} code=$code")
    }

    private fun blockedPid(statement: java.sql.Statement): Int? =
        statement
            .executeQuery(
                "SELECT pid FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)) AND wait_event_type = 'Lock'",
            ).use { rs -> if (rs.next()) rs.getInt(1) else null }

    private fun assertSlowPipelineDeadlineCancelsRecord(
        rig: PagesDeliveryBudgetRig,
        shortSvc: PagesDeliveryService,
        recoverySvc: PagesDeliveryService,
    ) {
        val (pfId, pfDig) = rig.seedPage("SlowPipe", "/slow-pipe", slowPipePageJson())
        val pfSnap = rig.previewSnapshot(pfId, pfDig)
        (recoverySvc.renderPreview(pfSnap, emptyMap()) as PagesDeliveryOutcome.Html).status shouldBe 200
        val readsBefore =
            rig.recordService.counters.publishedReads
                .get()
        rig.holdPipelineLock().use { lockConn ->
            val c503 =
                blockedRead(
                    lockConn,
                    { shortSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/slow-pipe", emptyMap()) },
                )
            c503.status shouldBe 503
            c503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            val p503 = blockedRead(lockConn, { shortSvc.renderPreview(pfSnap, emptyMap()) })
            p503.status shouldBe 503
            p503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.recordService.counters.publishedReads
                .get() shouldBe readsBefore
            lockConn.rollback()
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
                blockedRead(
                    lockConn,
                    { shortSvc.renderCustomer(rig.workspaceId, rig.siteId, rig.customerOrigin, "/locked-rec", emptyMap()) },
                )
            c503.status shouldBe 503
            c503.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            val p503 = blockedRead(lockConn, { shortSvc.renderPreview(rfSnap, emptyMap()) })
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
                     "required":true,"inputs":{},"fields":{"title":"title_col"},
                     "paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}},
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
                     "required":false,"inputs":{},"fields":{"title":"title_col"},
                     "paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}}}}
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
                     "required":false,"inputs":{},"fields":{"title":"title_col"},
                     "paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}},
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
                     "required":true,"inputs":{},"fields":{"title":"title_col"},
                     "paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}}}}
        """.trimIndent()
}
