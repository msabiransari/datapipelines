package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.PagesActiveReadContext
import co.datapipelines.application.pages.PagesAdmissionAcquireResult
import co.datapipelines.application.pages.PagesBindingReadOutcome
import co.datapipelines.application.pages.PagesCoordinatorReadResult
import co.datapipelines.application.pages.PagesExecutionAdmission
import co.datapipelines.application.pages.PagesExecutionAdmissionHandle
import co.datapipelines.application.pages.PagesLiveReadRequest
import co.datapipelines.application.pages.PagesProbeResult
import co.datapipelines.application.pages.PagesReadContext
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.application.pages.PagesReadLimits
import co.datapipelines.application.pages.PagesSelectionProbeRequest
import co.datapipelines.application.pages.PagesWholeReadFailure
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * P6 (#1352) integration scenarios (Tests 5–7):
 * 5. A2 single-command probe lifetime, confirmed-full 429, withheld vs unreadable 503, overlap shift,
 *    zero history/Redis writes, log redaction, disconnect cancellation.
 * 6. Post-admission real `ScriptEvaluationPool(size=1, queue=1)` exhaustion (429), sub-second real
 *    GraalJS & JSONata cancellation with controlled clock, JDBC timeout vs drained-pool DB outage.
 * 7. Absent domestic currency local-money private release, missing slice-2 order column (409),
 *    fixed-money control, empty-result currency sibling checks & `PresentationCallError` private 500.
 */
@Suppress("LargeClass", "LongMethod", "TooManyFunctions")
internal object PagesSourceProbeAndScriptScenarios {
    fun runA2ProbeLifecycleAdmissionAndZeroHistory(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        parentNestedPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val logCapture = SnapshotListAppender()
        val rootLogger = LoggerFactory.getLogger("co.datapipelines") as ch.qos.logback.classic.Logger
        rootLogger.addAppender(logCapture)
        logCapture.start()
        try {
            val slowCancelTpl = "p6_disc_slow_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
            rig.createAndReleaseSqlTemplate(
                slowCancelTpl,
                "SELECT staff_id, display_name, job_title FROM public.staff, pg_sleep(1.5) ORDER BY staff_id LIMIT 1",
            )
            val slowCancelPipe =
                rig.createAndReleasePipeline(
                    name = "p6-disc-slow-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    nodes =
                        listOf(
                            mapOf(
                                "id" to "q",
                                "type" to "DQL",
                                "source" to dsFact.name,
                                "template" to mapOf("id" to slowCancelTpl, "version" to 1),
                                "output" to mapOf("target" to "caller"),
                            ),
                        ),
                )
            val beforeHistory = rig.countHistoryAndRedis()
            val multiPageableBody =
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = parentNestedPipe.name,
                    pageSize = 2,
                    optionalPrimary = true,
                    extraBinding = "required_dir" to dirPipe.name,
                    extraBindingOptional = false,
                    extraBindingPageable = true,
                    route = "/a2-probe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    nameSuffix = "A2",
                )

            // 1. Confirmed-full pre-dispatch -> 429 page.busy Retry-After: 1 with ZERO dispatches!
            val dispatches = AtomicInteger(0)
            val fullReader =
                rig.stockReader.withAdmission(
                    rig.confirmedFullAdmission(),
                    onExecutionStarted = { dispatches.incrementAndGet() },
                )
            val fullCoord = PagesReadCoordinator(fullReader, rig.confirmedFullAdmission())
            val compiledMulti = rig.compileWith(multiPageableBody, DesignOperation.RELEASE, reader = fullReader) as CompileResult.Compiled
            val pres = PagesPresentations.productionDefault("USD")
            val fullRes =
                fullCoord.probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = compiledMulti,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    ),
                ) as PagesProbeResult.Refused
            fullRes.status shouldBe 429
            fullRes.code shouldBe PagesErrorCodes.PAGE_BUSY
            fullRes.retryAfterSeconds shouldBe 1
            dispatches.get() shouldBe 0

            // 2. (#1352-r2.2) Actual PageReleaseService.release / DesignCommands.release path:
            //    - Upfront all-binding required input validation (binding 2 invalid -> 409 naming binding 2, 0 acqs, 0 dispatches!)
            //    - Single command admission lifetime + original deadlineNanos across all 4 slices (2 bindings x 2 slices)
            //    - Refusals on withheld (503), confirmed-full (429), admission loss/deadline mid-slice (503),
            //      and post-slice at beforeTransitionCommit (admission 503, deadline 503, cert withdrawal 409, grant revoke 409)
            //    - Exact unchanged draft hash / revision / current_version on DB readback for every refusal!
            val acqCount = AtomicInteger(0)
            val admCurrent = AtomicBoolean(true)
            val releaseDispatches = AtomicInteger(0)
            val clockOffsetNanos = AtomicLong(0L)
            val sharedClock = { System.nanoTime() + clockOffsetNanos.get() }
            val sharedAdmission =
                rig.permissiveAdmission(
                    onAcquire = { acqCount.incrementAndGet() },
                    isCurrent = { admCurrent.get() },
                )
            val okReader =
                rig.stockReader.withAdmission(
                    admission = sharedAdmission,
                    nanoClock = sharedClock,
                    onExecutionStarted = { releaseDispatches.incrementAndGet() },
                )
            val okComp =
                DesignCompilation(
                    Pages.compiler(),
                    rig.pipelineRepository,
                    okReader,
                    DesignLimits(),
                    pres,
                    nanoClock = sharedClock,
                )
            val okCommands = rig.customDesignCommands(okComp)
            val okReleaseSvc =
                co.datapipelines.application.pages
                    .PageReleaseService(okCommands)
            val okCoord = PagesReadCoordinator(okReader, sharedAdmission, nanoClock = sharedClock)
            val approvedMap = mapOf(dsFact.name to dsFact.incarnationId)

            // 2a. Invalid later-binding (binding 2) required probe input -> 409 naming binding 2, 0 admissions, 0 dispatches, 0 writes!
            val reqParamPipe =
                rig.createAndReleasePipeline(
                    name = "p6-req-probe-input-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    parameters =
                        mapOf(
                            "job" to mapOf("type" to "STRING", "required" to true),
                            "start_row" to mapOf("type" to "INTEGER", "required" to true),
                            "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        ),
                    nodes =
                        listOf(
                            mapOf(
                                "id" to "q",
                                "type" to "DQL",
                                "source" to dsFact.name,
                                "template" to mapOf("id" to "p6_dir_sql", "version" to 1),
                                "output" to mapOf("target" to "caller"),
                            ),
                        ),
                )
            val badLaterBindingBody =
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = dirPipe.name,
                    pageSize = 2,
                    extraBinding = "second_missing_req" to reqParamPipe.name,
                    extraBindingOptional = false,
                    extraBindingPageable = true,
                    route = "/a2-bad-later-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    nameSuffix = "A2BadLater",
                )
            val (badLaterAddr, badLaterHead, badLaterDigest) = rig.savePageDraft(badLaterBindingBody, compilation = okComp)
            val badLaterBefore = rig.readPageState(badLaterAddr)
            acqCount.set(0)
            releaseDispatches.set(0)
            val badLaterEx =
                shouldThrow<DatapipelinesException> {
                    okReleaseSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = badLaterAddr.id,
                        expected = ExpectedDesign(1, badLaterDigest, badLaterHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                    )
                }
            badLaterEx.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
            badLaterEx.details["binding_id"] shouldBe "second_missing_req"
            acqCount.get() shouldBe 0
            releaseDispatches.get() shouldBe 0
            rig.readPageState(badLaterAddr) shouldBe badLaterBefore

            // Save releasable multi-pageable draft (optional nested parent + required root dir) for real P2 release refusals & control!
            val (pageAddr, savedHead, savedDigest) = rig.savePageDraft(multiPageableBody, compilation = okComp)
            val savedBefore = rig.readPageState(pageAddr)

            // 2b. Withheld admission on real PageReleaseService.release -> 503, 0 dispatches, unchanged DB state!
            val stockReleaseSvc =
                co.datapipelines.application.pages
                    .PageReleaseService(rig.customDesignCommands(rig.designCompilation))
            val withheldReleaseEx =
                shouldThrow<DatapipelinesException> {
                    stockReleaseSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = pageAddr.id,
                        expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                    )
                }
            withheldReleaseEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(pageAddr) shouldBe savedBefore

            // 2c. Confirmed-full admission on real PageReleaseService.release -> 429 page.busy Retry-After: 1, 0 dispatches!
            dispatches.set(0)
            val fullComp = DesignCompilation(Pages.compiler(), rig.pipelineRepository, fullReader, DesignLimits(), pres)
            val fullRelSvc =
                co.datapipelines.application.pages
                    .PageReleaseService(rig.customDesignCommands(fullComp))
            val fullRelEx =
                shouldThrow<DatapipelinesException> {
                    fullRelSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = pageAddr.id,
                        expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                    )
                }
            fullRelEx.code shouldBe PagesErrorCodes.PAGE_BUSY
            fullRelEx.details["retry_after_seconds"] shouldBe 1
            dispatches.get() shouldBe 0
            rig.readPageState(pageAddr) shouldBe savedBefore

            // 2d. Admission lost between slices (before nested child / binding 2) on real PageReleaseService.release -> 503, unchanged DB!
            val sliceCountMid = AtomicInteger(0)
            val midAdmEx =
                shouldThrow<DatapipelinesException> {
                    okReleaseSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = pageAddr.id,
                        expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                        onSliceDispatched = { _, _, _, _ ->
                            if (sliceCountMid.incrementAndGet() >= 2) admCurrent.set(false)
                        },
                    )
                }
            midAdmEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(pageAddr) shouldBe savedBefore
            admCurrent.set(true)

            // 2e. Deadline expiry between slices on real PageReleaseService.release -> 503, unchanged DB!
            val sliceCountExp = AtomicInteger(0)
            val midExpEx =
                shouldThrow<DatapipelinesException> {
                    okReleaseSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = pageAddr.id,
                        expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                        onSliceDispatched = { _, _, _, _ ->
                            if (sliceCountExp.incrementAndGet() >= 2) clockOffsetNanos.addAndGet(TimeUnit.SECONDS.toNanos(5))
                        },
                    )
                }
            midExpEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(pageAddr) shouldBe savedBefore
            clockOffsetNanos.set(0L)

            // 2f. Refusals AFTER the final slice at beforeTransitionCommit (under final writer lock before repository.transition!):
            //     (i) Admission loss after final slice -> 503, unchanged DB!
            val afterSliceAdmEx =
                shouldThrow<DatapipelinesException> {
                    okReleaseSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = pageAddr.id,
                        expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                        beforeTransitionCommit = { admCurrent.set(false) },
                    )
                }
            afterSliceAdmEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(pageAddr) shouldBe savedBefore
            admCurrent.set(true)

            //     (ii) Deadline expiry after final slice -> 503, unchanged DB!
            val afterSliceExpEx =
                shouldThrow<DatapipelinesException> {
                    okReleaseSvc.release(
                        workspaceId = rig.workspaceId,
                        pageId = pageAddr.id,
                        expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                        actor = rig.adminId,
                        approvedSources = approvedMap,
                        beforeTransitionCommit = { clockOffsetNanos.addAndGet(TimeUnit.SECONDS.toNanos(5)) },
                    )
                }
            afterSliceExpEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(pageAddr) shouldBe savedBefore
            clockOffsetNanos.set(0L)

            //     (iii) Certification withdrawal after final slice -> 409 naming binding_id, unchanged DB!
            try {
                val afterSliceCertEx =
                    shouldThrow<DatapipelinesException> {
                        okReleaseSvc.release(
                            workspaceId = rig.workspaceId,
                            pageId = pageAddr.id,
                            expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                            actor = rig.adminId,
                            approvedSources = approvedMap,
                            beforeTransitionCommit = { rig.withdrawCertification(dsFact) },
                        )
                    }
                afterSliceCertEx.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
                afterSliceCertEx.details["binding_id"] shouldBe "people"
                rig.readPageState(pageAddr) shouldBe savedBefore
            } finally {
                rig.certify(dsFact, "p6-primary-staff-cert")
            }

            //     (iv) Workspace grant revocation after final slice -> 409 naming binding_id, unchanged DB!
            try {
                val afterSliceGrantEx =
                    shouldThrow<DatapipelinesException> {
                        okReleaseSvc.release(
                            workspaceId = rig.workspaceId,
                            pageId = pageAddr.id,
                            expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                            actor = rig.adminId,
                            approvedSources = approvedMap,
                            beforeTransitionCommit = {
                                rig.jdbc.update(
                                    "DELETE FROM public.datasource_workspaces WHERE datasource_name = ? AND workspace_id = ?",
                                    dsFact.name,
                                    rig.workspaceId,
                                )
                            },
                        )
                    }
                afterSliceGrantEx.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
                afterSliceGrantEx.details["binding_id"] shouldBe "people"
                rig.readPageState(pageAddr) shouldBe savedBefore
            } finally {
                rig.jdbc.update(
                    "INSERT INTO public.datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                        "VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                    dsFact.name,
                    rig.workspaceId,
                    rig.adminId,
                )
                // Re-certify live generation after grant re-insertion bumped datasources.generation!
                rig.certify(rig.datasourceFact(dsFact.name), "p6-primary-staff-cert-reissued")
            }

            //     (v) Held metadata certification register at final writer-lock check (DesignCompilation.verifyBindingCertifications)
            //         under handle.deadlineNanos -> 503 page.unavailable on time with completely unchanged DB state (#1352-r2.4)!
            val lockDsFact = rig.datasourceFact(dsFact.name)
            val lockApproved = mapOf(lockDsFact.name to lockDsFact.incarnationId)
            var certLockConn: java.sql.Connection? = null
            try {
                val tLockStart = System.nanoTime()
                val afterSliceMetaTimeoutEx =
                    shouldThrow<DatapipelinesException> {
                        okReleaseSvc.release(
                            workspaceId = rig.workspaceId,
                            pageId = pageAddr.id,
                            expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                            actor = rig.adminId,
                            approvedSources = lockApproved,
                            beforeTransitionCommit = {
                                val locker =
                                    java.sql.DriverManager.getConnection(
                                        SharedE2e.postgres.jdbcUrl,
                                        SharedE2e.postgres.username,
                                        SharedE2e.postgres.password,
                                    )
                                locker.autoCommit = false
                                locker.createStatement().use { st ->
                                    st.execute("LOCK TABLE public.pages_source_certifications IN ACCESS EXCLUSIVE MODE")
                                }
                                certLockConn = locker
                                // Leave ~200ms of the original 3000ms probe handle budget so verifyBindingCertifications times out cleanly.
                                clockOffsetNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(2_750L))
                            },
                        )
                    }
                afterSliceMetaTimeoutEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tLockStart) < 1_500L) shouldBe true
                rig.readPageState(pageAddr) shouldBe savedBefore
            } finally {
                clockOffsetNanos.set(0L)
                runCatching { certLockConn?.rollback() }
                runCatching { certLockConn?.close() }
            }

            // 2g. Persisted positive control through actual PageReleaseService.release:
            //     1 admission acquisition, exact original handle.deadlineNanos observed across all 4 slices -> RELEASED version = 1!
            val currentDsFact = rig.datasourceFact(dsFact.name)
            val currentApproved = mapOf(currentDsFact.name to currentDsFact.incarnationId)
            acqCount.set(0)
            val sliceLog = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, Long>>()
            val releasedHead =
                okReleaseSvc.release(
                    workspaceId = rig.workspaceId,
                    pageId = pageAddr.id,
                    expected = ExpectedDesign(1, savedDigest, savedHead.revision),
                    actor = rig.adminId,
                    approvedSources = currentApproved,
                    onSliceDispatched = { bId, _, admId, dl -> sliceLog += Triple(bId, admId, dl) },
                )
            acqCount.get() shouldBe 1
            sliceLog.size shouldBe 4
            sliceLog.map { it.second }.distinct().size shouldBe 1
            sliceLog.map { it.third }.distinct().size shouldBe 1
            releasedHead.currentVersion shouldBe 1
            rig.readPageState(pageAddr).let { st ->
                st.currentVersion shouldBe 1
                st.status shouldBe "RELEASED"
            }

            // 4. Withheld at entry (AdmissionRefused) distinct pre-mapping reason at coordinator!
            val withheldRes =
                rig.stockCoordinator.probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = compiledMulti,
                        presentation = pres,
                        approvedSources = currentApproved,
                    ),
                ) as PagesProbeResult.Refused
            withheldRes.status shouldBe 503
            withheldRes.wholeReadFailure shouldBe PagesWholeReadFailure.AdmissionRefused

            // 5. Mid-probe overlap shift between slices 1 and 2 -> 409 naming binding_id, then retry succeeds.
            val dirCompiled =
                rig.compileWith(
                    PagesSourceTestRig.directoryPageJson(dirPipe.name, pageSize = 2),
                    DesignOperation.RELEASE,
                    reader = okReader,
                ) as CompileResult.Compiled
            val overlapShifted =
                try {
                    okCoord.probeSelection(
                        PagesSelectionProbeRequest(
                            workspaceId = rig.workspaceId,
                            site = "community",
                            compiled = dirCompiled,
                            presentation = pres,
                            approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                            onSliceDispatched = { _, offset, _, _ ->
                                if (offset == 1L) {
                                    // Insert row with staff_id=0 between slice (0,2) and slice (1,2) so overlap shifts!
                                    rig.withCustomerAdmin { conn ->
                                        conn.createStatement().use { st ->
                                            val insertSql =
                                                "INSERT INTO public.staff " +
                                                    "(staff_id, display_name, job_title, bio, salary_amount, salary_currency) " +
                                                    "VALUES (0, 'Zed', 'Engineer', 'shift-marker', 99.00, 'USD')"
                                            st.execute(insertSql)
                                        }
                                    }
                                }
                            },
                        ),
                    )
                } finally {
                    rig.withCustomerAdmin { conn ->
                        conn.createStatement().use { st -> st.execute("DELETE FROM public.staff WHERE staff_id = 0") }
                    }
                }
            val shiftRefused = overlapShifted.shouldBeInstanceOf<PagesProbeResult.Refused>()
            shiftRefused.status shouldBe 409
            shiftRefused.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
            shiftRefused.bindingId shouldBe "people"

            // Retry after writes cease succeeds!
            okCoord
                .probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = dirCompiled,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    ),
                ).shouldBeInstanceOf<PagesProbeResult.Passed>()

            // 6. Disconnect cancellation of one read leaves sibling read completely unaffected!
            val slowCompiled =
                rig.compileWith(
                    PagesSourceTestRig.directoryPageJson(slowCancelPipe.name, pageable = false),
                    DesignOperation.RELEASE,
                    reader = okReader,
                ) as CompileResult.Compiled
            val disconnected = AtomicBoolean(false)
            val pool = Executors.newFixedThreadPool(2)
            val cancelFuture =
                pool.submit<PagesCoordinatorReadResult> {
                    okCoord.read(
                        PagesLiveReadRequest(
                            workspaceId = rig.workspaceId,
                            site = "community",
                            compiled = slowCompiled,
                            purpose = ReadPurpose.SITE_READ,
                            presentation = pres,
                            approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                            externalCancelled = { disconnected.get() },
                        ),
                    )
                }
            val healthyFuture =
                pool.submit<PagesCoordinatorReadResult> {
                    okCoord.read(
                        PagesLiveReadRequest(
                            workspaceId = rig.workspaceId,
                            site = "community",
                            compiled = dirCompiled,
                            purpose = ReadPurpose.SITE_READ,
                            presentation = pres,
                            approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        ),
                    )
                }
            Thread.sleep(100)
            disconnected.set(true)
            val healthyRes = healthyFuture.get(3, TimeUnit.SECONDS)
            healthyRes.shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
            cancelFuture.get(3, TimeUnit.SECONDS).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
            pool.shutdownNow()

            // 7. Zero pipeline_executions, execution_events, and zero new Redis keys written across all depths!
            val afterHistory = rig.countHistoryAndRedis()
            afterHistory.executions shouldBe beforeHistory.executions
            afterHistory.events shouldBe beforeHistory.events
            (afterHistory.redisKeys <= beforeHistory.redisKeys) shouldBe true

            // 8. Log redaction: captured logs contain NO seeded payload or parameter markers!
            val logLines = logCapture.messages()
            logLines.none { it.contains("marker-alpha") || it.contains("marker-beta") } shouldBe true
        } finally {
            rootLogger.detachAppender(logCapture)
            logCapture.stop()
        }
    }

    fun runPostAdmissionScriptPoolSubSecondAndJdbcOutage(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        // 1. Real SCRIPT templates: fast marker JS, slow JS (GraalJS), and slow JSONata!
        val markerJsTpl = "p6_js_marker_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseScriptTemplate(
            id = markerJsTpl,
            type = "javascript",
            body = """return [{ staff_id: 1, display_name: "js-fresh-marker", job_title: "Engineer" }];""",
            contract = scriptTableContract(),
            tests = scriptTableTests("js-fresh-marker"),
        )
        val markerJsPipe =
            rig.createAndReleasePipeline(
                name = "p6-js-marker-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters = mapOf("tag" to mapOf("type" to "STRING", "required" to false, "default" to "m")),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "s",
                            "type" to "SCRIPT",
                            "template" to mapOf("id" to markerJsTpl, "version" to 1),
                            "inputs" to mapOf("tag" to "\$tag"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        val slowJsTpl = "p6_js_slow_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseScriptTemplate(
            id = slowJsTpl,
            type = "javascript",
            body =
                """
                if (input.inputs.spin) {
                  const s = "abcdef".repeat(2000);
                  for (let i = 0; i < 50000; i++) { s.split("").reverse().join(""); }
                  return [{ staff_id: 1, display_name: "done-js", job_title: "Engineer" }];
                }
                return [{ staff_id: 1, display_name: "fast-js", job_title: "Engineer" }];
                """.trimIndent(),
            contract =
                mapOf(
                    "mode" to "table",
                    "inputs" to mapOf("spin" to mapOf("kind" to "value", "type" to "BOOLEAN")),
                    "output" to scriptTableOutput(),
                ),
            tests =
                listOf(
                    mapOf(
                        "name" to "fast",
                        "input" to mapOf("inputs" to mapOf("spin" to false)),
                        "expect" to
                            mapOf("output" to listOf(mapOf("staff_id" to 1, "display_name" to "fast-js", "job_title" to "Engineer"))),
                    ),
                ),
        )
        val slowJsPipe =
            rig.createAndReleasePipeline(
                name = "p6-js-slow-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters = mapOf("spin" to mapOf("type" to "BOOLEAN", "required" to false, "default" to true)),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "s",
                            "type" to "SCRIPT",
                            "template" to mapOf("id" to slowJsTpl, "version" to 1),
                            "inputs" to mapOf("spin" to "\$spin"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        val slowJsonataTpl = "p6_jsonata_slow_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseScriptTemplate(
            id = slowJsonataTpl,
            type = "jsonata",
            body =
                """
                inputs.spin
                  ? (([1..2000] ~> ${'$'}map(function(${'$'}a) { [1..2000] ~> ${'$'}map(function(${'$'}b) { ${'$'}a * ${'$'}b }) }))[0][0] < 0 ? [] : [{"staff_id": 1, "display_name": "slow-jsonata", "job_title": "Engineer"}])
                  : [{"staff_id": 1, "display_name": "fast-jsonata", "job_title": "Engineer"}]
                """.trimIndent(),
            contract =
                mapOf(
                    "mode" to "table",
                    "inputs" to mapOf("spin" to mapOf("kind" to "value", "type" to "BOOLEAN")),
                    "output" to scriptTableOutput(),
                ),
            tests =
                listOf(
                    mapOf(
                        "name" to "fast",
                        "input" to mapOf("inputs" to mapOf("spin" to false)),
                        "expect" to
                            mapOf("output" to listOf(mapOf("staff_id" to 1, "display_name" to "fast-jsonata", "job_title" to "Engineer"))),
                    ),
                ),
        )
        val slowJsonataPipe =
            rig.createAndReleasePipeline(
                name = "p6-jsonata-slow-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters = mapOf("spin" to mapOf("type" to "BOOLEAN", "required" to false, "default" to true)),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "s",
                            "type" to "SCRIPT",
                            "template" to mapOf("id" to slowJsonataTpl, "version" to 1),
                            "inputs" to mapOf("spin" to "\$spin"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        // 2. Occupied real ScriptEvaluationPool(size=1, queue=1) -> SourceCapacityExhausted -> 429 page.busy Retry-After: 1
        //    discarding healthy sibling EVEN when SCRIPT binding is optional!
        val harness = rig.isolatedScriptPoolHarness(size = 1, queue = 1)
        try {
            val coord = PagesReadCoordinator(harness.reader, rig.permissiveAdmission())
            val optScriptWithHealthySibling =
                rig.compileWith(
                    PagesSourceTestRig.directoryPageJson(
                        pipelineName = markerJsPipe.name,
                        pageable = false,
                        optionalPrimary = true,
                        extraBinding = "healthy_sib" to dirPipe.name,
                        extraBindingPageable = true,
                    ),
                    DesignOperation.RELEASE,
                    reader = harness.reader,
                ) as CompileResult.Compiled

            val entered = CountDownLatch(1)
            val releaseSlot = CountDownLatch(1)
            val holder = harness.occupySlotAtBarrier(entered, releaseSlot)
            entered.await(3, TimeUnit.SECONDS) shouldBe true

            val pres = PagesPresentations.productionDefault("USD")
            val capRefused =
                coord.read(
                    PagesLiveReadRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = optScriptWithHealthySibling,
                        purpose = ReadPurpose.SITE_READ,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        limits = PagesReadLimits(deadlineMs = 2000L),
                    ),
                ) as PagesCoordinatorReadResult.Refused
            capRefused.status shouldBe 429
            capRefused.code shouldBe PagesErrorCodes.PAGE_BUSY
            capRefused.retryAfterSeconds shouldBe 1
            capRefused.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.SourceCapacityExhausted>()

            releaseSlot.countDown()
            holder.get(3, TimeUnit.SECONDS)

            // Retry after release succeeds with both JS marker and healthy sibling!
            val retryOk =
                coord.read(
                    PagesLiveReadRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = optScriptWithHealthySibling,
                        purpose = ReadPurpose.SITE_READ,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        limits = PagesReadLimits(deadlineMs = 2500L),
                    ),
                ) as PagesCoordinatorReadResult.Success
            ((retryOk.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.single()["name"] as PagesValue.Text)
                .value shouldBe "js-fresh-marker"

            // 3. (#1352-r2.10) Discriminating sub-second real GraalJS & real JSONata nested worker timelines:
            //    node wallClock=3000ms > request deadline=650ms, slot held ~300ms -> enters engine with ~350ms left;
            //    asserts slotWaitStart < engineStart, workerEnd - slotWaitStart < 1050ms, workerEnd - engineStart < 650ms,
            //    followUpStart >= workerEnd, followUpStart - caller503At < 250ms, plus unchanged persisted P2 release draft!
            val nestedSlowJs =
                rig.createAndReleasePipeline(
                    name = "p6-nested-slow-js-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    parameters = mapOf("spin" to mapOf("type" to "BOOLEAN", "required" to false, "default" to true)),
                    nodes =
                        listOf(
                            mapOf(
                                "id" to "call_slow_js",
                                "type" to "PIPELINE",
                                "pipeline" to mapOf("name" to slowJsPipe.name, "version" to 1),
                                "parameters" to mapOf("spin" to "\${spin}"),
                                "output" to mapOf("target" to "caller"),
                            ),
                        ),
                )
            val nestedSlowJsonata =
                rig.createAndReleasePipeline(
                    name = "p6-nested-slow-jsonata-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    parameters = mapOf("spin" to mapOf("type" to "BOOLEAN", "required" to false, "default" to true)),
                    nodes =
                        listOf(
                            mapOf(
                                "id" to "call_slow_jsonata",
                                "type" to "PIPELINE",
                                "pipeline" to mapOf("name" to slowJsonataPipe.name, "version" to 1),
                                "parameters" to mapOf("spin" to "\${spin}"),
                                "output" to mapOf("target" to "caller"),
                            ),
                        ),
                )
            val subSecondHarness = rig.isolatedScriptPoolHarness(size = 1, queue = 2)
            try {
                verifySubSecondScriptRun(rig, subSecondHarness, nestedSlowJs, markerJsPipe, "GraalJS")
                verifySubSecondScriptRun(rig, subSecondHarness, nestedSlowJsonata, markerJsPipe, "JSONata")
            } finally {
                subSecondHarness.shutdown()
            }
        } finally {
            harness.shutdown()
        }

        // 4. (#1352-r2.10) Paired controlled-clock queued-wait controls (size=1, queue=2, sole slot held, 0 engine starts on BOTH)
        //    across BOTH nested live read AND actual persisted P2 release probe!
        verifyControlledClockAndShorterNodeCapPair(rig)

        // 5. (#1352-r2.3) Real-reader full-pool short JDBC connectionTimeout vs drained-pool unreachable proxy outage (0 held)
        //    vs budget-led pending-at-deadline saturation -> probe DB readback & recovered retries!
        verifyJdbcTimeoutAndOutageMapping(rig, dsFact, dirPipe)
    }

    private fun verifySubSecondScriptRun(
        rig: PagesSourceTestRig,
        harness: PagesSourceTestRig.IsolatedScriptHarness,
        slowPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        markerPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        label: String,
    ) {
        val coord = PagesReadCoordinator(harness.reader, rig.permissiveAdmission())
        val pres = PagesPresentations.productionDefault("USD")
        val slowPageBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = slowPipe.name,
                pageable = false,
                optionalPrimary = true,
                route = "/subsec-${label.lowercase()}-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nameSuffix = "SubSec$label",
            )
        val slowCompiled = rig.compileWith(slowPageBody, DesignOperation.RELEASE, reader = harness.reader) as CompileResult.Compiled
        val markerCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(markerPipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = harness.reader,
            ) as CompileResult.Compiled

        // Warm GraalJS/JSONata engine once so JIT/context init does not skew sub-second timing measurements!
        coord
            .read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = markerCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = emptyMap(),
                    limits = PagesReadLimits(deadlineMs = 2500L),
                ),
            ).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

        harness.observer.reset()
        val entered = CountDownLatch(1)
        val releaseSlot = CountDownLatch(1)
        val holder = harness.occupySlotAtBarrier(entered, releaseSlot)
        entered.await(3, TimeUnit.SECONDS) shouldBe true

        val slotWaitStart = System.nanoTime()
        val bg = Executors.newSingleThreadExecutor()
        val slowFut =
            bg.submit<PagesCoordinatorReadResult> {
                coord.read(
                    PagesLiveReadRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = slowCompiled,
                        purpose = ReadPurpose.SITE_READ,
                        presentation = pres,
                        approvedSources = emptyMap(),
                        limits = PagesReadLimits(deadlineMs = 650L),
                    ),
                )
            }
        Thread.sleep(280)
        releaseSlot.countDown()
        holder.get(3, TimeUnit.SECONDS)

        val slowRes = slowFut.get(3, TimeUnit.SECONDS)
        val caller503At = System.nanoTime()
        bg.shutdownNow()

        val refused = slowRes.shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
        refused.status shouldBe 503
        refused.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refused.wholeReadFailure shouldBe PagesWholeReadFailure.DeadlineExpired

        val engineStart = harness.observer.lastEngineStartNanos.get()
        // Wait briefly if worker's finally block is recording workerEnd right as caller unblocked:
        var workerEnd = harness.observer.lastWorkerEndNanos.get()
        val waitWorkerLimit = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400)
        while (workerEnd < engineStart && System.nanoTime() < waitWorkerLimit) {
            Thread.sleep(5)
            workerEnd = harness.observer.lastWorkerEndNanos.get()
        }
        (harness.observer.engineStarts.get() >= 1) shouldBe true
        (engineStart > slotWaitStart) shouldBe true
        (workerEnd >= engineStart) shouldBe true
        // Proves engine capped at remaining sub-second budget (<< 3000ms node cap and < engineStart + 650ms)!
        TimeUnit.NANOSECONDS.toMillis(workerEnd - slotWaitStart) shouldBeLessThan 1050L
        TimeUnit.NANOSECONDS.toMillis(workerEnd - engineStart) shouldBeLessThan 650L

        // Submit immediate follow-up marker on the same sole slot and verify permit held until workerEnd & < 250ms start!
        harness.observer.reset()
        val followOk =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = markerCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = emptyMap(),
                    limits = PagesReadLimits(deadlineMs = 2000L),
                ),
            ) as PagesCoordinatorReadResult.Success
        val followUpStart = harness.observer.lastEngineStartNanos.get()
        ((followOk.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.single()["name"] as PagesValue.Text)
            .value shouldBe "js-fresh-marker"
        (followUpStart >= workerEnd) shouldBe true
        TimeUnit.NANOSECONDS.toMillis(followUpStart - caller503At) shouldBeLessThan 250L
    }

    private fun verifyControlledClockAndShorterNodeCapPair(rig: PagesSourceTestRig) {
        val pres = PagesPresentations.productionDefault("USD")
        // Build a paged SCRIPT template declaring start_row & fetch_rows so PagesGraphAdmission proves paging evidence:
        val pagedJsTpl = "p6_js_paged_ctrl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseScriptTemplate(
            id = pagedJsTpl,
            type = "javascript",
            body =
                "return [{ staff_id: 1 + Number(input.inputs.start_row || 0), " +
                    "display_name: \"js-paged-\" + String(input.inputs.fetch_rows || 0), job_title: \"Engineer\" }];",
            contract =
                mapOf(
                    "mode" to "table",
                    "inputs" to
                        mapOf(
                            "start_row" to mapOf("kind" to "value", "type" to "INTEGER"),
                            "fetch_rows" to mapOf("kind" to "value", "type" to "INTEGER"),
                        ),
                    "output" to scriptTableOutput(),
                ),
            tests =
                listOf(
                    mapOf(
                        "name" to "t1",
                        "input" to mapOf("inputs" to mapOf("start_row" to 0, "fetch_rows" to 2)),
                        "expect" to
                            mapOf("output" to listOf(mapOf("staff_id" to 1, "display_name" to "js-paged-2", "job_title" to "Engineer"))),
                    ),
                ),
        )
        // Build nested pageable SCRIPT pipelines: (a) long node timeout (10s) for controlled-clock +0.5ms sub-ms remainder -> 503;
        // (b) shorter node timeout (1s) with 2500ms request budget -> SourceCapacityExhausted 429!
        val baseScriptChild =
            rig.createAndReleasePipeline(
                name = "p6-ctrl-child-long-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "s",
                            "type" to "SCRIPT",
                            "template" to mapOf("id" to pagedJsTpl, "version" to 1),
                            "inputs" to mapOf("start_row" to "\$start_row", "fetch_rows" to "\$fetch_rows"),
                            "output" to mapOf("target" to "caller"),
                            "settings" to mapOf("timeout_seconds" to 10),
                        ),
                    ),
            )
        val shortCapChild =
            rig.createAndReleasePipeline(
                name = "p6-ctrl-child-short-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "s",
                            "type" to "SCRIPT",
                            "template" to mapOf("id" to pagedJsTpl, "version" to 1),
                            "inputs" to mapOf("start_row" to "\$start_row", "fetch_rows" to "\$fetch_rows"),
                            "output" to mapOf("target" to "caller"),
                            "settings" to mapOf("timeout_seconds" to 1),
                        ),
                    ),
            )

        fun nestedWrapperOf(child: PagesSourceTestRig.ReleasedPipelineInfo) =
            rig.createAndReleasePipeline(
                name = "p6-ctrl-wrap-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_scr",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to child.name, "version" to 1),
                            "parameters" to mapOf("start_row" to "\${start_row}", "fetch_rows" to "\${fetch_rows}", "job" to "\${job}"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val longNested = nestedWrapperOf(baseScriptChild)
        val shortNested = nestedWrapperOf(shortCapChild)

        // (a) Controlled clock: 40.5 ms remaining -> waitMillis = 40 ms -> at wait expiry clock advances by +40.0 ms
        //     leaving +500_000 ns (+0.5 ms positive sub-millisecond remainder) -> DeadlineExpired 503 & 0 engine starts!
        val t0 = 1_000_000_000L
        val clockVal = AtomicLong(t0)
        val controlledDeadline = t0 + 40_500_000L
        val clockHarness = rig.isolatedScriptPoolHarness(size = 1, queue = 2, nanoClock = { clockVal.get() })
        try {
            val fixedHandle =
                object : PagesExecutionAdmissionHandle {
                    override val admissionId: String = "adm-ctrl-subms"
                    override val deadlineNanos: Long = controlledDeadline

                    override fun isCurrent(): Boolean = true

                    override fun close() = Unit
                }
            val clockCoord = PagesReadCoordinator(clockHarness.reader, rig.permissiveAdmission(), nanoClock = { clockVal.get() })
            val longBody =
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = longNested.name,
                    pageable = true,
                    optionalPrimary = true,
                    route = "/ctrl-subms-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    nameSuffix = "CtrlSubMs",
                )
            val longCompiled = rig.compileWith(longBody, DesignOperation.RELEASE, reader = clockHarness.reader) as CompileResult.Compiled
            val longComp =
                DesignCompilation(
                    Pages.compiler(),
                    rig.pipelineRepository,
                    clockHarness.reader,
                    DesignLimits(),
                    pres,
                    nanoClock = { clockVal.get() },
                )
            val (longAddr, longHead, longDigest) = rig.savePageDraft(longBody, compilation = longComp)
            val longBefore = rig.readPageState(longAddr)
            val longRelSvc =
                co.datapipelines.application.pages
                    .PageReleaseService(rig.customDesignCommands(longComp))

            val entered = CountDownLatch(1)
            val releaseSlot = CountDownLatch(1)
            val holder = clockHarness.occupySlotAtBarrier(entered, releaseSlot)
            entered.await(3, TimeUnit.SECONDS) shouldBe true
            try {
                // Live nested read: clock sits at t0, advances to t0 + 40.0ms (+0.5ms strictly positive remainder left!)
                clockHarness.observer.reset()
                clockVal.set(t0)
                val exec = Executors.newSingleThreadExecutor()
                val liveFut =
                    exec.submit<PagesCoordinatorReadResult> {
                        clockCoord.read(
                            PagesLiveReadRequest(
                                workspaceId = rig.workspaceId,
                                site = "community",
                                compiled = longCompiled,
                                purpose = ReadPurpose.SITE_READ,
                                presentation = pres,
                                approvedSources = emptyMap(),
                                preAcquiredAdmission = fixedHandle,
                            ),
                        )
                    }
                Thread.sleep(25)
                clockVal.set(t0 + 40_000_000L) // +500_000 ns (+0.5 ms) POSITIVE remainder still left before controlledDeadline!
                val liveExp = liveFut.get(3, TimeUnit.SECONDS) as PagesCoordinatorReadResult.Refused
                liveExp.status shouldBe 503
                liveExp.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                liveExp.wholeReadFailure shouldBe PagesWholeReadFailure.DeadlineExpired
                clockHarness.observer.engineStarts.get() shouldBe 0
                (controlledDeadline - clockVal.get()) shouldBe 500_000L

                // Persisted P2 release probe under same +0.5 ms positive sub-ms remainder -> 503, 0 engine starts, unchanged DB!
                clockHarness.observer.reset()
                clockVal.set(t0)
                val relFut =
                    exec.submit<DatapipelinesException> {
                        shouldThrow<DatapipelinesException> {
                            longRelSvc.release(
                                workspaceId = rig.workspaceId,
                                pageId = longAddr.id,
                                expected = ExpectedDesign(1, longDigest, longHead.revision),
                                actor = rig.adminId,
                                preAcquiredAdmission = fixedHandle,
                            )
                        }
                    }
                Thread.sleep(25)
                clockVal.set(t0 + 40_000_000L)
                val relExp = relFut.get(3, TimeUnit.SECONDS)
                relExp.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                clockHarness.observer.engineStarts.get() shouldBe 0
                rig.readPageState(longAddr) shouldBe longBefore
                exec.shutdownNow()
            } finally {
                releaseSlot.countDown()
                holder.get(3, TimeUnit.SECONDS)
            }
        } finally {
            clockHarness.shutdown()
        }

        // (b) Paired shorter-node-cap control (1s node wallClock < 2800ms request budget -> > 1500ms left at wait expiry):
        //     SourceCapacityExhausted -> 429 page.busy Retry-After: 1 and 0 engine starts on BOTH nested live & persisted P2 release!
        val capHarness = rig.isolatedScriptPoolHarness(size = 1, queue = 2)
        try {
            val capCoord = PagesReadCoordinator(capHarness.reader, rig.permissiveAdmission())
            val shortBody =
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = shortNested.name,
                    pageable = true,
                    optionalPrimary = true,
                    route = "/ctrl-nodecap-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    nameSuffix = "CtrlNodeCap",
                )
            val shortCompiled = rig.compileWith(shortBody, DesignOperation.RELEASE, reader = capHarness.reader) as CompileResult.Compiled
            val shortComp = DesignCompilation(Pages.compiler(), rig.pipelineRepository, capHarness.reader, DesignLimits(), pres)
            val (shortAddr, shortHead, shortDigest) = rig.savePageDraft(shortBody, compilation = shortComp)
            val shortBefore = rig.readPageState(shortAddr)
            val shortRelSvc =
                co.datapipelines.application.pages
                    .PageReleaseService(rig.customDesignCommands(shortComp))

            val entered = CountDownLatch(1)
            val releaseSlot = CountDownLatch(1)
            val holder = capHarness.occupySlotAtBarrier(entered, releaseSlot)
            entered.await(3, TimeUnit.SECONDS) shouldBe true
            try {
                capHarness.observer.reset()
                val capLive =
                    capCoord.read(
                        PagesLiveReadRequest(
                            workspaceId = rig.workspaceId,
                            site = "community",
                            compiled = shortCompiled,
                            purpose = ReadPurpose.SITE_READ,
                            presentation = pres,
                            approvedSources = emptyMap(),
                            limits = PagesReadLimits(deadlineMs = 2800L),
                        ),
                    ) as PagesCoordinatorReadResult.Refused
                capLive.status shouldBe 429
                capLive.code shouldBe PagesErrorCodes.PAGE_BUSY
                capLive.retryAfterSeconds shouldBe 1
                capLive.wholeReadFailure shouldBe PagesWholeReadFailure.SourceCapacityExhausted
                capHarness.observer.engineStarts.get() shouldBe 0

                capHarness.observer.reset()
                val capRelEx =
                    shouldThrow<DatapipelinesException> {
                        shortRelSvc.release(
                            workspaceId = rig.workspaceId,
                            pageId = shortAddr.id,
                            expected = ExpectedDesign(1, shortDigest, shortHead.revision),
                            actor = rig.adminId,
                        )
                    }
                capRelEx.code shouldBe PagesErrorCodes.PAGE_BUSY
                capRelEx.details["retry_after_seconds"] shouldBe 1
                capHarness.observer.engineStarts.get() shouldBe 0
                rig.readPageState(shortAddr) shouldBe shortBefore
            } finally {
                releaseSlot.countDown()
                holder.get(3, TimeUnit.SECONDS)
            }
        } finally {
            capHarness.shutdown()
        }
    }

    private fun verifyJdbcTimeoutAndOutageMapping(
        rig: PagesSourceTestRig,
        healthyDs: PagesSourceTestRig.DatasourceFact,
        healthyPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val proxy = PagesSourceTestRig.LocalTcpForwarder(SharedE2e.postgres.host, SharedE2e.postgres.firstMappedPort)
        val proxyDsName = "p6_proxy_out_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val proxyDs =
            rig.registerDatasource(
                name = proxyDsName,
                jdbcUrl = "jdbc:postgresql://127.0.0.1:${proxy.port}/${rig.customerDbName}",
                hikari = mapOf("maximumPoolSize" to 1, "minimumIdle" to 1, "connectionTimeout" to 250),
            )
        rig.certify(proxyDs)
        val tpl = "p6_proxy_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            tpl,
            "SELECT staff_id, display_name, job_title FROM public.staff ORDER BY staff_id OFFSET :start_row LIMIT :fetch_rows",
        )
        val proxyChildPipe =
            rig.createAndReleasePipeline(
                name = "p6-proxy-child-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to proxyDsName,
                            "template" to mapOf("id" to tpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val proxyPipe =
            rig.createAndReleasePipeline(
                name = "p6-proxy-nested-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_proxy",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to proxyChildPipe.name, "version" to 1),
                            "parameters" to mapOf("start_row" to "\${start_row}", "fetch_rows" to "\${fetch_rows}", "job" to "\${job}"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val liveReader = rig.stockReader.withAdmission(rig.permissiveAdmission())
        val coord = PagesReadCoordinator(liveReader, rig.permissiveAdmission())
        val pres = PagesPresentations.productionDefault("USD")
        val optBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = proxyPipe.name,
                optionalPrimary = true,
                extraBinding = "healthy" to healthyPipe.name,
                extraBindingPageable = true,
                route = "/jdbc-opt-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nameSuffix = "JdbcOpt",
            )
        val optCompiled = rig.compileWith(optBody, DesignOperation.RELEASE, reader = liveReader) as CompileResult.Compiled
        val reqCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(pipelineName = proxyPipe.name, optionalPrimary = false),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled
        val approvedBoth = mapOf(proxyDs.name to proxyDs.incarnationId, healthyDs.name to healthyDs.incarnationId)
        val approvedProxyOnly = mapOf(proxyDs.name to proxyDs.incarnationId)

        val relComp = DesignCompilation(Pages.compiler(), rig.pipelineRepository, liveReader, DesignLimits(), pres)
        val relSvc =
            co.datapipelines.application.pages
                .PageReleaseService(rig.customDesignCommands(relComp))

        // Warm pool first via live read!
        coord
            .read(
                PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, optCompiled, pres, approvedBoth),
            ).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

        // (i) Full-pool short JDBC connectionTimeout (250ms) while request has 2500ms left!
        //     Hold sole connection on the customer pool -> real reader hits SQLTransientConnectionException -> BINDING_LOCAL!
        val springDsReg = rig.context.getBean(Class.forName("co.datapipelines.datasources.DatasourceRegistry"))
        val resolveMethod = springDsReg.javaClass.methods.first { it.name == "resolveCertifiedPool" && it.parameterCount == 4 }
        val resolvedOutcome = resolveMethod.invoke(springDsReg, proxyDsName, rig.workspaceId, proxyDs.incarnationId, null)!!
        val proxyPool = resolvedOutcome.javaClass.getMethod("getPool").invoke(resolvedOutcome)!!
        val leaseMethod = proxyPool.javaClass.methods.first { it.name == "leaseConnection" && it.parameterCount == 0 }
        val discardMethod = proxyPool.javaClass.methods.first { it.name == "discard" && it.parameterCount == 1 }
        val (fullPoolAddr, fullPoolHead, fullPoolDigest) = rig.savePageDraft(optBody, compilation = relComp)
        val fullPoolBefore = rig.readPageState(fullPoolAddr)
        (leaseMethod.invoke(proxyPool) as java.sql.Connection).use {
            val optFull =
                coord.read(
                    PagesLiveReadRequest(
                        rig.workspaceId,
                        "community",
                        ReadPurpose.SITE_READ,
                        optCompiled,
                        pres,
                        approvedBoth,
                        limits = PagesReadLimits(deadlineMs = 2500L),
                    ),
                ) as PagesCoordinatorReadResult.Success
            optFull.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()
            (optFull.bindings.getValue("healthy") as PagesBindingReadOutcome.Rows).rows.size shouldBeGreaterThanOrEqual 1

            val reqFull =
                coord.read(
                    PagesLiveReadRequest(
                        rig.workspaceId,
                        "community",
                        ReadPurpose.SITE_READ,
                        reqCompiled,
                        pres,
                        approvedProxyOnly,
                        limits = PagesReadLimits(deadlineMs = 2500L),
                    ),
                ) as PagesCoordinatorReadResult.Refused
            reqFull.status shouldBe 503
            reqFull.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

            // Real P2 release probe on optional binding -> 503 with unchanged draft/revision on DB readback!
            val probeFullEx =
                shouldThrow<DatapipelinesException> {
                    relSvc.release(
                        rig.workspaceId,
                        fullPoolAddr.id,
                        ExpectedDesign(1, fullPoolDigest, fullPoolHead.revision),
                        rig.adminId,
                        approvedSources = approvedBoth,
                    )
                }
            probeFullEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(fullPoolAddr) shouldBe fullPoolBefore
        }
        // Recovered retry after returning held connection succeeds for BOTH live read & actual P2 release (both slices)!
        coord
            .read(PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, optCompiled, pres, approvedBoth))
            .shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
        relSvc
            .release(
                rig.workspaceId,
                fullPoolAddr.id,
                ExpectedDesign(1, fullPoolDigest, fullPoolHead.revision),
                rig.adminId,
                approvedSources = approvedBoth,
            ).currentVersion shouldBe 1

        // (ii) Drained-pool unreachable-proxy outage with ZERO held connections -> same SQLTransientConnectionException!
        val (outageAddr, outageHead, outageDigest) =
            rig.savePageDraft(
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = proxyPipe.name,
                    optionalPrimary = true,
                    extraBinding = "healthy" to healthyPipe.name,
                    extraBindingPageable = true,
                    route = "/jdbc-outage-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    nameSuffix = "JdbcOutage",
                ),
                compilation = relComp,
            )
        val outageBefore = rig.readPageState(outageAddr)
        // Stop proxy AND explicitly discard the sole idle connection so 0 connections are idle AND 0 are held by fixture!
        val idleConn = leaseMethod.invoke(proxyPool) as java.sql.Connection
        proxy.stop()
        discardMethod.invoke(proxyPool, idleConn)
        Thread.sleep(50)
        try {
            val optOutage =
                coord.read(
                    PagesLiveReadRequest(
                        rig.workspaceId,
                        "community",
                        ReadPurpose.SITE_READ,
                        optCompiled,
                        pres,
                        approvedBoth,
                        limits = PagesReadLimits(deadlineMs = 2500L),
                    ),
                ) as PagesCoordinatorReadResult.Success
            optOutage.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()
            (optOutage.bindings.getValue("healthy") as PagesBindingReadOutcome.Rows).rows.size shouldBeGreaterThanOrEqual 1

            val reqOutage =
                coord.read(
                    PagesLiveReadRequest(
                        rig.workspaceId,
                        "community",
                        ReadPurpose.SITE_READ,
                        reqCompiled,
                        pres,
                        approvedProxyOnly,
                        limits = PagesReadLimits(deadlineMs = 2500L),
                    ),
                ) as PagesCoordinatorReadResult.Refused
            reqOutage.status shouldBe 503
            reqOutage.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

            val probeOutageEx =
                shouldThrow<DatapipelinesException> {
                    relSvc.release(
                        rig.workspaceId,
                        outageAddr.id,
                        ExpectedDesign(1, outageDigest, outageHead.revision),
                        rig.adminId,
                        approvedSources = approvedBoth,
                    )
                }
            probeOutageEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(outageAddr) shouldBe outageBefore
        } finally {
            proxy.restart()
        }
        // Recovered retry after proxy restart succeeds for BOTH live read AND actual P2 release (both slices)!
        coord
            .read(PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, optCompiled, pres, approvedBoth))
            .shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
        relSvc
            .release(
                rig.workspaceId,
                outageAddr.id,
                ExpectedDesign(1, outageDigest, outageHead.revision),
                rig.adminId,
                approvedSources = approvedBoth,
            ).currentVersion shouldBe 1

        // (iii) Budget-led pending-at-deadline saturation on an optional nested binding (long connectionTimeout > 300ms request deadline):
        //       Whole-read DeadlineExpired 503 (0 partial/sibling output, 0 probe writes), then fresh nested read after release!
        val satDsName = "p6_sat_dl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val satDs =
            rig.registerDatasource(
                name = satDsName,
                hikari = mapOf("maximumPoolSize" to 1, "minimumIdle" to 1, "connectionTimeout" to 5000),
            )
        rig.certify(satDs)
        val satChild =
            rig.createAndReleasePipeline(
                name = "p6-sat-child-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to satDsName,
                            "template" to mapOf("id" to tpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val satNested =
            rig.createAndReleasePipeline(
                name = "p6-sat-nested-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "c",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to satChild.name, "version" to 1),
                            "parameters" to mapOf("start_row" to "\${start_row}", "fetch_rows" to "\${fetch_rows}", "job" to "\${job}"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val satOptBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = satNested.name,
                optionalPrimary = true,
                extraBinding = "healthy" to healthyPipe.name,
                extraBindingPageable = true,
                route = "/jdbc-sat-dl-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nameSuffix = "JdbcSatDl",
            )
        val satOptCompiled = rig.compileWith(satOptBody, DesignOperation.RELEASE, reader = liveReader) as CompileResult.Compiled
        val approvedSat = mapOf(satDs.name to satDs.incarnationId, healthyDs.name to healthyDs.incarnationId)
        coord
            .read(PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, satOptCompiled, pres, approvedSat))
            .shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
        val satResolved = resolveMethod.invoke(springDsReg, satDsName, rig.workspaceId, satDs.incarnationId, null)!!
        val satPool = satResolved.javaClass.getMethod("getPool").invoke(satResolved)!!
        val satLeaseMethod = satPool.javaClass.methods.first { it.name == "leaseConnection" && it.parameterCount == 0 }
        val (satAddr, satHead, satDigest) = rig.savePageDraft(satOptBody, compilation = relComp)
        val satBefore = rig.readPageState(satAddr)
        (satLeaseMethod.invoke(satPool) as java.sql.Connection).use {
            val satDeadLive =
                coord.read(
                    PagesLiveReadRequest(
                        rig.workspaceId,
                        "community",
                        ReadPurpose.SITE_READ,
                        satOptCompiled,
                        pres,
                        approvedSat,
                        limits = PagesReadLimits(deadlineMs = 250L),
                    ),
                ) as PagesCoordinatorReadResult.Refused
            satDeadLive.status shouldBe 503
            satDeadLive.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            satDeadLive.wholeReadFailure shouldBe PagesWholeReadFailure.DeadlineExpired

            val satShortHandle =
                object : PagesExecutionAdmissionHandle {
                    override val admissionId: String = "adm-sat-short"
                    override val deadlineNanos: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)

                    override fun isCurrent(): Boolean = true

                    override fun close() = Unit
                }
            val satProbeEx =
                shouldThrow<DatapipelinesException> {
                    relSvc.release(
                        rig.workspaceId,
                        satAddr.id,
                        ExpectedDesign(1, satDigest, satHead.revision),
                        rig.adminId,
                        approvedSources = approvedSat,
                        preAcquiredAdmission = satShortHandle,
                    )
                }
            satProbeEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageState(satAddr) shouldBe satBefore
        }
        // Release held connection -> fresh nested marker read succeeds immediately!
        val satRecovered =
            coord.read(
                PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, satOptCompiled, pres, approvedSat),
            ) as PagesCoordinatorReadResult.Success
        ((satRecovered.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.first()["name"] as PagesValue.Text)
            .value shouldBe "Alice"
        proxy.stop()
    }

    fun runCurrencyAndPresentationFaults(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
    ) {
        val emptyTpl = "p6_empty_money_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            emptyTpl,
            "SELECT order_id AS staff_id, title AS display_name, amount AS salary_amount, currency AS salary_currency " +
                "FROM public.empty_orders ORDER BY order_id OFFSET :start_row LIMIT :fetch_rows",
        )
        val emptyMoneyPipe =
            rig.createAndReleasePipeline(
                name = "p6-empty-money-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to emptyTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        val liveReader = rig.stockReader.withAdmission(rig.permissiveAdmission())
        val coord = PagesReadCoordinator(liveReader, rig.permissiveAdmission())

        // 1. Domestic currency absent: private release of local-money pageable binding over 0-row table succeeds
        //    with BOTH slices executed, persisted release, AND unmet local-currency requirement!
        val absentCurrencyPresentation = PagesPresentations.productionDefault(null)
        val presentCurrencyPresentation = PagesPresentations.productionDefault("USD")
        val localMoneyBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = emptyMoneyPipe.name,
                shapeRef = "LocalMoneySummary@1/public",
                moneyKind = "local",
                route = "/local-money-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nameSuffix = "LocalMoney",
            )
        val compiledLocal =
            rig.compileWith(localMoneyBody, DesignOperation.RELEASE, reader = liveReader, presentation = absentCurrencyPresentation)
                as CompileResult.Compiled
        val localProbe =
            coord.probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledLocal,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    presentation = absentCurrencyPresentation,
                ),
            ) as PagesProbeResult.Passed
        localProbe.slicesExecuted shouldBe 2
        localProbe.unmetLocalCurrency shouldBe true

        // Persist the private release through real P2 DesignCommands!
        val absentComp = DesignCompilation(Pages.compiler(), rig.pipelineRepository, liveReader, DesignLimits(), absentCurrencyPresentation)
        val (lmAddr, lmDraft, lmDigest) = rig.savePageDraft(localMoneyBody, compilation = absentComp)
        val admHandle =
            (
                rig.permissiveAdmission().acquire(
                    co.datapipelines.application.pages.PagesAdmissionScope(
                        rig.workspaceId,
                        "community",
                        co.datapipelines.application.pages.PagesAdmissionPurpose.PROBE,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                    ),
                ) as PagesAdmissionAcquireResult.Admitted
            ).handle
        val lmCtx =
            PagesReadContext(
                workspaceId = rig.workspaceId,
                site = "community",
                purpose = ReadPurpose.PROBE,
                admission = admHandle,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                maxProjectedBytes = PagesReadLimits.DEFAULT_MAX_PROJECTED_BYTES,
                approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                expectedPins = compiledLocal.pins,
            )
        val lmReleased =
            PagesActiveReadContext.withContext(lmCtx, "probe") {
                @OptIn(co.datapipelines.application.pages.DesignReleaseEntry::class)
                rig.customDesignCommands(absentComp).release(lmAddr, ExpectedDesign(1, lmDigest, lmDraft.revision), rig.adminId)
            }
        lmReleased.currentVersion shouldBe 1

        // 2. Fixed-money control succeeds identically with domestic currency absent AND present!
        val fixedMoneyBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = emptyMoneyPipe.name,
                shapeRef = "FixedMoneySummary@1/public",
                moneyKind = "fixed",
                route = "/fixed-money-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nameSuffix = "FixedMoney",
            )
        for (pres in listOf(absentCurrencyPresentation, presentCurrencyPresentation)) {
            val compFixed =
                rig.compileWith(fixedMoneyBody, DesignOperation.RELEASE, reader = liveReader, presentation = pres)
                    as CompileResult.Compiled
            val pFixed =
                coord.probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = compFixed,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        presentation = pres,
                    ),
                ) as PagesProbeResult.Passed
            pFixed.slicesExecuted shouldBe 2
            pFixed.unmetLocalCurrency shouldBe false
        }

        // 3. Empty result valid vs empty result mistyping row-currency sibling checked BEFORE row 0 read!
        val mistypedCurrTpl = "p6_mistyped_curr_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            mistypedCurrTpl,
            "SELECT order_id AS staff_id, title AS display_name, amount AS salary_amount, order_id AS salary_currency " +
                "FROM public.empty_orders ORDER BY order_id OFFSET :start_row LIMIT :fetch_rows",
        )
        val mistypedCurrPipe =
            rig.createAndReleasePipeline(
                name = "p6-mistyped-curr-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to mistypedCurrTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val validRowMoneyCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(emptyMoneyPipe.name, shapeRef = "RowMoneySummary@1/public", moneyKind = "row"),
                DesignOperation.RELEASE,
                reader = liveReader,
                presentation = presentCurrencyPresentation,
            ) as CompileResult.Compiled
        val badRowMoneyReq =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(
                    mistypedCurrPipe.name,
                    shapeRef = "RowMoneySummary@1/public",
                    moneyKind = "row",
                    optionalPrimary = false,
                ),
                DesignOperation.RELEASE,
                reader = liveReader,
                presentation = presentCurrencyPresentation,
            ) as CompileResult.Compiled
        val badRowMoneyOpt =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(
                    mistypedCurrPipe.name,
                    shapeRef = "RowMoneySummary@1/public",
                    moneyKind = "row",
                    optionalPrimary = true,
                ),
                DesignOperation.RELEASE,
                reader = liveReader,
                presentation = presentCurrencyPresentation,
            ) as CompileResult.Compiled

        val validEmptyRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = validRowMoneyCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    presentation = presentCurrencyPresentation,
                ),
            ) as PagesCoordinatorReadResult.Success
        (validEmptyRes.bindings.getValue("people") as PagesBindingReadOutcome.Rows).descriptorsChecked shouldBeGreaterThanOrEqual 2

        val badReqRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = badRowMoneyReq,
                    purpose = ReadPurpose.SITE_READ,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    presentation = presentCurrencyPresentation,
                ),
            ) as PagesCoordinatorReadResult.Refused
        badReqRes.status shouldBe 500
        badReqRes.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        val badOptRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = badRowMoneyOpt,
                    purpose = ReadPurpose.SITE_READ,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    presentation = presentCurrencyPresentation,
                ),
            ) as PagesCoordinatorReadResult.Success
        badOptRes.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()

        // 4. Bad live currency value ONLY in lookahead (page_size=2, row 3 has invalid currency 'ZZZ') ->
        //    detected during lookahead validation and fails required binding with 500 page.binding_invalid!
        try {
            rig.withCustomerAdmin { conn ->
                conn.createStatement().use { st ->
                    st.execute(
                        "INSERT INTO public.empty_orders (order_id, title, amount, currency) VALUES " +
                            "(1, 'o1', 10.00, 'USD'), (2, 'o2', 20.00, 'USD'), (3, 'o3', 30.00, 'ZZZ')",
                    )
                }
            }
            val badLookahead =
                coord.read(
                    PagesLiveReadRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = validRowMoneyCompiled,
                        purpose = ReadPurpose.SITE_READ,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        presentation = presentCurrencyPresentation,
                    ),
                ) as PagesCoordinatorReadResult.Refused
            badLookahead.status shouldBe 500
            badLookahead.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        } finally {
            rig.withCustomerAdmin { conn ->
                conn.createStatement().use { st -> st.execute("DELETE FROM public.empty_orders") }
            }
        }
    }

    private fun scriptTableOutput(): Map<String, Any> =
        mapOf(
            "kind" to "table",
            "columns" to
                listOf(
                    mapOf("name" to "staff_id", "type" to "INTEGER", "nullable" to false),
                    mapOf("name" to "display_name", "type" to "STRING", "nullable" to false),
                    mapOf("name" to "job_title", "type" to "STRING", "nullable" to false),
                ),
        )

    private fun scriptTableContract(): Map<String, Any> =
        mapOf(
            "mode" to "table",
            "inputs" to mapOf("tag" to mapOf("kind" to "value", "type" to "STRING")),
            "output" to scriptTableOutput(),
        )

    private fun scriptTableTests(expectedName: String): List<Map<String, Any>> =
        listOf(
            mapOf(
                "name" to "t1",
                "input" to mapOf("inputs" to mapOf("tag" to "ok")),
                "expect" to mapOf("output" to listOf(mapOf("staff_id" to 1, "display_name" to expectedName, "job_title" to "Engineer"))),
            ),
        )
}
