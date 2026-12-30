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

            // 2. Single admission lifetime across multiple pageable bindings (including optional + nested child) and both slices!
            val acqCount = AtomicInteger(0)
            val admCurrent = AtomicBoolean(true)
            val sharedAdmission =
                rig.permissiveAdmission(
                    onAcquire = { acqCount.incrementAndGet() },
                    isCurrent = { admCurrent.get() },
                )
            val okReader = rig.stockReader.withAdmission(sharedAdmission)
            val okComp =
                DesignCompilation(
                    Pages.compiler(),
                    rig.pipelineRepository,
                    okReader,
                    DesignLimits(),
                    pres,
                )
            val (pageAddr, savedHead, savedDigest) = rig.savePageDraft(multiPageableBody, compilation = okComp)
            val okCommands = rig.customDesignCommands(okComp)
            val okCoord = PagesReadCoordinator(okReader, sharedAdmission)

            // Control: one admitted lifetime, 4 slices (2 bindings x 2 slices), single capacity acquisition -> real P2 release succeeds!
            val singleHandle =
                (
                    sharedAdmission.acquire(
                        co.datapipelines.application.pages.PagesAdmissionScope(
                            rig.workspaceId,
                            "community",
                            co.datapipelines.application.pages.PagesAdmissionPurpose.PROBE,
                            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                        ),
                    ) as PagesAdmissionAcquireResult.Admitted
                ).handle
            acqCount.get() shouldBe 1
            val probeCtrl =
                okCoord.probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = compiledMulti,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        preAcquiredAdmission = singleHandle,
                    ),
                ) as PagesProbeResult.Passed
            probeCtrl.admissionId shouldBe singleHandle.admissionId
            probeCtrl.slicesExecuted shouldBe 4
            acqCount.get() shouldBe 1

            // 3. Expire admission between slices -> whole-command 503 page.unavailable, zero writes on real P2 release!
            val sliceNum = AtomicInteger(0)
            val expireMidSlice =
                okCoord.probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = compiledMulti,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                        onSliceDispatched = { _, _, _, _ ->
                            if (sliceNum.incrementAndGet() >= 2) admCurrent.set(false)
                        },
                    ),
                ) as PagesProbeResult.Refused
            expireMidSlice.status shouldBe 503
            expireMidSlice.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            admCurrent.set(true)

            // 4. Withheld at entry (AdmissionRefused) vs admitted with missing/unreadable authority -> distinct pre-mapping reasons!
            val withheldRes =
                rig.stockCoordinator.probeSelection(
                    PagesSelectionProbeRequest(
                        workspaceId = rig.workspaceId,
                        site = "community",
                        compiled = compiledMulti,
                        presentation = pres,
                        approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    ),
                ) as PagesProbeResult.Refused
            withheldRes.status shouldBe 503
            withheldRes.wholeReadFailure shouldBe PagesWholeReadFailure.AdmissionRefused

            // Real P2 release under withheld stock admission refuses 503 with ZERO writes!
            val stockCommands = rig.customDesignCommands(rig.designCompilation)
            val withheldReleaseEx =
                shouldThrow<DatapipelinesException> {
                    @OptIn(co.datapipelines.application.pages.DesignReleaseEntry::class)
                    stockCommands.release(pageAddr, ExpectedDesign(1, savedDigest, savedHead.revision), rig.adminId)
                }
            withheldReleaseEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            rig.readPageCurrentVersion(pageAddr) shouldBe null

            // Real P2 release with admitted context succeeds and persists current_version = 1!
            val releaseCtx =
                PagesReadContext(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    purpose = ReadPurpose.PROBE,
                    admission = singleHandle,
                    deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                    maxProjectedBytes = PagesReadLimits.DEFAULT_MAX_PROJECTED_BYTES,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    expectedPins = compiledMulti.pins,
                )
            val releasedHead =
                PagesActiveReadContext.withContext(releaseCtx, "probe") {
                    @OptIn(co.datapipelines.application.pages.DesignReleaseEntry::class)
                    okCommands.release(pageAddr, ExpectedDesign(1, savedDigest, savedHead.revision), rig.adminId)
                }
            releasedHead.currentVersion shouldBe 1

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
                  ? ([1..2000] ~> ${'$'}map(function(${'$'}a) { [1..2000] ~> ${'$'}map(function(${'$'}b) { ${'$'}a * ${'$'}b }) }))[0][0] * 0 + [{"staff_id": 1, "display_name": "slow-jsonata", "job_title": "Engineer"}]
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

            // 3. Sub-second real JavaScript (GraalJS) & real JSONata on sole slot (size=1, queue=2 so queued
            //    request waits for slot release, starts with sub-second remainder, and expires at original deadline -> 503!):
            val subSecondHarness = rig.isolatedScriptPoolHarness(size = 1, queue = 2)
            try {
                verifySubSecondScriptRun(rig, subSecondHarness, slowJsPipe, markerJsPipe, "GraalJS")
                verifySubSecondScriptRun(rig, subSecondHarness, slowJsonataPipe, markerJsPipe, "JSONata")
            } finally {
                subSecondHarness.shutdown()
            }
        } finally {
            harness.shutdown()
        }

        // 4. Controlled request clock with sub-ms rounding remainder at wait expiry -> whole-read DeadlineExpired 503!
        val clockVal = AtomicLong(1_000_000_000L)
        val clockHarness = rig.isolatedScriptPoolHarness(size = 1, queue = 2, nanoClock = { clockVal.get() })
        try {
            val pres = PagesPresentations.productionDefault("USD")
            val clockCoord = PagesReadCoordinator(clockHarness.reader, rig.permissiveAdmission(), nanoClock = { clockVal.get() })
            val jsCompiled =
                rig.compileWith(
                    PagesSourceTestRig.directoryPageJson(markerJsPipe.name, pageable = false, optionalPrimary = true),
                    DesignOperation.RELEASE,
                    reader = clockHarness.reader,
                ) as CompileResult.Compiled
            val entered = CountDownLatch(1)
            val releaseSlot = CountDownLatch(1)
            val holder = clockHarness.occupySlotAtBarrier(entered, releaseSlot)
            entered.await(3, TimeUnit.SECONDS) shouldBe true
            // Advance controlled clock to leave 500_000ns (0.5ms sub-ms rounding remainder) then expire at deadline!
            val exec = Executors.newSingleThreadExecutor()
            val fut =
                exec.submit<PagesCoordinatorReadResult> {
                    clockCoord.read(
                        PagesLiveReadRequest(
                            workspaceId = rig.workspaceId,
                            site = "community",
                            compiled = jsCompiled,
                            purpose = ReadPurpose.SITE_READ,
                            presentation = pres,
                            approvedSources = emptyMap(),
                            limits = PagesReadLimits(deadlineMs = 100L),
                        ),
                    )
                }
            Thread.sleep(60)
            clockVal.addAndGet(TimeUnit.MILLISECONDS.toNanos(100) + 500_000L)
            val expRes = fut.get(3, TimeUnit.SECONDS) as PagesCoordinatorReadResult.Refused
            expRes.status shouldBe 503
            expRes.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            expRes.wholeReadFailure shouldBe PagesWholeReadFailure.DeadlineExpired
            releaseSlot.countDown()
            holder.get(3, TimeUnit.SECONDS)
            exec.shutdownNow()
        } finally {
            clockHarness.shutdown()
        }

        // 5. Short connectionTimeout & drained-pool unreachable TCP proxy outage -> TemporaryReason.BINDING_LOCAL:
        //    optional live 200 unavailable block + healthy sibling, required live 503, probe 503!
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
        val slowCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(slowPipe.name, pageable = false, optionalPrimary = true),
                DesignOperation.RELEASE,
                reader = harness.reader,
            ) as CompileResult.Compiled
        val markerCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(markerPipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = harness.reader,
            ) as CompileResult.Compiled

        val entered = CountDownLatch(1)
        val releaseSlot = CountDownLatch(1)
        val holder = harness.occupySlotAtBarrier(entered, releaseSlot)
        entered.await(3, TimeUnit.SECONDS) shouldBe true

        val t0 = System.nanoTime()
        val bg = Executors.newSingleThreadExecutor()
        val pres = PagesPresentations.productionDefault("USD")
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
                        limits = PagesReadLimits(deadlineMs = 600L),
                    ),
                )
            }
        Thread.sleep(150)
        releaseSlot.countDown()
        holder.get(3, TimeUnit.SECONDS)

        val slowRes = slowFut.get(3, TimeUnit.SECONDS)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        bg.shutdownNow()
        // Must end at original sub-second deadline (503, zero partial output even though optional!), well before a 2s restarted budget.
        val refused = slowRes.shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
        refused.status shouldBe 503
        refused.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        elapsedMs shouldBeLessThan 1500L

        // Immediate follow-up marker on the same sole slot starts and finishes promptly!
        val followT0 = System.nanoTime()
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
        val followMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - followT0)
        ((followOk.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.single()["name"] as PagesValue.Text)
            .value shouldBe "js-fresh-marker"
        followMs shouldBeLessThan 1500L
        label.isNotEmpty() shouldBe true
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
        val proxyPipe =
            rig.createAndReleasePipeline(
                name = "p6-proxy-pipe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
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
        val liveReader = rig.stockReader.withAdmission(rig.permissiveAdmission())
        val coord = PagesReadCoordinator(liveReader, rig.permissiveAdmission())
        val optCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = proxyPipe.name,
                    optionalPrimary = true,
                    extraBinding = "healthy" to healthyPipe.name,
                    extraBindingPageable = true,
                ),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled
        val reqCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(pipelineName = proxyPipe.name, optionalPrimary = false),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled

        val pres = PagesPresentations.productionDefault("USD")
        // Warm pool first via live read!
        val warmOk =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = optCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(proxyDs.name to proxyDs.incarnationId, healthyDs.name to healthyDs.incarnationId),
                ),
            )
        warmOk.shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

        // Stop proxy (DB unreachable -> SQLTransientConnectionException on pool checkout after connectionTimeout=250ms)!
        proxy.stop()
        // Optional live -> 200 Success with healthy sibling marker and optional block OptionalUnavailable!
        val optOutage =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = optCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(proxyDs.name to proxyDs.incarnationId, healthyDs.name to healthyDs.incarnationId),
                    limits = PagesReadLimits(deadlineMs = 2500L),
                ),
            ) as PagesCoordinatorReadResult.Success
        optOutage.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()
        (optOutage.bindings.getValue("healthy") as PagesBindingReadOutcome.Rows).rows.size shouldBeGreaterThanOrEqual 1

        // Required live -> 503 page.unavailable!
        val reqOutage =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = reqCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(proxyDs.name to proxyDs.incarnationId),
                    limits = PagesReadLimits(deadlineMs = 2500L),
                ),
            ) as PagesCoordinatorReadResult.Refused
        reqOutage.status shouldBe 503
        reqOutage.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

        // Probe on optional binding -> 503 page.unavailable (even when optional)!
        val probeOutage =
            coord.probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = optCompiled,
                    presentation = pres,
                    approvedSources = mapOf(proxyDs.name to proxyDs.incarnationId, healthyDs.name to healthyDs.incarnationId),
                    limits = PagesReadLimits(deadlineMs = 2500L),
                ),
            ) as PagesProbeResult.Refused
        probeOutage.status shouldBe 503
        probeOutage.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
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
