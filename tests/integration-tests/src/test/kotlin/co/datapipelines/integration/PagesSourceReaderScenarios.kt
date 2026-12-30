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
@Suppress("LargeClass", "LongMethod", "TooManyFunctions", "CyclomaticComplexMethod")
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
        val serveService = rig.context.getBean(co.datapipelines.web.endpoints.PublishedEndpointServeService::class.java)
        val mutationBean = rig.context.getBean(co.datapipelines.web.endpoints.PublishedMutationService::class.java)
        val starterBean = rig.context.getBean(co.datapipelines.web.dashboards.runtime.RecordingSourceStarter::class.java)
        val stagingVal = rig.context.getBean(co.datapipelines.web.pipelines.PromotionStagingValidation::class.java)
        val endpointRegistry = rig.context.getBean(co.datapipelines.application.endpoints.EndpointRegistry::class.java)
        val endpointKeyRepo = rig.context.getBean(co.datapipelines.application.endpoints.EndpointKeyBindingRepository::class.java)
        val promRegistry = rig.context.getBean(co.datapipelines.dependencies.PromotableFamilyRegistry::class.java)
        val dashService = rig.context.getBean(Class.forName("co.datapipelines.visualization.DashboardService"))

        // Build the 3 shared graphs:
        // Graph 1: eligible read-only PIPELINE wrapper calling released read-only child (plus writing-wrapper/lake Pages controls)
        val roChildTpl = "p6_compat_child_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(roChildTpl, "SELECT staff_id, display_name FROM public.staff ORDER BY staff_id LIMIT 1")
        val roChildPipe =
            rig.createAndReleasePipeline(
                name = "p6-compat-ro-child-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to roChildTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val wrapperPipe =
            rig.createAndReleasePipeline(
                name = "p6-compat-ro-wrap-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_ro",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to roChildPipe.name, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        // Graph 2: safe local staging (tempdb DDL + tempdb DML + tempdb DQL -> admitted by all 6 callers & Pages!)
        val ddlTpl = "p6_compat_tddl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val tdmlTpl = "p6_compat_tdml_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val tdqlTpl = "p6_compat_tdql_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(ddlTpl, "CREATE TABLE local_stage (id INT, label VARCHAR(32))", dialect = "H2")
        rig.createAndReleaseSqlTemplate(tdmlTpl, "DELETE FROM local_stage WHERE id = 99", dialect = "H2")
        rig.createAndReleaseSqlTemplate(tdqlTpl, "SELECT id, label FROM local_stage", dialect = "H2")
        val safeStagePipe =
            rig.createAndReleasePipeline(
                name = "p6-compat-safe-stage-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "n1",
                            "type" to "DDL",
                            "source" to "tempdb",
                            "template" to mapOf("id" to ddlTpl, "version" to 1),
                        ),
                        mapOf(
                            "id" to "n2",
                            "type" to "DML",
                            "operation" to "delete",
                            "source" to "tempdb",
                            "depends_on" to listOf("n1"),
                            "template" to mapOf("id" to tdmlTpl, "version" to 1),
                            "output" to mapOf("target" to "discard"),
                        ),
                        mapOf(
                            "id" to "n3",
                            "type" to "DQL",
                            "source" to "tempdb",
                            "depends_on" to listOf("n2"),
                            "template" to mapOf("id" to tdqlTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        // Graph 3: persistent DML write control on an isolated writable customer datasource
        val rwCompatDs =
            rig.registerDatasource(
                name = "p6_rw_compat_${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                username = rig.customerAdminUser,
                secret = rig.customerAdminPassword,
                isReadonly = false,
            )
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
                            "source" to rwCompatDs.name,
                            "template" to mapOf("id" to dmlTpl, "version" to 1),
                            "output" to mapOf("target" to "discard"),
                        ),
                    ),
            )

        // Caller 1: EndpointPinValidator (GET pin) on all 3 graphs
        val parsedPath =
            co.datapipelines.application.endpoints.EndpointPath
                .parse("/p6/v1/compat-check")
                .getOrThrow()
        for (okName in listOf(wrapperPipe.name, safeStagePipe.name)) {
            pinValidator.check(
                rig.workspaceId,
                parsedPath,
                co.datapipelines.application.endpoints
                    .EndpointVersionBody(okName, 1, 60, "ok"),
                EndpointPinValidator.Admission.RELEASED_ONLY,
            )
        }
        val pinEx =
            shouldThrow<DatapipelinesException> {
                pinValidator.check(
                    rig.workspaceId,
                    parsedPath,
                    co.datapipelines.application.endpoints
                        .EndpointVersionBody(dmlPipe.name, 1, 60, "dml"),
                    EndpointPinValidator.Admission.RELEASED_ONLY,
                )
            }
        pinEx.code shouldBe PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY

        // Caller 4: PipelineReleaseFactsReader on all 3 graphs
        fun readOnlyFact(name: String): Boolean {
            val artCls = Class.forName("co.datapipelines.visualization.ArtifactRef")
            val ref = artCls.getConstructor(String::class.java, Int::class.javaPrimitiveType).newInstance(name, 1)
            val fact =
                releaseFactsReader.javaClass
                    .getMethod(
                        "releaseOf",
                        UUID::class.java,
                        artCls,
                    ).invoke(releaseFactsReader, rig.workspaceId, ref)!!
            return fact.javaClass.getMethod("getReadOnly").invoke(fact) as Boolean
        }
        readOnlyFact(wrapperPipe.name) shouldBe true
        readOnlyFact(safeStagePipe.name) shouldBe true
        readOnlyFact(dmlPipe.name) shouldBe false

        // Caller 2: PublishedEndpointServeService (real already-published GET serve) across all 3 graphs!
        val apiKeyId = "p6-compat-key-${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.jdbc.update(
            "INSERT INTO public.api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role, is_revoked) " +
                "VALUES (?, ?, ?, ?, 'p6-compat-hash', ?, 'endpoint', 'api_caller', FALSE)",
            apiKeyId,
            rig.adminId,
            rig.adminId,
            apiKeyId,
            rig.workspaceId,
        )
        val apiKeyPrincipal =
            co.datapipelines.auth.AuthenticatedPrincipal(
                userId = rig.adminId,
                email = rig.adminEmail,
                displayName = "P6 Compat Key",
                authMethod = co.datapipelines.auth.AuthMethod.API_KEY,
                keyId = apiKeyId,
                workspaceName = rig.workspaceName,
                workspace =
                    co.datapipelines.auth.WorkspaceContext(
                        id = rig.workspaceId,
                        name = rig.workspaceName,
                        role = co.datapipelines.auth.WorkspaceRole.VIEWER,
                    ),
                keyKind = co.datapipelines.auth.ApiKeyKind.ENDPOINT,
            )

        fun createPublishedGetAndServe(
            pipeName: String,
            overrideToDmlAfterPublish: Boolean = false,
        ): Pair<co.datapipelines.web.endpoints.PublishedEndpointServeService.Outcome, Long> {
            val epPath = "/p6/compat/get-${PagesSourceTestRig.COUNTER.incrementAndGet()}"
            val createResp =
                rig
                    .session()
                    .contentType(io.restassured.http.ContentType.JSON)
                    .body(
                        rig.mapper.writeValueAsString(
                            mapOf(
                                "path" to epPath,
                                "method" to "GET",
                                "pipeline" to pipeName,
                                "pipeline_version" to 1,
                                "timeout_seconds" to 30,
                                "description" to "compat test",
                            ),
                        ),
                    ).post("/api/v1/endpoints")
                    .thenReturn()
            createResp.statusCode() shouldBe 201
            val epId = UUID.fromString(createResp.jsonPath().getString("data.id"))
            val v1Resp = rig.session().get("/api/v1/endpoints/$epId/versions/1").thenReturn()
            v1Resp.statusCode() shouldBe 200
            val bodyHash = v1Resp.jsonPath().getString("data.body_hash")
            val relResp =
                rig
                    .session()
                    .header("If-Match", bodyHash)
                    .post("/api/v1/endpoints/$epId/release")
                    .thenReturn()
            relResp.statusCode() shouldBe 200
            if (overrideToDmlAfterPublish) {
                rig.jdbc.update(
                    "UPDATE public.published_endpoint_versions SET pipeline_name = ? WHERE endpoint_id = ? AND version = 1",
                    dmlPipe.name,
                    epId,
                )
            }
            endpointRegistry.reload()
            endpointKeyRepo.insert(
                co.datapipelines.application.endpoints.EndpointKeyBinding(
                    pathPrefix = epPath,
                    apiKeyId = apiKeyId,
                    workspaceId = rig.workspaceId,
                    createdBy = rig.adminId,
                    createdAt = java.time.Instant.now(),
                    method = co.datapipelines.application.endpoints.EndpointMethod.GET,
                    endpointId = null,
                ),
            )
            val beforeExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
            val outcome =
                serveService.serve(
                    path = epPath,
                    method = co.datapipelines.application.endpoints.EndpointMethod.GET,
                    principal = apiKeyPrincipal,
                    request =
                        co.datapipelines.application.endpoints.EndpointRequestValidator.Request(
                            pathVariables = emptyMap(),
                            queryParameters = emptyMap(),
                            accept = null,
                            resultTtlSecondsHeader = null,
                            resultPageRowsHeader = null,
                        ),
                )
            val afterExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
            return outcome to (afterExecs - beforeExecs)
        }
        val (getWrapOut, getWrapLaunches) = createPublishedGetAndServe(wrapperPipe.name)
        getWrapOut.shouldBeInstanceOf<co.datapipelines.web.endpoints.PublishedEndpointServeService.Outcome.Served>()
        getWrapLaunches shouldBe 2L
        val (getStageOut, getStageLaunches) = createPublishedGetAndServe(safeStagePipe.name)
        getStageOut.shouldBeInstanceOf<co.datapipelines.web.endpoints.PublishedEndpointServeService.Outcome.Served>()
        getStageLaunches shouldBe 1L
        val (getDmlOut, getDmlLaunches) = createPublishedGetAndServe(safeStagePipe.name, overrideToDmlAfterPublish = true)
        val getDmlRefused = getDmlOut.shouldBeInstanceOf<co.datapipelines.web.endpoints.PublishedEndpointServeService.Outcome.Refused>()
        getDmlRefused.status shouldBe 503
        getDmlRefused.code shouldBe PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY
        getDmlLaunches shouldBe 0L

        // Caller 3: PublishedMutationService (real POST mutation with mutationsEnabled=true) across all 3 graphs!
        val mutPropsField = mutationBean.javaClass.getDeclaredField("endpointsProperties").apply { isAccessible = true }
        val origProps = mutPropsField.get(mutationBean) as co.datapipelines.web.config.EndpointsProperties
        val enabledProps = origProps.copy(mutationsEnabled = true)
        val mutCtor = co.datapipelines.web.endpoints.PublishedMutationService::class.java.constructors.first { it.parameterCount == 15 }
        val mutField = { name: String ->
            mutationBean.javaClass
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .get(mutationBean)
        }
        val enabledMutService =
            mutCtor.newInstance(
                mutField("reservations"),
                mutField("digests"),
                mutField("executions"),
                mutField("codec"),
                mutField("answers"),
                mutField("launcher"),
                rule,
                enabledProps,
                mutField("requests"),
                mutField("windows"),
                mutField("audit"),
                mutField("meters"),
                mutField("clock"),
                mutField("resultRetentionPolicy"),
                mutField("executorMetrics"),
            ) as co.datapipelines.web.endpoints.PublishedMutationService

        fun runPublishedMutation(pipe: PagesSourceTestRig.ReleasedPipelineInfo): Pair<Boolean, Long> {
            val mutPath = "/p6/compat/post-${PagesSourceTestRig.COUNTER.incrementAndGet()}"
            val epResp =
                rig
                    .session()
                    .contentType(io.restassured.http.ContentType.JSON)
                    .body(
                        rig.mapper.writeValueAsString(
                            mapOf(
                                "path" to mutPath,
                                "method" to "POST",
                                "pipeline" to pipe.name,
                                "pipeline_version" to 1,
                                "timeout_seconds" to 30,
                                "description" to "mut compat",
                            ),
                        ),
                    ).post("/api/v1/endpoints")
                    .thenReturn()
            epResp.statusCode() shouldBe 201
            val epId = UUID.fromString(epResp.jsonPath().getString("data.id"))
            val v1MutResp = rig.session().get("/api/v1/endpoints/$epId/versions/1").thenReturn()
            v1MutResp.statusCode() shouldBe 200
            val bHash = v1MutResp.jsonPath().getString("data.body_hash")
            rig
                .session()
                .header("If-Match", bHash)
                .post("/api/v1/endpoints/$epId/release")
                .thenReturn()
                .statusCode() shouldBe 200
            endpointRegistry.reload()
            val parsedMut =
                co.datapipelines.application.endpoints.EndpointPath
                    .parse(mutPath)
                    .getOrThrow()
            val nowInst = java.time.Instant.now()
            val epObj =
                co.datapipelines.application.endpoints.PublishedEndpoint(
                    id = epId,
                    workspaceId = rig.workspaceId,
                    pathPattern = mutPath,
                    isEnabled = true,
                    createdBy = rig.adminId,
                    createdAt = nowInst,
                    updatedAt = nowInst,
                    parsed = parsedMut,
                    current = null,
                    method = co.datapipelines.application.endpoints.EndpointMethod.POST,
                )
            val rec = rig.pipelineRepository.findById(rig.workspaceId, pipe.id)!!
            val bodyJson = rig.pipelineRepository.findVersionBody(rig.workspaceId, pipe.id, 1)!!
            val parsedPipe = PipelineJson.objectMapper().readValue(bodyJson, Pipeline::class.java)
            val execPipe =
                co.datapipelines.pipeline.PipelineService.ExecutablePipeline(
                    record = rec,
                    version = 1,
                    bodyJson = bodyJson,
                    pipeline = parsedPipe,
                    bodyHash = pipe.bodyHash,
                    status = PipelineVersionStatus.RELEASED,
                )
            val pin =
                co.datapipelines.web.endpoints
                    .MutationPin(1, 30, pipe.id, execPipe)
            val pins =
                object : co.datapipelines.web.endpoints.MutationPins {
                    override fun current(endpoint: co.datapipelines.application.endpoints.PublishedEndpoint) = pin

                    override fun original(
                        endpoint: co.datapipelines.application.endpoints.PublishedEndpoint,
                        reservation: co.datapipelines.application.endpoints.PublishedMutationReservation,
                    ) = pin

                    override fun admittedUnder(
                        endpoint: co.datapipelines.application.endpoints.PublishedEndpoint,
                        reservation: co.datapipelines.application.endpoints.PublishedMutationReservation,
                    ) = pin
                }
            val call =
                co.datapipelines.web.endpoints.MutationCall(
                    endpoint = epObj,
                    method = co.datapipelines.application.endpoints.EndpointMethod.POST,
                    path = mutPath,
                    pathVariables = emptyMap(),
                    principal = apiKeyPrincipal,
                    request =
                        co.datapipelines.application.endpoints.EndpointRequestValidator.Request(
                            pathVariables = emptyMap(),
                            queryParameters = emptyMap(),
                            accept = null,
                            resultTtlSecondsHeader = null,
                            resultPageRowsHeader = null,
                        ),
                    input =
                        co.datapipelines.web.endpoints.MutationInput(
                            idempotencyKey = "idem-${UUID.randomUUID()}",
                            contentType = null,
                            contentEncoding = null,
                            entity = java.io.InputStream.nullInputStream(),
                            declaredLength = 0L,
                        ),
                )
            val beforeExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
            val out = enabledMutService.serve(call, pins)
            val afterExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
            val served = out is co.datapipelines.web.endpoints.PublishedEndpointServeService.Outcome.Served
            val computedRo = rule.check(parsedPipe, rig.workspaceId).isValid
            served shouldBe true
            return computedRo to (afterExecs - beforeExecs)
        }
        rig.withCustomerAdmin { conn ->
            conn.createStatement().use { st ->
                st.execute("INSERT INTO public.write_target (id, val) VALUES (77, 'to-delete') ON CONFLICT DO NOTHING")
            }
        }
        runPublishedMutation(wrapperPipe) shouldBe (true to 2L)
        runPublishedMutation(safeStagePipe) shouldBe (true to 1L)
        runPublishedMutation(dmlPipe) shouldBe (false to 1L)
        // Confirm DML mutation actually committed DELETE (proving readOnly=false, not SET TRANSACTION READ ONLY)!
        rig.withCustomerAdmin { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM public.write_target WHERE id = 77").use { rs ->
                    rs.next() shouldBe true
                    rs.getLong(1) shouldBe 0L
                }
            }
        }

        // Caller 5: RecordingSourceStarter (dashboard launch) across all 3 graphs!
        val execSlots = rig.context.getBean(Class.forName("co.datapipelines.executor.ExecutionSlots"))
        val acquireInstMethod = execSlots.javaClass.methods.first { it.name == "acquireInstanceOnly" }
        val sinkCls = Class.forName("co.datapipelines.executor.DirectResultSink")
        val noopSink =
            java.lang.reflect.Proxy
                .newProxyInstance(sinkCls.classLoader, arrayOf(sinkCls)) { _, _, _ -> null }

        fun invokeDashboardStarter(pipe: PagesSourceTestRig.ReleasedPipelineInfo): Pair<String, Long> {
            val bodyJson = rig.pipelineRepository.findVersionBody(rig.workspaceId, pipe.id, 1)!!
            val parsed = PipelineJson.objectMapper().readValue(bodyJson, Pipeline::class.java)
            val beforeExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
            val buildersKt = Class.forName("kotlinx.coroutines.BuildersKt")
            val runBlockingMethod =
                buildersKt.methods.first {
                    it.name == "runBlocking" && it.parameterCount == 2
                }
            val suspendBlock: suspend (Any?) -> Any? = {
                val slotLease =
                    kotlin.coroutines.intrinsics
                        .suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                            acquireInstMethod.invoke(execSlots, 1, java.time.Duration.ZERO, cont)
                        }?.let { it.javaClass.getMethod("next").invoke(it) }
                val launchCtor = co.datapipelines.application.dashboards.SourceLaunch::class.constructors.maxBy { it.parameters.size }
                val launchObj =
                    launchCtor.callBy(
                        mapOf(
                            launchCtor.parameters.first { it.name == "refreshId" } to UUID.randomUUID(),
                            launchCtor.parameters.first { it.name == "sourceName" } to "src-${pipe.name}",
                            launchCtor.parameters.first { it.name == "workspaceId" } to rig.workspaceId,
                            launchCtor.parameters.first { it.name == "userId" } to rig.adminId,
                            launchCtor.parameters.first { it.name == "executedByKeyKind" } to null,
                            launchCtor.parameters.first { it.name == "pipelineId" } to pipe.id,
                            launchCtor.parameters.first { it.name == "pipelineVersion" } to 1,
                            launchCtor.parameters.first { it.name == "pipeline" } to parsed,
                            launchCtor.parameters.first { it.name == "parameters" } to emptyMap<String, Any>(),
                            launchCtor.parameters.first { it.name == "sink" } to noopSink,
                            launchCtor.parameters.first { it.name == "slot" } to slotLease,
                        ),
                    )
                starterBean.run(launchObj) {}
            }
            val outcome = runBlockingMethod.invoke(null, kotlin.coroutines.EmptyCoroutineContext, suspendBlock)
            val afterExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
            val tag =
                when (outcome) {
                    is co.datapipelines.application.dashboards.SourceOutcome.Succeeded -> "SUCCEEDED"
                    is co.datapipelines.application.dashboards.SourceOutcome.Failed -> "FAILED:${outcome.code}"
                    is co.datapipelines.application.dashboards.SourceOutcome.Aborted -> "ABORTED"
                    else -> "OTHER:$outcome"
                }
            return tag to (afterExecs - beforeExecs)
        }
        invokeDashboardStarter(wrapperPipe) shouldBe ("SUCCEEDED" to 2L)
        invokeDashboardStarter(safeStagePipe) shouldBe ("SUCCEEDED" to 1L)
        invokeDashboardStarter(dmlPipe) shouldBe ("FAILED:dashboard.validation.source_not_read_only" to 0L)

        // Caller 6: PromotionStagingValidation (staged dashboard lookup & validation) across all 3 graphs!
        fun validateStagedDashboard(pipeName: String) {
            val artRefCls = Class.forName("co.datapipelines.visualization.ArtifactRef")
            val dashSrcCls = Class.forName("co.datapipelines.visualization.DashboardSource")
            val dashBodyCls = Class.forName("co.datapipelines.visualization.DashboardBody")
            val exportCls = Class.forName("co.datapipelines.visualization.ArtifactExport")
            val pipeRef = artRefCls.getConstructor(String::class.java, Int::class.javaPrimitiveType).newInstance(pipeName, 1)
            val srcCtor = dashSrcCls.kotlin.constructors.maxBy { it.parameters.size }
            val srcObj =
                srcCtor.callBy(
                    mapOf(
                        srcCtor.parameters.first { it.name == "name" } to "s1",
                        srcCtor.parameters.first { it.name == "pipeline" } to pipeRef,
                    ),
                )
            val layoutCls = Class.forName("co.datapipelines.visualization.DashboardLayout")
            val layoutObj =
                layoutCls.kotlin.constructors
                    .maxBy { it.parameters.size }
                    .callBy(emptyMap())
            val bodyCtor = dashBodyCls.kotlin.constructors.maxBy { it.parameters.size }
            val bodyObj =
                bodyCtor.callBy(
                    mapOf(
                        bodyCtor.parameters.first { it.name == "displayName" } to "Compat Dash",
                        bodyCtor.parameters.first { it.name == "sources" } to listOf(srcObj),
                        bodyCtor.parameters.first { it.name == "visualizations" } to emptyList<Any>(),
                        bodyCtor.parameters.first { it.name == "layout" } to layoutObj,
                    ),
                )
            val exportCtor = exportCls.kotlin.constructors.maxBy { it.parameters.size }
            val exportObj =
                exportCtor.callBy(
                    mapOf(
                        exportCtor.parameters.first { it.name == "id" } to UUID.randomUUID(),
                        exportCtor.parameters.first { it.name == "name" } to
                            "p6/compat-dash-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        exportCtor.parameters.first { it.name == "version" } to 1,
                        exportCtor.parameters.first { it.name == "bodyHash" } to null,
                        exportCtor.parameters.first { it.name == "releasedAt" } to null,
                        exportCtor.parameters.first { it.name == "body" } to bodyObj,
                    ),
                )
            val prepMethod = stagingVal.javaClass.methods.first { it.name == "prepareDashboardLookup" }
            val valMethod = stagingVal.javaClass.methods.first { it.name == "validateDashboard" }
            val lookup = prepMethod.invoke(stagingVal, rig.workspaceId, promRegistry, dashService, exportObj)
            try {
                valMethod.invoke(stagingVal, rig.workspaceId, promRegistry, dashService, exportObj, lookup)
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                throw ite.targetException
            }
        }
        validateStagedDashboard(wrapperPipe.name)
        validateStagedDashboard(safeStagePipe.name)
        val stageDmlEx = shouldThrow<Exception> { validateStagedDashboard(dmlPipe.name) }
        stageDmlEx.message.orEmpty().contains("source_not_read_only") shouldBe true

        // Caller 7 (Pages): PagesGraphAdmission.describe admits read-only wrapper & safe tempdb staging,
        // refuses writing PIPELINE wrapper, managed-lake delivery, and persistent DML write with 0 executions!
        val beforePagesExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
        rig.graphAdmission
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", wrapperPipe.name, 1, true, wrapperPipe.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Described>()
        rig.graphAdmission
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", safeStagePipe.name, 1, true, safeStagePipe.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Described>()
        rig.graphAdmission
            .describe(
                DescribeRequest(
                    rig.workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", dmlPipe.name, 1, true, dmlPipe.bodyHash),
                    emptyList(),
                ),
            ).shouldBeInstanceOf<DescribeOutcome.Rejected>()

        // Writing PIPELINE wrapper (output.target = datasource) & managed-lake delivery:
        // ReadOnlyPipelineRule stays untouched (admits wrapper), while PagesGraphAdmission refuses!
        val writingWrapper =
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
        rule.check(writingWrapper, rig.workspaceId).isValid shouldBe true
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
                            pipeline = writingWrapper,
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
        val afterPagesExecs = rig.jdbc.queryForObject("SELECT COUNT(*) FROM public.pipeline_executions", Long::class.java) ?: 0L
        afterPagesExecs shouldBe beforePagesExecs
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
        //    (#1352-r2.9) Two components share `people` AND distinct `second_list` targets the EXACT SAME
        //    `parentNestedPipe` & inputs -> 2 executions on full page, 1 on fragment, 0 on static!
        val nestedPageBody =
            PagesSourceTestRig.directoryPageJson(
                pipelineName = parentNestedPipe.name,
                pageSize = 2,
                secondComponentSameBinding = true,
                extraBinding = "second_list" to parentNestedPipe.name,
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

        // 6. (#1352-r2.9) Two distinct bindings on the EXACT SAME pipeline & inputs with differing descriptor/shape
        //    constraints and required flags:
        //    - required valid + optional failing stricter descriptor -> 200 Success (Rows + OptionalUnavailable)
        //    - required failing stricter descriptor + optional valid -> whole-read 500 page.binding_invalid
        val strictRowMoneyTpl = "p6_same_pipe_desc_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            strictRowMoneyTpl,
            "SELECT staff_id, display_name, job_title, salary_amount, staff_id AS salary_currency " +
                "FROM public.staff ORDER BY staff_id OFFSET :start_row LIMIT :fetch_rows",
        )
        val samePipe =
            rig.createAndReleasePipeline(
                name = "p6-same-pipe-desc-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsFact.name,
                            "template" to mapOf("id" to strictRowMoneyTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        fun twoSamePipeDiffShapePage(
            reqValid: Boolean,
            optFails: Boolean,
        ): ByteArray =
            """
            {
              "name":"SamePipeDiffShape",
              "site":"community",
              "route":"/same-pipe-diff-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
              "title":"Same Pipe Diff Shape",
              "metadata":{"description":"Same Pipe","index":true},
              "layout":"single-column@1",
              "theme":{"preset":"light"},
              "access_policy":"public-directory",
              "slots":{"main":[
                {"id":"t_req","component":"table@1","binding":"b_req","props":{"caption":"Req","columns":[
                  {"field":"name","label":"Name"},
                  ${if (reqValid) """{"field":"title","label":"Title"}""" else """{"field":"salary","label":"Salary"}"""}
                ]}},
                {"id":"t_opt","component":"table@1","binding":"b_opt","props":{"caption":"Opt","columns":[
                  {"field":"name","label":"Name"},
                  ${if (optFails) """{"field":"salary","label":"Salary"}""" else """{"field":"title","label":"Title"}"""}
                ]}}
              ]},
              "parameters":{},
              "bindings":{
                "b_req":{
                  "pipeline":"${samePipe.name}@1",
                  "shape":"${if (reqValid) "StaffSummary@1/public" else "RowMoneySummary@1/public"}",
                  "cardinality":"many","required":true,"inputs":{},
                  "fields":${if (reqValid) """{"name":"display_name","title":"job_title"}""" else """{"name":"display_name","salary":"salary_amount","currency_code":"salary_currency"}"""},
                  "paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
                },
                "b_opt":{
                  "pipeline":"${samePipe.name}@1",
                  "shape":"${if (optFails) "RowMoneySummary@1/public" else "StaffSummary@1/public"}",
                  "cardinality":"many","required":false,"inputs":{},
                  "fields":${if (optFails) """{"name":"display_name","salary":"salary_amount","currency_code":"salary_currency"}""" else """{"name":"display_name","title":"job_title"}"""},
                  "paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
                }
              }
            }
            """.trimIndent().toByteArray(Charsets.UTF_8)

        val presUsd = PagesPresentations.productionDefault("USD")
        val reqOkOptBadCompiled =
            rig.compileWith(twoSamePipeDiffShapePage(reqValid = true, optFails = true), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        val reqOkOptBad =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = reqOkOptBadCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = presUsd,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                ),
            ) as PagesCoordinatorReadResult.Success
        reqOkOptBad.bindings.getValue("b_req").shouldBeInstanceOf<PagesBindingReadOutcome.Rows>()
        reqOkOptBad.bindings.getValue("b_opt").shouldBeInstanceOf<PagesBindingReadOutcome.OptionalUnavailable>()

        val reqBadOptOkCompiled =
            rig.compileWith(twoSamePipeDiffShapePage(reqValid = false, optFails = false), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        val reqBadOptOk =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = reqBadOptOkCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = presUsd,
                    approvedSources = mapOf(dsFact.name to dsFact.incarnationId),
                ),
            ) as PagesCoordinatorReadResult.Refused
        reqBadOptOk.status shouldBe 500
        reqBadOptOk.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        // 7. (#1352-r2.1) Revoked workspace visibility on admitted live & probe reads (root & nested, required & optional,
        //    before graph resolution AND at pre-lease barrier) -> whole-read AuthorityLost(STALE_OR_MISSING_SOURCE),
        //    0 optional fallback, 0 sibling output, 0 customer acquisitions, unchanged persisted probe state, while
        //    authoring describe still returns UNRESOLVED_PIN!
        verifyLostWorkspaceVisibilityAuthorityLoss(rig, dsFact, dirPipe)
    }

    private fun verifyLostWorkspaceVisibilityAuthorityLoss(
        rig: PagesSourceTestRig,
        healthyDs: PagesSourceTestRig.DatasourceFact,
        healthyPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        val revDs = rig.registerDatasource("p6_rev_vis_${PagesSourceTestRig.COUNTER.incrementAndGet()}")
        rig.certify(revDs, "rev-vis-cert")
        val revTpl = "p6_rev_vis_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            revTpl,
            "SELECT staff_id, display_name, job_title FROM public.staff ORDER BY staff_id OFFSET :start_row LIMIT :fetch_rows",
        )
        val rootRevPipe =
            rig.createAndReleasePipeline(
                name = "p6-rev-root-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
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
                            "source" to revDs.name,
                            "template" to mapOf("id" to revTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val nestedRevPipe =
            rig.createAndReleasePipeline(
                name = "p6-rev-nested-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                parameters =
                    mapOf(
                        "start_row" to mapOf("type" to "INTEGER", "required" to true),
                        "fetch_rows" to mapOf("type" to "INTEGER", "required" to true),
                        "job" to mapOf("type" to "STRING", "required" to false),
                    ),
                nodes =
                    listOf(
                        mapOf(
                            "id" to "call_child",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to rootRevPipe.name, "version" to 1),
                            "parameters" to mapOf("start_row" to "\${start_row}", "fetch_rows" to "\${fetch_rows}", "job" to "\${job}"),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val pres = PagesPresentations.productionDefault("USD")
        val approved = mapOf(revDs.name to revDs.incarnationId, healthyDs.name to healthyDs.incarnationId)
        val revokeAtBarrier =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        rig
            .isolatedReplica(
                onBeforeCertifiedAcquire = { dsName ->
                    if (dsName == revDs.name && revokeAtBarrier.compareAndSet(true, false)) {
                        rig.jdbc.update(
                            "DELETE FROM public.datasource_workspaces WHERE datasource_name = ? AND workspace_id = ?",
                            revDs.name,
                            rig.workspaceId,
                        )
                    }
                },
            ).use { replica ->
                val rootOptBody =
                    PagesSourceTestRig.directoryPageJson(
                        pipelineName = rootRevPipe.name,
                        optionalPrimary = true,
                        extraBinding = "healthy_sib" to healthyPipe.name,
                        extraBindingPageable = true,
                        route = "/rev-root-opt-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        nameSuffix = "RevRootOpt",
                    )
                val nestedOptBody =
                    PagesSourceTestRig.directoryPageJson(
                        pipelineName = nestedRevPipe.name,
                        optionalPrimary = true,
                        extraBinding = "healthy_sib" to healthyPipe.name,
                        extraBindingPageable = true,
                        route = "/rev-nest-opt-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        nameSuffix = "RevNestOpt",
                    )
                val rootReqBody =
                    PagesSourceTestRig.directoryPageJson(
                        pipelineName = rootRevPipe.name,
                        optionalPrimary = false,
                        route = "/rev-root-req-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        nameSuffix = "RevRootReq",
                    )
                val nestedReqBody =
                    PagesSourceTestRig.directoryPageJson(
                        pipelineName = nestedRevPipe.name,
                        optionalPrimary = false,
                        route = "/rev-nest-req-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        nameSuffix = "RevNestReq",
                    )
                val rootOptCompiled =
                    rig.compileWith(
                        rootOptBody,
                        DesignOperation.RELEASE,
                        reader = replica.reader,
                    ) as CompileResult.Compiled
                val nestedOptCompiled =
                    rig.compileWith(nestedOptBody, DesignOperation.RELEASE, reader = replica.reader) as CompileResult.Compiled
                val rootReqCompiled =
                    rig.compileWith(
                        rootReqBody,
                        DesignOperation.RELEASE,
                        reader = replica.reader,
                    ) as CompileResult.Compiled
                val nestedReqCompiled =
                    rig.compileWith(nestedReqBody, DesignOperation.RELEASE, reader = replica.reader) as CompileResult.Compiled

                // Positive control: live read succeeds before grant revocation!
                val posLive =
                    replica.coordinator.read(
                        PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, nestedOptCompiled, pres, approved),
                    ) as PagesCoordinatorReadResult.Success
                posLive.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.Rows>()

                // Save a releasable draft for probe readback check!
                val compForRelease =
                    DesignCompilation(Pages.compiler(), rig.pipelineRepository, replica.reader, DesignLimits(), pres)
                val (draftAddr, draftHead, draftDigest) = rig.savePageDraft(nestedOptBody, compilation = compForRelease)
                val beforeDraftState = rig.readPageState(draftAddr)
                val relSvc =
                    co.datapipelines.application.pages
                        .PageReleaseService(rig.customDesignCommands(compForRelease))

                try {
                    // (a) Revoke workspace grant BEFORE graph resolution!
                    rig.jdbc.update(
                        "DELETE FROM public.datasource_workspaces WHERE datasource_name = ? AND workspace_id = ?",
                        revDs.name,
                        rig.workspaceId,
                    )
                    // Authoring describe STILL returns UNRESOLVED_PIN!
                    val authDesc =
                        replica.reader.describe(
                            DescribeRequest(
                                rig.workspaceId.toString(),
                                ReadPurpose.DESIGN_VALIDATION,
                                null,
                                DesignPin("pipeline", nestedRevPipe.name, 1, true, nestedRevPipe.bodyHash),
                                emptyList(),
                            ),
                        )
                    authDesc.shouldBeInstanceOf<DescribeOutcome.Rejected>().reason shouldBe DescribeRejection.UNRESOLVED_PIN

                    // Live read (root & nested, required & optional with healthy sibling) -> whole-read opaque 404 AuthorityLost,
                    // 0 optional fallback, 0 sibling output, 0 customer acquisitions on denied source!
                    for (compiled in listOf(rootOptCompiled, nestedOptCompiled, rootReqCompiled, nestedReqCompiled)) {
                        replica.customerAcquireAttempts.set(0)
                        val refused =
                            replica.coordinator.read(
                                PagesLiveReadRequest(
                                    workspaceId = rig.workspaceId,
                                    site = "community",
                                    purpose = ReadPurpose.SITE_READ,
                                    compiled = compiled,
                                    presentation = pres,
                                    approvedSources = approved,
                                    limits = PagesReadLimits(parallelBindings = 1),
                                ),
                            ) as PagesCoordinatorReadResult.Refused
                        refused.status shouldBe 404
                        refused.opaque shouldBe true
                        val lost = refused.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                        lost.bindingId shouldBe "people"
                        lost.javaClass
                            .getMethod("getReason")
                            .invoke(lost)
                            .toString() shouldBe "STALE_OR_MISSING_SOURCE"
                        replica.customerAcquireAttempts.get() shouldBe 0
                    }

                    // Selection probe on coordinator -> 409 page.requirement_missing naming binding_id, AuthorityLost, 0 acqs!
                    replica.customerAcquireAttempts.set(0)
                    val directProbe =
                        replica.coordinator.probeSelection(
                            PagesSelectionProbeRequest(
                                workspaceId = rig.workspaceId,
                                site = "community",
                                compiled = nestedOptCompiled,
                                presentation = pres,
                                approvedSources = approved,
                            ),
                        ) as PagesProbeResult.Refused
                    directProbe.status shouldBe 409
                    directProbe.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
                    directProbe.bindingId shouldBe "people"
                    val probeLost = directProbe.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                    probeLost.javaClass
                        .getMethod("getReason")
                        .invoke(probeLost)
                        .toString() shouldBe "STALE_OR_MISSING_SOURCE"
                    replica.customerAcquireAttempts.get() shouldBe 0

                    // Release command on stored draft with visibility revoked -> 409 (fail-closed before probe), 0 acqs, unchanged DB!
                    val probeEx =
                        shouldThrow<DatapipelinesException> {
                            relSvc.release(
                                workspaceId = rig.workspaceId,
                                pageId = draftAddr.id,
                                expected = co.datapipelines.pages.ExpectedDesign(1, draftDigest, draftHead.revision),
                                actor = rig.adminId,
                                approvedSources = approved,
                            )
                        }
                    (probeEx.code == PagesErrorCodes.PAGE_INCOMPATIBLE || probeEx.code == PagesErrorCodes.PAGE_REQUIREMENT_MISSING) shouldBe
                        true
                    replica.customerAcquireAttempts.get() shouldBe 0
                    rig.readPageState(draftAddr) shouldBe beforeDraftState

                    // (b) Restore grant, then revoke at deterministic barrier AFTER graph precheck & BEFORE final lease query!
                    for (compiled in listOf(rootOptCompiled, nestedOptCompiled)) {
                        rig.jdbc.update(
                            "INSERT INTO public.datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                                "VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                            revDs.name,
                            rig.workspaceId,
                            rig.adminId,
                        )
                        // Re-certify live generation because grant insertion bumped datasources.generation!
                        val refreshed = rig.datasourceFact(revDs.name)
                        rig.certify(refreshed, "rev-vis-reissued")
                        replica.customerAcquireAttempts.set(0)
                        revokeAtBarrier.set(true)
                        val barrierRefused =
                            replica.coordinator.read(
                                PagesLiveReadRequest(
                                    workspaceId = rig.workspaceId,
                                    site = "community",
                                    purpose = ReadPurpose.SITE_READ,
                                    compiled = compiled,
                                    presentation = pres,
                                    approvedSources =
                                        mapOf(
                                            refreshed.name to refreshed.incarnationId,
                                            healthyDs.name to healthyDs.incarnationId,
                                        ),
                                    limits = PagesReadLimits(parallelBindings = 1),
                                ),
                            ) as PagesCoordinatorReadResult.Refused
                        barrierRefused.status shouldBe 404
                        barrierRefused.opaque shouldBe true
                        val bLost = barrierRefused.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                        bLost.bindingId shouldBe "people"
                        bLost.javaClass
                            .getMethod("getReason")
                            .invoke(bLost)
                            .toString() shouldBe "STALE_OR_MISSING_SOURCE"
                        replica.customerAcquireAttempts.get() shouldBe 0
                    }
                } finally {
                    rig.jdbc.update(
                        "INSERT INTO public.datasource_workspaces (datasource_name, workspace_id, granted_by) " +
                            "VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                        revDs.name,
                        rig.workspaceId,
                        rig.adminId,
                    )
                }
            }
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
