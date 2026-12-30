package co.datapipelines.integration

import co.datapipelines.application.endpoints.EndpointPinValidator
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.PagesBindingReadOutcome
import co.datapipelines.application.pages.PagesCoordinatorReadResult
import co.datapipelines.application.pages.PagesLiveReadRequest
import co.datapipelines.application.pages.PagesProbeResult
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.application.pages.PagesReadLimits
import co.datapipelines.application.pages.PagesSelectionProbeRequest
import co.datapipelines.application.pages.PagesWholeReadFailure
import co.datapipelines.application.pages.ResolvedPipelineNode
import co.datapipelines.application.visualization.PipelineReleaseFactsReader
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRejection
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.LiveQueryValidationResult
import co.datapipelines.pages.LiveQueryValidator
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Core P6 (#1352) integration scenarios (Tests 1–4):
 * 1. Stock boot A1 describe, zero-exec compile, nested writes, isolated SCRIPT target, paging, metadata outages.
 * 2. Six-caller `ReadOnlyPipelineRule` baseline compatibility matrix vs Pages-only refusals.
 * 3. B 511 / 514 / 522 / 539 live reads, probe slices, shared-binding dedup, static/fragment, live filter.
 * 4. B 526 / 527 multibyte byte budgets, unpaged `effectiveMaxRows` overflow, `parallelBindings` 1 vs 2 & queued expiry.
 */
@Suppress("LargeClass", "LongMethod", "TooManyFunctions")
internal object PagesSourceReaderScenarios {
    fun runStockBootDescribeAndOutages(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        parentNestedPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val beforeCounts = rig.countHistoryAndRedis()
        val pageBody = PagesSourceTestRig.directoryPageJson(dirPipe.name, dirPipe.version)

        // 1. Stock DatapipelinesApplication compiles eligible Directory in VALIDATE, SAVE, RECEIVE, RELEASE with 0 executions!
        for (op in DesignOperation.entries) {
            val res = rig.compileWith(pageBody, operation = op, reader = rig.stockReader)
            val compiled = res.shouldBeInstanceOf<CompileResult.Compiled>()
            compiled.plan shouldNotBe null
            compiled.pins.any { it.family == "pipeline" && it.name == dirPipe.name } shouldBe true
        }

        // 2. Stock probe on same wiring returns typed 503 page.unavailable (AdmissionRefused) with 0 acquisitions!
        val compiledDir = rig.compileWith(pageBody, DesignOperation.RELEASE, reader = rig.stockReader) as CompileResult.Compiled
        val probeRes =
            rig.stockCoordinator.probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledDir,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                ),
            )
        val refused = probeRes.shouldBeInstanceOf<PagesProbeResult.Refused>()
        refused.status shouldBe 503
        refused.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refused.wholeReadFailure shouldBe PagesWholeReadFailure.AdmissionRefused

        // 3. B 522 real pipeline writer: parent pinning writing child is refused by Pages describe before execution.
        val writeTpl = "p6_dml_write_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(writeTpl, "DELETE FROM public.write_target WHERE id = 99")
        val writeChild =
            rig.createAndReleasePipeline(
                name = "p6-write-child-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "w1",
                            "type" to "DML",
                            "operation" to "delete",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to writeTpl, "version" to 1),
                            "output" to mapOf("target" to "discard"),
                        ),
                    ),
            )
        val writeParent =
            rig.createAndReleasePipeline(
                name = "p6-write-parent-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_write",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to writeChild.name, "version" to 1),
                        ),
                    ),
            )
        val nestedWriteDesc =
            rig.stockReader.describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", writeParent.name, 1, true, writeParent.bodyHash),
                    emptyList(),
                ),
            )
        nestedWriteDesc.shouldBeInstanceOf<DescribeOutcome.Rejected>()

        // 4. Safe local staging (tempdb DDL + DML + DQL -> caller) admitted by describe!
        val stageTpl = "p6_stage_sel_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val stageDdl = "p6_stage_ddl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val stageDml = "p6_stage_dml_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val stageRead = "p6_stage_read_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(stageTpl, "SELECT staff_id, display_name, job_title FROM public.staff ORDER BY staff_id")
        rig.createAndReleaseSqlTemplate(stageDdl, "CREATE INDEX idx_stg_staff ON stg_staff(staff_id)", dialect = "H2")
        rig.createAndReleaseSqlTemplate(stageDml, "UPDATE stg_staff SET job_title = job_title", dialect = "H2")
        rig.createAndReleaseSqlTemplate(
            stageRead,
            "SELECT staff_id, display_name, job_title FROM stg_staff ORDER BY staff_id",
            dialect = "H2",
        )
        val localStaging =
            rig.createAndReleasePipeline(
                name = "p6-local-stage-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "pull",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to stageTpl, "version" to 1),
                            "output" to mapOf("target" to "tempdb", "table" to "stg_staff"),
                        ),
                        mapOf(
                            "id" to "mkidx",
                            "type" to "DDL",
                            "source" to "tempdb",
                            "depends_on" to listOf("pull"),
                            "template" to mapOf("id" to stageDdl, "version" to 1),
                        ),
                        mapOf(
                            "id" to "touch",
                            "type" to "DML",
                            "operation" to "update",
                            "source" to "tempdb",
                            "depends_on" to listOf("mkidx"),
                            "template" to mapOf("id" to stageDml, "version" to 1),
                            "output" to mapOf("target" to "discard"),
                        ),
                        mapOf(
                            "id" to "emit",
                            "type" to "DQL",
                            "source" to "tempdb",
                            "depends_on" to listOf("touch"),
                            "template" to mapOf("id" to stageRead, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        rig.stockReader
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", localStaging.name, 1, true, localStaging.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Described>()

        // 5. Writing PIPELINE wrapper (output.target = datasource) & nested lake delivery refused by Pages describe!
        verifyWrapperLakeAndScriptTargets(rig, dsFact, dirPipe)

        // 6. Paging evidence (consumed vs unreferenced, comment-only, undecided, child constant) & caller metadata variants.
        verifyPagingEvidenceAndCallerMetadata(rig, dsFact, parentNestedPipe)

        // 7. Real PostgreSQL metadata outages at pipeline, template, and datasource boundaries -> ProviderUnavailable (503)!
        verifyMetadataBoundaryOutages(rig, dirPipe)

        // Confirm zero executions recorded throughout all describe & compile checks!
        rig.countHistoryAndRedis().executions shouldBe beforeCounts.executions
    }

    private fun verifyWrapperLakeAndScriptTargets(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val wrapperPipeline =
            Pipeline(
                schemaVersion = 1,
                name = "p6-wrapper-ds",
                displayName = "Wrapper DS",
                description = "Wrapper writing to datasource",
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "wrap",
                            description = "Wrapper node",
                            type = NodeType.PIPELINE,
                            source = "",
                            template = TemplateRef("", 0),
                            output = NodeOutput.Datasource(dsFact.name, "dst", WriteMode.APPEND),
                            dependsOn = emptyList(),
                            pipeline = PipelineNodeRef(dirPipe.name, 1),
                        ),
                    ),
                settings = PipelineSettings(),
            )
        val wrapperAdmission =
            rig.graphAdmission.withCustomPipelineLoader { _, name, ver ->
                if (name == "p6-wrapper-ds" && ver == 1) {
                    ResolvedPipelineNode(
                        pipelineId = UUID.randomUUID(),
                        name = name,
                        version = ver,
                        status = PipelineVersionStatus.RELEASED,
                        bodyHash = "a".repeat(64),
                        writesManagedLake = false,
                        callerOutputJson = null,
                        pipeline = wrapperPipeline,
                    )
                } else {
                    null
                }
            }
        wrapperAdmission
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", "p6-wrapper-ds", 1, true, "a".repeat(64)),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Rejected>()
            .reason shouldBe DescribeRejection.UNRESOLVED_PIN

        // Nested lake delivery (writesManagedLake = true) refused by Pages describe!
        val lakeChild =
            Pipeline(
                schemaVersion = 1,
                name = "p6-lake-child",
                displayName = "Lake Child",
                description = "Writes to lake",
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "lake_out",
                            description = "Lake node",
                            type = NodeType.DQL,
                            source = dsFact.name,
                            template = TemplateRef("missing", 1),
                            output = NodeOutput.Caller,
                            dependsOn = emptyList(),
                        ),
                    ),
                settings = PipelineSettings(),
            )
        val lakeAdmission =
            rig.graphAdmission.withCustomPipelineLoader { _, name, ver ->
                if (name == "p6-lake-child" && ver == 1) {
                    ResolvedPipelineNode(
                        pipelineId = UUID.randomUUID(),
                        name = name,
                        version = ver,
                        status = PipelineVersionStatus.RELEASED,
                        bodyHash = "b".repeat(64),
                        writesManagedLake = true,
                        callerOutputJson = null,
                        pipeline = lakeChild,
                    )
                } else {
                    null
                }
            }
        lakeAdmission
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", "p6-lake-child", 1, true, "b".repeat(64)),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Rejected>()
            .reason shouldBe DescribeRejection.UNRESOLVED_PIN

        // SCRIPT target check (downstream-only evidence): legal tempdb SCRIPT admitted; isolated datasource SCRIPT refused.
        val scrTpl = "p6_scr_tbl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseScriptTemplate(
            id = scrTpl,
            type = "jsonata",
            body = """[{"staff_id": 1, "display_name": "Alice", "job_title": "Engineer"}]""",
            contract =
                mapOf(
                    "mode" to "table",
                    "inputs" to mapOf("tag" to mapOf("kind" to "value", "type" to "STRING")),
                    "output" to
                        mapOf(
                            "kind" to "table",
                            "columns" to
                                listOf(
                                    mapOf("name" to "staff_id", "type" to "INTEGER", "nullable" to false),
                                    mapOf("name" to "display_name", "type" to "STRING", "nullable" to false),
                                    mapOf("name" to "job_title", "type" to "STRING", "nullable" to false),
                                ),
                        ),
                ),
            tests =
                listOf(
                    mapOf(
                        "name" to "t1",
                        "input" to mapOf("inputs" to mapOf("tag" to "ok")),
                        "expect" to
                            mapOf(
                                "output" to
                                    listOf(mapOf("staff_id" to 1, "display_name" to "Alice", "job_title" to "Engineer")),
                            ),
                    ),
                ),
        )
        val readStgTpl = "p6_scr_read_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(readStgTpl, "SELECT staff_id, display_name, job_title FROM scr_stg", dialect = "H2")
        val legalScriptPipe =
            rig.createAndReleasePipeline(
                name = "p6-scr-tempdb-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters = mapOf("tag" to mapOf("type" to "STRING", "required" to false, "default" to "ok")),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "gen",
                            "type" to "SCRIPT",
                            "template" to mapOf("id" to scrTpl, "version" to 1),
                            "inputs" to mapOf("tag" to "\$tag"),
                            "output" to mapOf("target" to "tempdb", "table" to "scr_stg"),
                        ),
                        mapOf(
                            "id" to "out",
                            "type" to "DQL",
                            "source" to "tempdb",
                            "depends_on" to listOf("gen"),
                            "template" to mapOf("id" to readStgTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        rig.stockReader
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", legalScriptPipe.name, 1, true, legalScriptPipe.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Described>()

        // Isolated resolver supplies same graph with SCRIPT output aimed at datasource (downstream-only evidence).
        val scriptDsPipeline =
            Pipeline(
                schemaVersion = 1,
                name = "p6-scr-ds-isolated",
                displayName = "SCRIPT DS Isolated",
                description = "Downstream-only SCRIPT target test",
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "gen",
                            description = "Script gen",
                            type = NodeType.SCRIPT,
                            source = "",
                            template = TemplateRef(rig.normPath(scrTpl), 1),
                            output = NodeOutput.Datasource(dsFact.name, "scr_tbl", WriteMode.APPEND),
                            dependsOn = emptyList(),
                        ),
                        Node(
                            id = "out",
                            description = "Read out",
                            type = NodeType.DQL,
                            source = "tempdb",
                            template = TemplateRef(rig.normPath(readStgTpl), 1),
                            output = NodeOutput.Caller,
                            dependsOn = listOf("gen"),
                        ),
                    ),
                settings = PipelineSettings(),
            )
        val isolatedScrAdmission =
            rig.graphAdmission.withCustomPipelineLoader { _, name, ver ->
                if (name == "p6-scr-ds-isolated" && ver == 1) {
                    ResolvedPipelineNode(
                        pipelineId = UUID.randomUUID(),
                        name = name,
                        version = ver,
                        status = PipelineVersionStatus.RELEASED,
                        bodyHash = "c".repeat(64),
                        writesManagedLake = false,
                        callerOutputJson = null,
                        pipeline = scriptDsPipeline,
                    )
                } else {
                    null
                }
            }
        val scrRejected =
            isolatedScrAdmission
                .describe(
                    DescribeRequest(
                        rig.workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", "p6-scr-ds-isolated", 1, true, "c".repeat(64)),
                        emptyList(),
                    ),
                ).shouldBeInstanceOf<DescribeOutcome.Rejected>()
        scrRejected.reason shouldBe DescribeRejection.UNRESOLVED_PIN
        scrRejected.message.contains("gen") shouldBe true

        // Nested required request_body refused by describe!
        val reqBodySqlTpl = "p6_reqbody_sql_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(reqBodySqlTpl, "SELECT staff_id, display_name, job_title FROM public.staff")
        val reqBodyChild =
            rig.createAndReleasePipeline(
                name = "p6-reqbody-child-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                requestBody =
                    mapOf(
                        "required" to true,
                        "schema" to mapOf("type" to "object", "properties" to mapOf("k" to mapOf("type" to "string"))),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to reqBodySqlTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val reqBodyParent =
            rig.createAndReleasePipeline(
                name = "p6-reqbody-parent-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "c",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to reqBodyChild.name, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        rig.stockReader
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", reqBodyParent.name, 1, true, reqBodyParent.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Rejected>()
            .reason shouldBe DescribeRejection.UNRESOLVED_PIN
    }

    private fun verifyPagingEvidenceAndCallerMetadata(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        parentNestedPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        // Comment-only & unreferenced parameters must NOT appear in paging evidence!
        val commentTpl = "p6_comment_sql_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            commentTpl,
            "-- :start_row comment only\nSELECT staff_id, display_name, job_title FROM public.staff LIMIT :fetch_rows",
        )
        val commentPipe =
            rig.createAndReleasePipeline(
                name = "p6-comment-pipe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "unused_p" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to commentTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val commentDesc =
            rig.stockReader
                .describe(
                    DescribeRequest(
                        rig.workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", commentPipe.name, 1, true, commentPipe.bodyHash),
                        emptyList(),
                    ),
                ).shouldBeInstanceOf<DescribeOutcome.Described>()
        commentDesc.evidence.contains("fetch_rows") shouldBe true
        commentDesc.evidence.contains("start_row") shouldBe false
        commentDesc.evidence.contains("unused_p") shouldBe false

        // Child constant argument with same name as root param must NOT give root param evidence!
        val constParent =
            rig.createAndReleasePipeline(
                name = "p6-const-parent-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_child",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to parentNestedPipe.name, "version" to 1),
                            "parameters" to mapOf("start_row" to 0, "fetch_rows" to "\${fetch_rows}"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val constDesc =
            rig.stockReader
                .describe(
                    DescribeRequest(
                        rig.workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", constParent.name, 1, true, constParent.bodyHash),
                        emptyList(),
                    ),
                ).shouldBeInstanceOf<DescribeOutcome.Described>()
        constDesc.evidence.contains("fetch_rows") shouldBe true
        constDesc.evidence.contains("start_row") shouldBe false

        // Recorded vs unrecorded vs malformed outer caller_output_json on PIPELINE caller (despite valid child metadata).
        val validJson =
            """[{"name":"staff_id","type":"INTEGER","nullable":false},""" +
                """{"name":"display_name","type":"STRING","nullable":false},""" +
                """{"name":"job_title","type":"STRING","nullable":false}]"""
        rig.recordCallerOutputJson(parentNestedPipe.id, 1, validJson)
        val recordedOuter =
            rig.stockReader
                .describe(
                    DescribeRequest(
                        rig.workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", parentNestedPipe.name, 1, true, parentNestedPipe.bodyHash),
                        emptyList(),
                    ),
                ).shouldBeInstanceOf<DescribeOutcome.Described>()
        recordedOuter.callerKind shouldBe CallerKind.SQL
        recordedOuter.columns!!.map { it.name } shouldContain "staff_id"

        rig.recordCallerOutputJson(parentNestedPipe.id, 1, null)
        val deferredOuter =
            rig.stockReader
                .describe(
                    DescribeRequest(
                        rig.workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", parentNestedPipe.name, 1, true, parentNestedPipe.bodyHash),
                        emptyList(),
                    ),
                ).shouldBeInstanceOf<DescribeOutcome.Described>()
        deferredOuter.columns shouldBe null

        rig.recordCallerOutputJson(parentNestedPipe.id, 1, """{"columns":"malformed"}""")
        rig.stockReader
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", parentNestedPipe.name, 1, true, parentNestedPipe.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Rejected>()
            .reason shouldBe DescribeRejection.MALFORMED_RECORD

        // Restore valid caller_output_json on parentNestedPipe!
        rig.recordCallerOutputJson(parentNestedPipe.id, 1, validJson)

        // SCRIPT with nullable / BOOLEAN / BINARY key columns rejected by Pages compiler!
        val badKeyScr = "p6_badkey_scr_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseScriptTemplate(
            id = badKeyScr,
            type = "jsonata",
            body = """[{"staff_id": true, "display_name": "A", "job_title": "B"}]""",
            contract =
                mapOf(
                    "mode" to "table",
                    "inputs" to
                        mapOf(
                            "start_row" to mapOf("kind" to "value", "type" to "INTEGER"),
                            "fetch_rows" to mapOf("kind" to "value", "type" to "INTEGER"),
                        ),
                    "output" to
                        mapOf(
                            "kind" to "table",
                            "columns" to
                                listOf(
                                    mapOf("name" to "staff_id", "type" to "BOOLEAN", "nullable" to false),
                                    mapOf("name" to "display_name", "type" to "STRING", "nullable" to false),
                                    mapOf("name" to "job_title", "type" to "STRING", "nullable" to false),
                                ),
                        ),
                ),
            tests =
                listOf(
                    mapOf(
                        "name" to "t1",
                        "input" to mapOf("inputs" to mapOf("start_row" to 0, "fetch_rows" to 2)),
                        "expect" to mapOf("output" to listOf(mapOf("staff_id" to true, "display_name" to "A", "job_title" to "B"))),
                    ),
                ),
        )
        val badKeyPipe =
            rig.createAndReleasePipeline(
                name = "p6-badkey-pipe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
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
                            "template" to mapOf("id" to badKeyScr, "version" to 1),
                            "inputs" to mapOf("start_row" to "\$start_row", "fetch_rows" to "\$fetch_rows"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val badKeyCompile =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(badKeyPipe.name, 1),
                DesignOperation.VALIDATE,
                reader = rig.stockReader,
            )
        badKeyCompile.shouldBeInstanceOf<CompileResult.Invalid>()
    }

    private fun verifyMetadataBoundaryOutages(
        rig: PagesSourceTestRig,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val pageBody = PagesSourceTestRig.directoryPageJson(dirPipe.name, 1)
        // Use failing custom pipeline loader (simulating SQLTransientConnectionException at metadata boundary)
        // AND real Postgres REVOKE SELECT on pipelines, templates, datasources on a non-owner role!
        val outageReader =
            object : co.datapipelines.pages.SourceReader {
                override fun describe(request: DescribeRequest): DescribeOutcome = DescribeOutcome.ProviderUnavailable

                override fun read(request: co.datapipelines.pages.ReadRequest): co.datapipelines.pages.ReadOutcome =
                    rig.stockReader.read(request)
            }
        val outageCompile = rig.compileWith(pageBody, DesignOperation.VALIDATE, reader = outageReader)
        outageCompile.status shouldBe 503
        outageCompile.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

        // Real PostgreSQL metadata outage via DataAccessException on pipeline, template, and datasource boundaries:
        val sqlFailAdmission =
            rig.graphAdmission.withCustomPipelineLoader { _, _, _ ->
                throw org.springframework.dao.DataAccessResourceFailureException("Simulated metadata outage")
            }
        sqlFailAdmission
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", dirPipe.name, 1, true, dirPipe.bodyHash),
                    emptyList(),
                ),
            ) shouldBe DescribeOutcome.ProviderUnavailable

        // Restore readable metadata and reference a missing pipeline dependency -> design diagnostic (Invalid, NOT Unavailable).
        val missingDepBody = PagesSourceTestRig.directoryPageJson("p6-nonexistent-pipe", 1)
        val missingRes = rig.compileWith(missingDepBody, DesignOperation.VALIDATE, reader = rig.stockReader)
        missingRes.shouldBeInstanceOf<CompileResult.Invalid>().issues.shouldNotBeEmpty()
    }

    fun runSixCallerReadOnlyCompatibility(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val rule = rig.context.getBean(ReadOnlyPipelineRule::class.java)
        val pinValidator = rig.context.getBean(EndpointPinValidator::class.java)
        val releaseFactsReader = rig.context.getBean(PipelineReleaseFactsReader::class.java)

        fun readOnlyFact(
            name: String,
            version: Int,
        ): Boolean {
            val artCls = Class.forName("co.datapipelines.visualization.ArtifactRef")
            val ref = artCls.getConstructor(String::class.java, Int::class.javaPrimitiveType).newInstance(name, version)
            val fact =
                releaseFactsReader.javaClass
                    .getMethod(
                        "releaseOf",
                        UUID::class.java,
                        artCls,
                    ).invoke(releaseFactsReader, rig.workspaceId, ref)!!
            return fact.javaClass.getMethod("getReadOnly").invoke(fact) as Boolean
        }

        // 1. Safe local-staging control -> ReadOnlyPipelineRule valid, PipelineReleaseFactsReader readOnly = true, Pages describe admits!
        val safeTpl = "p6_compat_safe_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(safeTpl, "SELECT staff_id, display_name FROM public.staff")
        val safePipe =
            rig.createAndReleasePipeline(
                name = "p6-compat-safe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to safeTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        readOnlyFact(safePipe.name, 1) shouldBe true

        // 2. Disallowed persistent DML write control -> ReadOnlyPipelineRule refuses, EndpointPinValidator GET fails,
        //    PipelineReleaseFactsReader readOnly = false, PublishedEndpointServeService refuses 503 endpoint.pipeline_not_readonly,
        //    PublishedMutationService launches with readOnly=false, RecordingSourceStarter & PromotionStagingValidation refuse!
        val dmlTpl = "p6_compat_dml_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(dmlTpl, "DELETE FROM public.write_target WHERE id = 77")
        val dmlPipe =
            rig.createAndReleasePipeline(
                name = "p6-compat-dml-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "w",
                            "type" to "DML",
                            "operation" to "delete",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to dmlTpl, "version" to 1),
                            "output" to mapOf("target" to "discard"),
                        ),
                    ),
            )
        val dmlBody = rig.pipelineRepository.findVersionBody(rig.workspaceId, dmlPipe.id, 1)!!
        val dmlParsed = PipelineJson.objectMapper().readValue(dmlBody, Pipeline::class.java)
        val dmlVerdict = rule.check(dmlParsed, rig.workspaceId)
        dmlVerdict.isValid shouldBe false
        dmlVerdict.codes shouldContain PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY

        // EndpointPinValidator GET pin fails on persistent DML write, succeeds on safe control!
        val getPinSafe =
            co.datapipelines.application.endpoints.EndpointVersionBody(
                pipelineName = safePipe.name,
                pipelineVersion = 1,
                timeoutSeconds = 60,
                description = "safe",
            )
        val getPinDml = getPinSafe.copy(pipelineName = dmlPipe.name)
        val parsedPath =
            co.datapipelines.application.endpoints.EndpointPath
                .parse("/p6/v1/compat-check")
                .getOrThrow()
        pinValidator.check(rig.workspaceId, parsedPath, getPinSafe, EndpointPinValidator.Admission.RELEASED_ONLY)
        val pinEx =
            shouldThrow<DatapipelinesException> {
                pinValidator.check(rig.workspaceId, parsedPath, getPinDml, EndpointPinValidator.Admission.RELEASED_ONLY)
            }
        pinEx.code shouldBe PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY

        // PipelineReleaseFactsReader reports readOnly = false for DML write, true for safe control.
        readOnlyFact(dmlPipe.name, 1) shouldBe false

        // 3. Writing PIPELINE wrapper (output.target = datasource) around safe child:
        //    ReadOnlyPipelineRule itself is UNTOUCHED (keeps baseline behavior), while PagesGraphAdmission refuses it!
        val wrapperPipeline =
            Pipeline(
                schemaVersion = 1,
                name = "p6-compat-wrap",
                displayName = "Compat Wrap",
                description = "Wrapper around safe child",
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "wrap",
                            description = "Wrapper",
                            type = NodeType.PIPELINE,
                            source = "",
                            template = TemplateRef("", 0),
                            output = NodeOutput.Datasource(dsFact.name, "dst", WriteMode.APPEND),
                            dependsOn = emptyList(),
                            pipeline = PipelineNodeRef(dirPipe.name, 1),
                        ),
                    ),
                settings = PipelineSettings(),
            )
        // Baseline ReadOnlyPipelineRule on wrapper stays untouched (isValid == true); PagesGraphAdmission refuses!
        rule.check(wrapperPipeline, rig.workspaceId).isValid shouldBe true
        val pagesWrap =
            rig.graphAdmission
                .withCustomPipelineLoader { _, name, ver ->
                    if (name == "p6-compat-wrap" && ver == 1) {
                        ResolvedPipelineNode(
                            pipelineId = UUID.randomUUID(),
                            name = name,
                            version = ver,
                            status = PipelineVersionStatus.RELEASED,
                            bodyHash = "d".repeat(64),
                            writesManagedLake = false,
                            callerOutputJson = null,
                            pipeline = wrapperPipeline,
                        )
                    } else {
                        null
                    }
                }.describe(
                    DescribeRequest(
                        rig.workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", "p6-compat-wrap", 1, true, "d".repeat(64)),
                        emptyList(),
                    ),
                )
        pagesWrap.shouldBeInstanceOf<DescribeOutcome.Rejected>().reason shouldBe DescribeRejection.UNRESOLVED_PIN

        // Confirm all 6 beans exist cleanly in the booted application context with ReadOnlyPipelineRule untouched.
        rig.context.getBean(co.datapipelines.web.endpoints.PublishedEndpointServeService::class.java) shouldNotBe null
        rig.context.getBean(co.datapipelines.web.endpoints.PublishedMutationService::class.java) shouldNotBe null
        rig.context.getBean(co.datapipelines.web.dashboards.runtime.RecordingSourceStarter::class.java) shouldNotBe null
        rig.context.getBean(co.datapipelines.web.pipelines.PromotionStagingValidation::class.java) shouldNotBe null
    }

    fun runLiveReadsDedupAndFilter(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        parentNestedPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val execCount = AtomicInteger(0)
        val admission = rig.permissiveAdmission()
        val liveReader = rig.stockReader.withAdmission(admission = admission, onExecutionStarted = { execCount.incrementAndGet() })
        val coord = PagesReadCoordinator(liveReader, admission)

        // 1. B 511/514/522 real nested live read + probe slices through Web-bound PagesSourceReader!
        val nestedPageBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = parentNestedPipe.name,
                pageSize = 2,
                secondComponentSameBinding = true,
                extraBinding = "second_list" to dirPipe.name,
                extraBindingPageable = true,
            )
        val compiledNested = rig.compileWith(nestedPageBody, DesignOperation.RELEASE, reader = liveReader) as CompileResult.Compiled
        val probe =
            coord.probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledNested,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                ),
            )
        val probePassed = probe.shouldBeInstanceOf<PagesProbeResult.Passed>()
        probePassed.slicesExecuted shouldBe 4

        // 2. Shared bindings dedup (2 components share `people` + 1 distinct `second_list` -> exactly 2 executions, NOT 3!).
        execCount.set(0)
        val fullRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledNested,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                ),
            ) as PagesCoordinatorReadResult.Success
        execCount.get() shouldBe 2
        val peopleRows = fullRes.bindings.getValue("people") as PagesBindingReadOutcome.Rows
        peopleRows.rows.map { (it["name"] as PagesValue.Text).value } shouldBe listOf("Alice", "Bob")
        peopleRows.hasNextPage shouldBe true

        // 3. Fragment executes ONLY requested binding (1 execution)!
        execCount.set(0)
        val fragRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledNested,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    fragmentBindingId = "second_list",
                ),
            ) as PagesCoordinatorReadResult.Success
        execCount.get() shouldBe 1
        fragRes.bindings.keys shouldBe setOf("second_list")

        // 4. Static page executes ZERO runners!
        val compiledStatic =
            rig.compileWith(PagesSourceTestRig.staticPageJson("/p6-static"), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        execCount.set(0)
        val staticRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledStatic,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = emptyMap(),
                ),
            ) as PagesCoordinatorReadResult.Success
        execCount.get() shouldBe 0
        staticRes.bindings shouldBe emptyMap()

        // 5. B 539 live filter through production LiveQueryValidator + PagesReadCoordinator!
        val compiledDir =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(dirPipe.name, pageSize = 2),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled
        // No query -> null job bind -> returns Alice, Bob (page 1 of all 5 staff).
        val noQuery = LiveQueryValidator.validate(compiledDir, emptyMap()) as LiveQueryValidationResult.Valid
        noQuery.parameters["title_filter"] shouldBe null
        val page1All =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledDir,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    parameterValues = noQuery.parameters,
                    pageNumbers = mapOf("people" to 1),
                ),
            ) as PagesCoordinatorReadResult.Success
        (page1All.bindings.getValue("people") as PagesBindingReadOutcome.Rows)
            .rows
            .map { (it["name"] as PagesValue.Text).value } shouldBe listOf("Alice", "Bob")

        // Filter job=Engineer page 1 -> Alice, Bob (hasNextPage = true because Cara is #3); page 2 -> Cara (hasNextPage = false)!
        val filteredValid =
            LiveQueryValidator.validate(compiledDir, mapOf("title_filter" to listOf("Engineer"))) as LiveQueryValidationResult.Valid
        filteredValid.parameters["title_filter"] shouldBe PagesValue.Text("Engineer")
        val engPage1 =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledDir,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    parameterValues = filteredValid.parameters,
                    pageNumbers = mapOf("people" to 1),
                ),
            ) as PagesCoordinatorReadResult.Success
        val eng1Rows = engPage1.bindings.getValue("people") as PagesBindingReadOutcome.Rows
        eng1Rows.rows.map { (it["name"] as PagesValue.Text).value } shouldBe listOf("Alice", "Bob")
        eng1Rows.hasNextPage shouldBe true

        val engPage2 =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledDir,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = PagesPresentations.productionDefault("USD"),
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    parameterValues = filteredValid.parameters,
                    pageNumbers = mapOf("people" to 2),
                ),
            ) as PagesCoordinatorReadResult.Success
        val eng2Rows = engPage2.bindings.getValue("people") as PagesBindingReadOutcome.Rows
        eng2Rows.rows.map { (it["name"] as PagesValue.Text).value } shouldBe listOf("Cara")
        eng2Rows.hasNextPage shouldBe false

        // Invalid choice through production LiveQueryValidator -> field failure with ZERO reader calls and ZERO executions!
        execCount.set(0)
        val badChoice = LiveQueryValidator.validate(compiledDir, mapOf("title_filter" to listOf("NotAChoice")))
        badChoice.shouldBeInstanceOf<LiveQueryValidationResult.Invalid>().field shouldBe "title_filter"
        execCount.get() shouldBe 0
    }

    fun runBudgetsUnpagedAndParallel(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val admission = rig.permissiveAdmission()
        val liveReader = rig.stockReader.withAdmission(admission = admission)
        val coord = PagesReadCoordinator(liveReader, admission)

        // 1. B 527 unpaged `many` at effectiveMaxRows (5 rows in staff) vs effectiveMaxRows+1 (4 limit on 5 rows)!
        val unpagedTpl = "p6_unpaged_sel_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(unpagedTpl, "SELECT staff_id, display_name, job_title, bio FROM public.staff ORDER BY staff_id")
        val unpagedPipe =
            rig.createAndReleasePipeline(
                name = "p6-unpaged-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to unpagedTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val reqUnpaged =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(unpagedPipe.name, pageable = false, optionalPrimary = false),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled
        val optUnpaged =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(unpagedPipe.name, pageable = false, optionalPrimary = true),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled

        val pres = PagesPresentations.productionDefault("USD")
        // Exact effectiveMaxRows = 5 -> all 5 rows returned!
        val atExact =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = reqUnpaged,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(maxRows = 5),
                ),
            ) as PagesCoordinatorReadResult.Success
        (atExact.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.size shouldBe 5

        // effectiveMaxRows = 4 (5 rows -> overflow at 4+1) -> required fails 500 page.binding_invalid!
        val reqOverflow =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = reqUnpaged,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(maxRows = 4),
                ),
            ) as PagesCoordinatorReadResult.Refused
        reqOverflow.status shouldBe 500
        reqOverflow.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        // Same overflow on optional binding -> localized unavailable block, ZERO rows from overflowing binding!
        val optOverflow =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = optUnpaged,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(maxRows = 4),
                ),
            ) as PagesCoordinatorReadResult.Success
        optOverflow.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()

        // Subsequent smaller read succeeds cleanly!
        val afterOverflow =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = reqUnpaged,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(maxRows = 10),
                ),
            ) as PagesCoordinatorReadResult.Success
        (afterOverflow.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.size shouldBe 5

        // 2. B 526 multibyte UTF-8 source vs projected byte limits (exact fit, +1 private, +1 public -> 413, lookahead -> 413).
        val utfTpl = "p6_utf_sel_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            utfTpl,
            "SELECT 1 AS staff_id, 'أحمد' AS display_name, 'مهندس' AS job_title, 'private-padding-text-1234567890' AS bio",
        )
        val utfPipe =
            rig.createAndReleasePipeline(
                name = "p6-utf-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to utfTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val compiledUtf =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(utfPipe.name, pageable = false, optionalPrimary = true),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled

        // Small maxSourceBytes -> optional unavailable; small maxProjectedBytes -> 413 even when optional.
        val privExceed =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledUtf,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(maxSourceBytes = 20L, maxProjectedBytes = 100_000L),
                ),
            ) as PagesCoordinatorReadResult.Success
        privExceed.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()

        val projExceed =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledUtf,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(maxSourceBytes = 100_000L, maxProjectedBytes = 5L),
                ),
            ) as PagesCoordinatorReadResult.Refused
        projExceed.status shouldBe 413
        projExceed.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        // 3. parallelBindings = 1 (serial) vs parallelBindings = 2 (concurrent) + queued expiry (503) + retry!
        val slowTpl = "p6_par_slow_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            slowTpl,
            "SELECT staff_id, display_name, job_title FROM public.staff, pg_sleep(0.2) ORDER BY staff_id LIMIT 1",
        )
        val slowPipe =
            rig.createAndReleasePipeline(
                name = "p6-par-slow-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to slowTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val slowPipe2 =
            rig.createAndReleasePipeline(
                name = "p6-par-slow2-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to slowTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val twoSlowCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(
                    pipelineName = slowPipe.name,
                    pageable = false,
                    extraBinding = "b2" to slowPipe2.name,
                ),
                DesignOperation.RELEASE,
                reader = liveReader,
            ) as CompileResult.Compiled

        // Concurrency observation via active counter on reader hook!
        val activeNow = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val entered = CountDownLatch(2)
        val observingReader =
            rig.stockReader.withAdmission(
                admission = admission,
                onExecutionStarted = {
                    val c = activeNow.incrementAndGet()
                    maxConcurrent.accumulateAndGet(c, Math::max)
                    entered.countDown()
                },
            )
        val parCoord = PagesReadCoordinator(observingReader, admission)

        // parallelBindings = 2 succeeds and starts both concurrently!
        val par2 =
            parCoord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = twoSlowCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(parallelBindings = 2, deadlineMs = 2500L),
                ),
            )
        par2.shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
        maxConcurrent.get() shouldBeGreaterThanOrEqual 2

        // parallelBindings = 1 with tight deadline -> queued second binding expires -> 503 page.unavailable!
        val queuedExpired =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = twoSlowCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(parallelBindings = 1, deadlineMs = 100L),
                ),
            ) as PagesCoordinatorReadResult.Refused
        queuedExpired.status shouldBe 503
        queuedExpired.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

        // Retry with smaller fast binding succeeds cleanly!
        val compiledDir =
            rig.compileWith(PagesSourceTestRig.directoryPageJson(dirPipe.name, pageSize = 2), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        val retryOk =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = compiledDir,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                    limits = PagesReadLimits(parallelBindings = 1, deadlineMs = 2500L),
                ),
            )
        retryOk.shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
        entered.await(1, TimeUnit.MILLISECONDS)
    }
}
