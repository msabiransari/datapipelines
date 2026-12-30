package co.datapipelines.application.pages

import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRejection
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PermanentReason
import co.datapipelines.pages.PipelineParameter
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.ProjectedRows
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.DeliveryRef
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Parameter
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.RequestBodyDeclaration
import co.datapipelines.pipeline.ScriptContractView
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.node.IntNode
import com.fasterxml.jackson.databind.node.TextNode
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Suppress("LargeClass")
class PagesSourceCoordinatorUnitTest {
    private val workspaceId = UUID.randomUUID()
    private val digest = "a".repeat(64)

    @Test
    @Suppress("LongMethod")
    fun `PagesGraphAdmission refuses writing wrapper, lake delivery, SCRIPT datasource target, required body, and child constant paging`() {
        val pipelinesRepo = mockk<PipelineRepository>(relaxed = true)
        val templatesRepo = mockk<TemplateRepository>(relaxed = true)
        val datasourcesRepo = mockk<DatasourceRepository>(relaxed = true)
        val dryRenderer = mockk<TemplateDryRenderer>(relaxed = true)
        val roRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, maxCompositionDepth = 5)

        val safeChild =
            Pipeline(
                schemaVersion = 1,
                name = "safe-child",
                displayName = "Safe Child",
                description = "Safe",
                settings = PipelineSettings(),
                parameters =
                    mapOf(
                        "offset_p" to Parameter(LogicalType.INTEGER, required = true),
                        "limit_p" to Parameter(LogicalType.INTEGER, required = true),
                    ),
                nodes =
                    listOf(
                        Node(
                            id = "q",
                            type = NodeType.DQL,
                            description = "q",
                            source = "tempdb",
                            template = TemplateRef("sql-t", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )
        val writingWrapper =
            Pipeline(
                schemaVersion = 1,
                name = "writing-wrapper",
                displayName = "Writing Wrapper",
                description = "Bad",
                settings = PipelineSettings(),
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "wrap",
                            type = NodeType.PIPELINE,
                            description = "wrap",
                            source = "",
                            template = TemplateRef("", 0),
                            dependsOn = emptyList(),
                            pipeline = PipelineNodeRef("safe-child", 1),
                            output = NodeOutput.Datasource("target_ds", "t1", WriteMode.APPEND),
                        ),
                    ),
            )
        val lakeChild =
            safeChild.copy(
                name = "lake-child",
                nodes =
                    listOf(
                        Node(
                            id = "l",
                            type = NodeType.DQL,
                            description = "l",
                            source = "tempdb",
                            template = TemplateRef("sql-t", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Caller,
                            delivery = DeliveryRef("managed-lake", "tbl"),
                        ),
                    ),
            )
        val scriptWriteTarget =
            Pipeline(
                schemaVersion = 1,
                name = "script-write",
                displayName = "Script Write",
                description = "Downstream-only bad target",
                settings = PipelineSettings(),
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "s",
                            type = NodeType.SCRIPT,
                            description = "s",
                            source = "",
                            template = TemplateRef("script-t", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Datasource("ds_bad", "tbl", WriteMode.APPEND),
                        ),
                        Node(
                            id = "c",
                            type = NodeType.DQL,
                            description = "c",
                            source = "tempdb",
                            template = TemplateRef("sql-t", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )
        val requiredBodyChild =
            safeChild.copy(
                name = "body-child",
                requestBody = RequestBodyDeclaration(required = true),
            )
        val parentConstantArg =
            Pipeline(
                schemaVersion = 1,
                name = "parent-const",
                displayName = "Parent Const",
                description = "Passes constant to child offset",
                settings = PipelineSettings(),
                parameters =
                    mapOf(
                        "offset_p" to Parameter(LogicalType.INTEGER, required = true),
                        "limit_p" to Parameter(LogicalType.INTEGER, required = true),
                    ),
                nodes =
                    listOf(
                        Node(
                            id = "call",
                            type = NodeType.PIPELINE,
                            description = "call",
                            source = "",
                            template = TemplateRef("", 0),
                            dependsOn = emptyList(),
                            pipeline = PipelineNodeRef("safe-child", 1),
                            parameters = mapOf("offset_p" to IntNode(0), "limit_p" to TextNode("\${limit_p}")),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )

        val nodes =
            mapOf(
                "safe-child" to resolvedNode("safe-child", safeChild),
                "writing-wrapper" to resolvedNode("writing-wrapper", writingWrapper),
                "lake-child" to resolvedNode("lake-child", lakeChild),
                "script-write" to resolvedNode("script-write", scriptWriteTarget),
                "body-child" to resolvedNode("body-child", requiredBodyChild),
                "parent-const" to resolvedNode("parent-const", parentConstantArg),
            )
        every { templatesRepo.lookupVersion(workspaceId, "sql-t", 1) } returns
            TemplateVersion(
                id = "sql-t",
                version = 1,
                type = TemplateType.SQL,
                dialect = Dialect.H2,
                body = "SELECT :offset_p, :limit_p",
                isLibrary = false,
                imports = emptyList(),
                createdAt = Instant.EPOCH,
                createdBy = UUID(0, 0),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = digest,
            )
        every { templatesRepo.lookupVersion(workspaceId, "script-t", 1) } returns
            TemplateVersion(
                id = "script-t",
                version = 1,
                type = TemplateType.JSONATA,
                dialect = null,
                body = "$",
                isLibrary = false,
                imports = emptyList(),
                createdAt = Instant.EPOCH,
                createdBy = UUID(0, 0),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = digest,
            )
        every { dryRenderer.bindReading(workspaceId, TemplateRef("sql-t", 1), "offset_p") } returns BindReading.BINDS
        every { dryRenderer.bindReading(workspaceId, TemplateRef("sql-t", 1), "limit_p") } returns BindReading.BINDS
        every { dryRenderer.lookup(any(), any()) } returns TemplateLookup.Found(Dialect.H2, TemplateType.SQL)

        val admission =
            PagesGraphAdmission(
                pipelines = pipelinesRepo,
                templates = templatesRepo,
                datasources = datasourcesRepo,
                dryRenderer = dryRenderer,
                readOnlyRule = roRule,
                maxCompositionDepth = 5,
                customPipelineLoader = { _, name, _ -> nodes[name] },
            )

        fun req(name: String) =
            DescribeRequest(
                workspaceId = workspaceId.toString(),
                purpose = ReadPurpose.DESIGN_VALIDATION,
                sourceIncarnation = null,
                pipeline = DesignPin("pipeline", name, 1, true, digest),
                transitivePins = emptyList(),
            )

        val ok = admission.describe(req("safe-child")) as DescribeOutcome.Described
        assertEquals(CallerKind.SQL, ok.callerKind)
        assertEquals(setOf("offset_p", "limit_p"), ok.evidence)

        val badWrapper = admission.describe(req("writing-wrapper")) as DescribeOutcome.Rejected
        assertEquals(DescribeRejection.UNRESOLVED_PIN, badWrapper.reason)
        assertTrue(badWrapper.message.contains("READ_ONLY_TARGETS"))

        val badLake = admission.describe(req("lake-child")) as DescribeOutcome.Rejected
        assertTrue(badLake.message.contains("lake delivery"))

        val badScript = admission.describe(req("script-write")) as DescribeOutcome.Rejected
        assertTrue(badScript.message.contains("SCRIPT", ignoreCase = true) && badScript.message.contains("READ_ONLY_TARGETS"))

        val badBody = admission.describe(req("body-child")) as DescribeOutcome.Rejected
        assertTrue(badBody.message.contains("request body"))

        // Parent passes constant 0 for offset_p and ${limit_p} for limit_p: ONLY limit_p is proven consumed!
        val constArg = admission.describe(req("parent-const")) as DescribeOutcome.Described
        assertEquals(setOf("limit_p"), constArg.evidence)

        // Metadata outage returns ProviderUnavailable with zero facts.
        every { templatesRepo.lookupVersion(workspaceId, "sql-t", 1) } throws DataAccessResourceFailureException("db down")
        assertEquals(DescribeOutcome.ProviderUnavailable, admission.describe(req("safe-child")))
    }

    @Test
    @Suppress("LongMethod")
    fun `PagesGraphAdmission validates SCRIPT contracts and malformed outer caller_output_json`() {
        val pipelinesRepo = mockk<PipelineRepository>(relaxed = true)
        val templatesRepo = mockk<TemplateRepository>(relaxed = true)
        val datasourcesRepo = mockk<DatasourceRepository>(relaxed = true)
        val dryRenderer = mockk<TemplateDryRenderer>(relaxed = true)
        val roRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, maxCompositionDepth = 5)

        val scriptCaller =
            Pipeline(
                schemaVersion = 1,
                name = "script-pipe",
                displayName = "Script Pipe",
                description = "Script",
                settings = PipelineSettings(),
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "s",
                            type = NodeType.SCRIPT,
                            description = "s",
                            source = "",
                            template = TemplateRef("sc", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )
        val malformedOuter =
            Pipeline(
                schemaVersion = 1,
                name = "malformed-outer",
                displayName = "Malformed Outer",
                description = "Malformed",
                settings = PipelineSettings(),
                parameters = emptyMap(),
                nodes =
                    listOf(
                        Node(
                            id = "d",
                            type = NodeType.DQL,
                            description = "d",
                            source = "tempdb",
                            template = TemplateRef("sql", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )

        every { templatesRepo.lookupVersion(workspaceId, "sc", 1) } returns
            TemplateVersion(
                id = "sc",
                version = 1,
                type = TemplateType.JSONATA,
                dialect = null,
                isLibrary = false,
                imports = emptyList(),
                body = "$",
                createdAt = Instant.EPOCH,
                createdBy = UUID(0, 0),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = digest,
            )
        every { templatesRepo.lookupVersion(workspaceId, "sql", 1) } returns
            TemplateVersion(
                id = "sql",
                version = 1,
                type = TemplateType.SQL,
                dialect = Dialect.H2,
                isLibrary = false,
                imports = emptyList(),
                body = "SELECT 1",
                createdAt = Instant.EPOCH,
                createdBy = UUID(0, 0),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = digest,
            )
        every { dryRenderer.scriptContract(workspaceId, TemplateRef("sc", 1)) } returns
            ScriptContractView(
                mode = ScriptContractView.Mode.TABLE,
                inputs = emptyMap(),
                output =
                    ScriptContractView.Output.Table(
                        listOf(
                            ScriptContractView.Column("id", LogicalType.INTEGER, nullable = false),
                            ScriptContractView.Column("flag", LogicalType.BOOLEAN, nullable = false),
                            ScriptContractView.Column("raw", LogicalType.BINARY, nullable = false),
                        ),
                    ),
                rejects = false,
            )

        val nodes =
            mapOf(
                // Malformed caller_output_json on SCRIPT must be ignored because SCRIPT uses declared contract.
                "script-pipe" to resolvedNode("script-pipe", scriptCaller, callerOutputJson = "{not-an-array}"),
                "malformed-outer" to resolvedNode("malformed-outer", malformedOuter, callerOutputJson = "{not-an-array}"),
            )
        val admission =
            PagesGraphAdmission(
                pipelines = pipelinesRepo,
                templates = templatesRepo,
                datasources = datasourcesRepo,
                dryRenderer = dryRenderer,
                readOnlyRule = roRule,
                maxCompositionDepth = 5,
                customPipelineLoader = { _, name, _ -> nodes[name] },
            )

        val scriptOut =
            admission.describe(
                DescribeRequest(
                    workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", "script-pipe", 1, true, digest),
                    emptyList(),
                ),
            ) as DescribeOutcome.Described
        assertEquals(CallerKind.SCRIPT, scriptOut.callerKind)
        // BINARY omitted; id (INTEGER, non-null) and flag (BOOLEAN, comparable=false) retained.
        assertEquals(
            listOf(ColumnFact("id", PagesType.INTEGER, false), ColumnFact("flag", PagesType.BOOLEAN, false)),
            scriptOut.columns,
        )

        val badOuter =
            admission.describe(
                DescribeRequest(
                    workspaceId.toString(),
                    ReadPurpose.DESIGN_VALIDATION,
                    null,
                    DesignPin("pipeline", "malformed-outer", 1, true, digest),
                    emptyList(),
                ),
            ) as DescribeOutcome.Rejected
        assertEquals(DescribeRejection.MALFORMED_RECORD, badOuter.reason)
    }

    @Test
    @Suppress("LongMethod")
    fun `PagesReadCoordinator enforces shared admission, deduplication, fragments, SourceCapacityExhausted 429, and A2 probe`() {
        val compiled = compileTwoBindingPage()
        val readCalls = AtomicInteger(0)
        val observedAdmissions = java.util.concurrent.CopyOnWriteArrayList<String>()

        val fakeReader =
            object : SourceReader {
                override fun describe(request: DescribeRequest): DescribeOutcome = error("unused")

                override fun read(request: ReadRequest): ReadOutcome {
                    readCalls.incrementAndGet()
                    PagesActiveReadContext.currentContext()?.let { observedAdmissions += it.admission.admissionId }
                    val schema =
                        listOf(
                            ColumnFact("staff_id", PagesType.INTEGER, false),
                            ColumnFact("display_name", PagesType.STRING, false),
                            ColumnFact("job_title", PagesType.STRING, false),
                        )
                    val row1 =
                        mapOf(
                            "staff_id" to PagesValue.Integral(1),
                            "name" to PagesValue.Text("A"),
                            "title" to PagesValue.Text("Eng"),
                        )
                    val row2 =
                        mapOf(
                            "staff_id" to PagesValue.Integral(2),
                            "name" to PagesValue.Text("B"),
                            "title" to PagesValue.Text("Mgr"),
                        )
                    val rows = if (request.offset == 0L) listOf(row1, row2) else listOf(row2)
                    val iter = rows.iterator()
                    return ReadOutcome.Rows(
                        schema,
                        object : ProjectedRows {
                            override fun next() = if (iter.hasNext()) iter.next() else null

                            override fun close() = Unit
                        },
                    )
                }
            }

        val currentFlag = AtomicBoolean(true)
        val acquireCount = AtomicInteger(0)
        val admission =
            PagesExecutionAdmission { scope ->
                val id = "adm-${acquireCount.incrementAndGet()}"
                PagesAdmissionAcquireResult.Admitted(
                    object : PagesExecutionAdmissionHandle {
                        override val admissionId: String = id
                        override val deadlineNanos: Long = scope.deadlineNanos

                        override fun isCurrent(): Boolean = currentFlag.get()

                        override fun close() = Unit
                    },
                )
            }
        val coordinator = PagesReadCoordinator(fakeReader, admission)
        val presentation = PagesPresentations.productionDefault("USD")

        // 1. Two components sharing `people_a` execute once, while distinct binding `people_b` targeting the
        //    same pipeline/inputs executes independently -> 2 executions total (NOT 1 and NOT 3) (#1352-r2.9).
        val full =
            coordinator.read(
                PagesLiveReadRequest(
                    workspaceId = workspaceId,
                    site = "community",
                    purpose = ReadPurpose.SITE_READ,
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = emptyMap(),
                ),
            ) as PagesCoordinatorReadResult.Success
        assertEquals(2, readCalls.get())
        assertEquals(setOf("people_a", "people_b"), full.bindings.keys)

        // 2. Fragment executes ONLY requested binding.
        readCalls.set(0)
        val frag =
            coordinator.read(
                PagesLiveReadRequest(
                    workspaceId = workspaceId,
                    site = "community",
                    purpose = ReadPurpose.SITE_READ,
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = emptyMap(),
                    fragmentBindingId = "people_b",
                ),
            ) as PagesCoordinatorReadResult.Success
        assertEquals(1, readCalls.get())
        assertEquals(setOf("people_b"), frag.bindings.keys)

        // 2b. Aggregate maxProjectedBytes overflow across 2 distinct same-pipeline bindings that individually fit -> 413!
        val singleRowBytes =
            co.datapipelines.pages.PagesSourceDescriptors.canonicalProjectedRowBytes(
                mapOf("name" to PagesValue.Text("A"), "title" to PagesValue.Text("Eng")),
            ) +
                co.datapipelines.pages.PagesSourceDescriptors.canonicalProjectedRowBytes(
                    mapOf("name" to PagesValue.Text("B"), "title" to PagesValue.Text("Mgr")),
                )
        val aggregateBudget = singleRowBytes + (singleRowBytes / 2)
        val aggReader =
            object : SourceReader {
                override fun describe(request: DescribeRequest): DescribeOutcome = error("unused")

                override fun read(request: ReadRequest): ReadOutcome {
                    val activeCtx = PagesActiveReadContext.currentContext()!!
                    val bId = PagesActiveReadContext.currentBindingId()!!
                    val schema =
                        listOf(
                            ColumnFact("staff_id", PagesType.INTEGER, false),
                            ColumnFact("display_name", PagesType.STRING, false),
                            ColumnFact("job_title", PagesType.STRING, false),
                        )
                    val rows =
                        listOf(
                            mapOf("staff_id" to PagesValue.Integral(1), "name" to PagesValue.Text("A"), "title" to PagesValue.Text("Eng")),
                            mapOf("staff_id" to PagesValue.Integral(2), "name" to PagesValue.Text("B"), "title" to PagesValue.Text("Mgr")),
                        ).iterator()
                    return ReadOutcome.Rows(
                        schema,
                        object : ProjectedRows {
                            override fun next(): Map<String, PagesValue?>? {
                                if (!rows.hasNext()) return null
                                val r = rows.next()
                                val pub = r.filterKeys { it in request.projection }
                                val bytes =
                                    co.datapipelines.pages.PagesSourceDescriptors
                                        .canonicalProjectedRowBytes(pub)
                                if (!activeCtx.chargeProjectedBytes(bytes, bId)) {
                                    throw PagesStreamFailureException(
                                        ReadOutcome.ProjectedBytesExceeded("overflow"),
                                        PagesWholeReadFailure.ProjectedBytesExceeded(bId),
                                    )
                                }
                                return r
                            }

                            override fun close() = Unit
                        },
                    )
                }
            }
        val aggCoord = PagesReadCoordinator(aggReader, admission)
        // Single fragment fits easily within aggregateBudget:
        aggCoord
            .read(
                PagesLiveReadRequest(
                    workspaceId = workspaceId,
                    site = "community",
                    purpose = ReadPurpose.SITE_READ,
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = emptyMap(),
                    fragmentBindingId = "people_a",
                    limits = PagesReadLimits(maxProjectedBytes = aggregateBudget, parallelBindings = 1),
                ),
            ).let { assertTrue(it is PagesCoordinatorReadResult.Success) }
        // Both distinct bindings on the same pipeline together overflow aggregateBudget -> 413 page.limit_exceeded!
        val aggOverflow =
            aggCoord.read(
                PagesLiveReadRequest(
                    workspaceId = workspaceId,
                    site = "community",
                    purpose = ReadPurpose.SITE_READ,
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = emptyMap(),
                    limits = PagesReadLimits(maxProjectedBytes = aggregateBudget, parallelBindings = 1),
                ),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(413, aggOverflow.status)
        assertEquals(PagesErrorCodes.PAGE_LIMIT_EXCEEDED, aggOverflow.code)

        // 3. A2 selection probe acquires ONE admission lifetime and reuses it across all slices and bindings.
        acquireCount.set(0)
        observedAdmissions.clear()
        val probeOk =
            coordinator.probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = workspaceId,
                    site = "community",
                    compiled = compiled,
                    presentation = presentation,
                    approvedSources = emptyMap(),
                ),
            ) as PagesProbeResult.Passed
        assertEquals(1, acquireCount.get())
        assertEquals(4, probeOk.slicesExecuted)
        assertEquals(setOf("adm-1"), observedAdmissions.toSet())

        // 4. ConfirmedFull at acquisition gives 429 page.busy Retry-After: 1 with zero dispatches.
        readCalls.set(0)
        val busyCoord = PagesReadCoordinator(fakeReader, PagesExecutionAdmission { PagesAdmissionAcquireResult.ConfirmedFull })
        val busyProbe =
            busyCoord.probeSelection(
                PagesSelectionProbeRequest(workspaceId, "community", compiled, presentation, emptyMap()),
            ) as PagesProbeResult.Refused
        assertEquals(429, busyProbe.status)
        assertEquals(PagesErrorCodes.PAGE_BUSY, busyProbe.code)
        assertEquals(1, busyProbe.retryAfterSeconds)
        assertEquals(0, readCalls.get())

        // 5. Stock RefusingPagesExecutionAdmission gives 503 page.unavailable with distinct AdmissionRefused reason.
        val refusingCoord = PagesReadCoordinator(fakeReader, RefusingPagesExecutionAdmission)
        val refusedProbe =
            refusingCoord.probeSelection(
                PagesSelectionProbeRequest(workspaceId, "community", compiled, presentation, emptyMap()),
            ) as PagesProbeResult.Refused
        assertEquals(503, refusedProbe.status)
        assertEquals(PagesErrorCodes.PAGE_UNAVAILABLE, refusedProbe.code)
        assertEquals(PagesWholeReadFailure.AdmissionRefused, refusedProbe.wholeReadFailure)
        assertEquals(0, readCalls.get())

        // 6. Post-admission SourceCapacityExhausted records 429 page.busy Retry-After: 1 even on optional binding.
        val capacityReader =
            object : SourceReader {
                override fun describe(request: DescribeRequest): DescribeOutcome = error("unused")

                override fun read(request: ReadRequest): ReadOutcome {
                    PagesActiveReadContext.currentContext()?.recordWholeFailureAndCancel(PagesWholeReadFailure.SourceCapacityExhausted)
                    return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "script exhausted")
                }
            }
        val capCoord = PagesReadCoordinator(capacityReader, admission)
        val capLive =
            capCoord.read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, compiled, presentation, emptyMap()),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(429, capLive.status)
        assertEquals(PagesErrorCodes.PAGE_BUSY, capLive.code)
        assertEquals(1, capLive.retryAfterSeconds)
        assertEquals(PagesWholeReadFailure.SourceCapacityExhausted, capLive.wholeReadFailure)
    }

    @Test
    fun `PagesCertificationLookupService takes zero execution admission, batches pages, and skips register on empty set`() {
        val registry = mockk<DatasourceRegistry>()
        val service = PagesCertificationLookupService(registry)
        val srcA = ExpectedDatasourceIncarnation("ds_a", UUID.randomUUID())
        val srcB = ExpectedDatasourceIncarnation("ds_b", UUID.randomUUID())

        // Empty set skips register completely.
        val emptyRes =
            service.checkPages(
                workspaceId,
                listOf(ScopedPageSources("static-page", emptySet())),
            ) as ScopedPagesCertificationResult.Resolved
        assertTrue(emptyRes.pages.getValue("static-page").eligible)
        verify(exactly = 0) { registry.checkCertifiedSources(any(), any(), any<Long>(), any()) }

        // Batched lookup distinguishes certified sibling vs missing-certification dependent page (sourceCurrent stays true).
        every { registry.checkCertifiedSources(workspaceId, setOf(srcA, srcB), any<Long>(), any()) } returns
            ScopedCertificationBatchResult.Resolved(
                mapOf(
                    srcA to ScopedCertificationStatus.CERTIFICATION_MISSING,
                    srcB to ScopedCertificationStatus.CERTIFIED,
                ),
            )
        val batchRes =
            service.checkPages(
                workspaceId,
                listOf(
                    ScopedPageSources("dependent", setOf(srcA)),
                    ScopedPageSources("sibling", setOf(srcB)),
                ),
            ) as ScopedPagesCertificationResult.Resolved
        val dep = batchRes.pages.getValue("dependent")
        assertTrue(dep.sourceCurrent)
        assertFalse(dep.eligible)
        assertTrue(dep.certificationRequired)
        val sib = batchRes.pages.getValue("sibling")
        assertTrue(sib.sourceCurrent)
        assertTrue(sib.eligible)
        assertFalse(sib.certificationRequired)

        // Register unavailable -> whole-call Unavailable.
        every { registry.checkCertifiedSources(workspaceId, setOf(srcA), any<Long>(), any()) } returns
            ScopedCertificationBatchResult.RegisterUnavailable
        val unavail = service.checkPages(workspaceId, listOf(ScopedPageSources("dependent", setOf(srcA))))
        assertEquals(ScopedPagesCertificationResult.Unavailable, unavail)

        // Expired deadline -> Unavailable without calling registry.
        val expired =
            service.checkPages(
                workspaceId,
                listOf(ScopedPageSources("dependent", setOf(srcA))),
                deadlineNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(10),
            )
        assertEquals(ScopedPagesCertificationResult.Unavailable, expired)
        assertNotNull(emptyRes)
    }

    private fun resolvedNode(
        name: String,
        pipeline: Pipeline,
        callerOutputJson: String? = null,
    ) = ResolvedPipelineNode(
        pipelineId = UUID.randomUUID(),
        name = name,
        version = 1,
        status = PipelineVersionStatus.RELEASED,
        bodyHash = digest,
        writesManagedLake = false,
        callerOutputJson = callerOutputJson,
        pipeline = pipeline,
    )

    @Suppress("LongMethod")
    private fun compileTwoBindingPage(): CompileResult.Compiled {
        val shapeJson =
            """
            {
              "name":"StaffSummary",
              "fields":[
                {"id":"name","label":"Name","type":"STRING","nullable":false},
                {"id":"title","label":"Title","type":"STRING","nullable":false}
              ],
              "projections":{"public":["name","title"],"editor":["name","title"]}
            }
            """.trimIndent().toByteArray()
        val pageJson =
            """
            {
              "name":"TwoBindings",
              "site":"community",
              "route":"/directory",
              "title":"Directory",
              "metadata":{"description":"Staff","index":true},
              "layout":"single-column@1",
              "theme":{"preset":"light","accent":"ocean"},
              "access_policy":"public-directory",
              "slots":{"main":[
                {"id":"t1","component":"table@1","binding":"people_a",
                  "props":{"caption":"A","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}},
                {"id":"l1","component":"list@1","binding":"people_a",
                  "props":{"text_field":"name"}},
                {"id":"t2","component":"table@1","binding":"people_b",
                  "props":{"caption":"B","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}
              ]},
              "parameters":{},
              "bindings":{
                "people_a":{
                  "pipeline":"people/staff@1","shape":"StaffSummary@1/public","cardinality":"many","required":false,
                  "inputs":{},"fields":{"name":"display_name","title":"job_title"},
                  "paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
                },
                "people_b":{
                  "pipeline":"people/staff@1","shape":"StaffSummary@1/public","cardinality":"many","required":false,
                  "inputs":{},"fields":{"name":"display_name","title":"job_title"},
                  "paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}
                }
              }
            }
            """.trimIndent().toByteArray()
        val shapePin = DesignPin("shape", "StaffSummary", 1, true, digest)
        val pipePin = DesignPin("pipeline", "people/staff", 1, true, digest)
        val resolver =
            object : DesignResolver {
                override fun shape(
                    workspaceId: String,
                    reference: ObjectReference,
                ) = ShapeResolution.Resolved(shapePin, shapeJson)

                override fun pipeline(
                    workspaceId: String,
                    reference: ObjectReference,
                ) = PipelineResolution.Resolved(pipePin)
            }
        val reader =
            object : SourceReader {
                override fun describe(request: DescribeRequest) =
                    DescribeOutcome.Described(
                        callerKind = CallerKind.SQL,
                        parameters =
                            listOf(
                                PipelineParameter("start_row", PagesType.INTEGER, false),
                                PipelineParameter("fetch_rows", PagesType.INTEGER, false),
                            ),
                        evidence = setOf("start_row", "fetch_rows"),
                        columns =
                            listOf(
                                ColumnFact("staff_id", PagesType.INTEGER, false),
                                ColumnFact("display_name", PagesType.STRING, false),
                                ColumnFact("job_title", PagesType.STRING, false),
                            ),
                    )

                override fun read(request: ReadRequest) = error("unused")
            }
        val res =
            Pages.compiler().compile(
                pageJson,
                CompileContext(
                    workspaceId = workspaceId.toString(),
                    kind = DesignKind.PAGE,
                    operation = DesignOperation.VALIDATE,
                    origin = BodyOrigin.SUBMITTED,
                    limits = DesignLimits(),
                    resolver = resolver,
                    reader = reader,
                    presentation = PagesPresentations.productionDefault("USD"),
                ),
            )
        assertTrue(res is CompileResult.Compiled)
        return res as CompileResult.Compiled
    }

    @Test
    @Suppress("LongMethod")
    fun `PagesReadCoordinator covers detail, unpaged, stream faults, parallel, fragment, static, and probes`() {
        val permAdm =
            PagesExecutionAdmission { scope ->
                PagesAdmissionAcquireResult.Admitted(
                    object : PagesExecutionAdmissionHandle {
                        override val admissionId = "adm-cov-${UUID.randomUUID()}"
                        override val deadlineNanos = scope.deadlineNanos

                        override fun isCurrent() = true

                        override fun close() = Unit
                    },
                )
            }
        val pres = PagesPresentations.productionDefault("USD")

        // Helper to build single-binding page (detail / unpaged many / paged many / static)
        fun compileSingle(
            cardinality: String = "many",
            required: Boolean = true,
            pageable: Boolean = false,
            staticOnly: Boolean = false,
        ): CompileResult.Compiled {
            val shapeJson =
                """
                {
                  "name":"StaffSummary",
                  "fields":[
                    {"id":"name","label":"Name","type":"STRING","nullable":false},
                    {"id":"title","label":"Title","type":"STRING","nullable":false}
                  ],
                  "projections":{"public":["name","title"],"editor":["name","title"]}
                }
                """.trimIndent().toByteArray()
            val pagingJson =
                if (pageable) ""","paging":{"size":2,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}""" else ""
            val slotsJson =
                if (staticOnly) {
                    """[{"id":"h1","component":"heading@1","props":{"text":"Hello"}}]"""
                } else {
                    """[{"id":"t1","component":"table@1","binding":"people",""" +
                        """"props":{"caption":"A","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]"""
                }
            val bindingsJson =
                if (staticOnly) {
                    "{}"
                } else {
                    """{"people":{"pipeline":"people/staff@1","shape":"StaffSummary@1/public",""" +
                        """"cardinality":"$cardinality","required":$required,"inputs":{},""" +
                        """"fields":{"name":"display_name","title":"job_title"}$pagingJson}}"""
                }
            val pageJson =
                """
                {
                  "name":"CovPage","site":"community","route":"/cov","title":"Cov",
                  "metadata":{"description":"d","index":true},"layout":"single-column@1",
                  "theme":{"preset":"light","accent":"ocean"},"access_policy":"public-directory",
                  "slots":{"main":$slotsJson},"parameters":{},"bindings":$bindingsJson
                }
                """.trimIndent().toByteArray()
            val shapePin = DesignPin("shape", "StaffSummary", 1, true, digest)
            val pipePin = DesignPin("pipeline", "people/staff", 1, true, digest)
            val resolver =
                object : DesignResolver {
                    override fun shape(
                        workspaceId: String,
                        reference: ObjectReference,
                    ) = ShapeResolution.Resolved(shapePin, shapeJson)

                    override fun pipeline(
                        workspaceId: String,
                        reference: ObjectReference,
                    ) = PipelineResolution.Resolved(pipePin)
                }
            val descReader =
                object : SourceReader {
                    override fun describe(request: DescribeRequest) =
                        DescribeOutcome.Described(
                            callerKind = CallerKind.SQL,
                            parameters =
                                listOf(
                                    PipelineParameter("start_row", PagesType.INTEGER, false),
                                    PipelineParameter("fetch_rows", PagesType.INTEGER, false),
                                ),
                            evidence = setOf("start_row", "fetch_rows"),
                            columns =
                                listOf(
                                    ColumnFact("staff_id", PagesType.INTEGER, false),
                                    ColumnFact("display_name", PagesType.STRING, false),
                                    ColumnFact("job_title", PagesType.STRING, false),
                                ),
                        )

                    override fun read(request: ReadRequest) = error("unused")
                }
            return Pages.compiler().compile(
                pageJson,
                CompileContext(
                    workspaceId = workspaceId.toString(),
                    kind = DesignKind.PAGE,
                    operation = DesignOperation.VALIDATE,
                    origin = BodyOrigin.SUBMITTED,
                    limits = DesignLimits(),
                    resolver = resolver,
                    reader = descReader,
                    presentation = pres,
                ),
            ) as CompileResult.Compiled
        }

        fun rowsReader(
            rowsList: List<Map<String, PagesValue?>>,
            throwOnRow: PagesStreamFailureException? = null,
            outcomeOverride: ReadOutcome? = null,
        ): SourceReader =
            object : SourceReader {
                override fun describe(request: DescribeRequest) = error("unused")

                override fun read(request: ReadRequest): ReadOutcome {
                    if (outcomeOverride != null) return outcomeOverride
                    val it = rowsList.iterator()
                    return ReadOutcome.Rows(
                        schema =
                            listOf(
                                ColumnFact("staff_id", PagesType.INTEGER, false),
                                ColumnFact("display_name", PagesType.STRING, false),
                                ColumnFact("job_title", PagesType.STRING, false),
                            ),
                        rows =
                            object : ProjectedRows {
                                override fun next(): Map<String, PagesValue?>? {
                                    if (throwOnRow != null) throw throwOnRow
                                    return if (it.hasNext()) it.next() else null
                                }

                                override fun close() = Unit
                            },
                    )
                }
            }

        val r1 =
            mapOf<String, PagesValue?>(
                "name" to PagesValue.Text("Alice"),
                "title" to PagesValue.Text("Eng"),
                "staff_id" to PagesValue.Integral(1L),
            )
        val r2 =
            mapOf<String, PagesValue?>(
                "name" to PagesValue.Text("Bob"),
                "title" to PagesValue.Text("Mgr"),
                "staff_id" to PagesValue.Integral(2L),
            )
        val r3 =
            mapOf<String, PagesValue?>(
                "name" to PagesValue.Text("Cara"),
                "title" to PagesValue.Text("Lead"),
                "staff_id" to PagesValue.Integral(3L),
            )

        // 1. Static page -> 0 executions, empty bindings
        val staticCompiled = compileSingle(staticOnly = true)
        val staticRes =
            PagesReadCoordinator(rowsReader(emptyList()), RefusingPagesExecutionAdmission).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, staticCompiled, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Success
        assertTrue(staticRes.bindings.isEmpty())

        // 2. Detail (cardinality = one): 0 rows -> 404 req / OptionalUnavailable opt; 1 -> ok; 2 -> 500 req / opt
        val detailReq = compileSingle(cardinality = "one", required = true)
        val detailOpt = compileSingle(cardinality = "one", required = false)
        val d0Req =
            PagesReadCoordinator(rowsReader(emptyList()), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, detailReq, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(404, d0Req.status)
        val d0Opt =
            PagesReadCoordinator(rowsReader(emptyList()), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, detailOpt, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Success
        assertTrue(
            d0Opt.bindings.getValue("people") is PagesBindingReadOutcome.MissingDetail ||
                d0Opt.bindings.getValue("people") is PagesBindingReadOutcome.OptionalUnavailable,
        )
        val d1 =
            PagesReadCoordinator(rowsReader(listOf(r1)), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, detailReq, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Success
        assertEquals(1, (d1.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.size)
        val d2Req =
            PagesReadCoordinator(rowsReader(listOf(r1, r2)), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, detailReq, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(500, d2Req.status)
        val d2Opt =
            PagesReadCoordinator(rowsReader(listOf(r1, r2)), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, detailOpt, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Success
        assertTrue(d2Opt.bindings.getValue("people") is PagesBindingReadOutcome.OptionalUnavailable)

        // 3. Unpaged many maxRows exact vs maxRows+1 overflow; paged many lookahead hasNextPage=true
        val unpagedReq = compileSingle(cardinality = "many", required = true, pageable = false)
        val ok2 =
            PagesReadCoordinator(rowsReader(listOf(r1, r2)), permAdm).read(
                PagesLiveReadRequest(
                    workspaceId,
                    "community",
                    ReadPurpose.SITE_READ,
                    unpagedReq,
                    pres,
                    emptyMap(),
                    limits = PagesReadLimits(maxRows = 2),
                ),
            ) as PagesCoordinatorReadResult.Success
        assertEquals(2, (ok2.bindings.getValue("people") as PagesBindingReadOutcome.Rows).rows.size)
        val over2 =
            PagesReadCoordinator(rowsReader(listOf(r1, r2, r3)), permAdm).read(
                PagesLiveReadRequest(
                    workspaceId,
                    "community",
                    ReadPurpose.SITE_READ,
                    unpagedReq,
                    pres,
                    emptyMap(),
                    limits = PagesReadLimits(maxRows = 2),
                ),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(500, over2.status)

        val pagedReq = compileSingle(cardinality = "many", required = true, pageable = true)
        val hasMoreRes =
            PagesReadCoordinator(rowsReader(listOf(r1, r2, r3)), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, pagedReq, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Success
        assertTrue((hasMoreRes.bindings.getValue("people") as PagesBindingReadOutcome.Rows).hasNextPage)

        // 4. All ReadOutcome & mid-stream PagesStreamFailureException mappings on live read
        val outcomes =
            listOf(
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "tmp") to 503,
                ReadOutcome.Temporary(TemporaryReason.AUTHORITY_UNAVAILABLE, "unr") to 503,
                ReadOutcome.Permanent(PermanentReason.BINDING_DEFECT, "def") to 500,
                ReadOutcome.Permanent(PermanentReason.AUTHORITY_LOST, "lost") to 404,
                ReadOutcome.ProjectedBytesExceeded("proj") to 413,
            )
        for ((outcome, expectedStatus) in outcomes) {
            val res =
                PagesReadCoordinator(rowsReader(emptyList(), outcomeOverride = outcome), permAdm).read(
                    PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, unpagedReq, pres, emptyMap()),
                ) as PagesCoordinatorReadResult.Refused
            assertEquals(expectedStatus, res.status, "Mismatch for $outcome")
        }

        val streamWholeFailures =
            listOf(
                PagesWholeReadFailure.SourceCapacityExhausted to 429,
                PagesWholeReadFailure.AdmissionRefused to 503,
                PagesWholeReadFailure.DeadlineExpired to 503,
                PagesWholeReadFailure.AuthorityLost("people", AuthorityLossReason.CERTIFICATION_MISSING) to 404,
                PagesWholeReadFailure.AuthorityUnavailable("people") to 503,
                PagesWholeReadFailure.ProjectedBytesExceeded("people") to 413,
                PagesWholeReadFailure.PresentationFault("people", UUID.randomUUID()) to 500,
            )
        for ((wf, expectedStatus) in streamWholeFailures) {
            val ex = PagesStreamFailureException(ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "x"), wf)
            val res =
                PagesReadCoordinator(rowsReader(emptyList(), throwOnRow = ex), permAdm).read(
                    PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, unpagedReq, pres, emptyMap()),
                ) as PagesCoordinatorReadResult.Refused
            assertEquals(expectedStatus, res.status, "Mismatch for $wf")
        }

        // 5. Admission ConfirmedFull -> 429 & Refused -> 503
        val fullLive =
            PagesReadCoordinator(rowsReader(emptyList()), PagesExecutionAdmission { PagesAdmissionAcquireResult.ConfirmedFull }).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, unpagedReq, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(429, fullLive.status)
        assertEquals(1, fullLive.retryAfterSeconds)

        val refLive =
            PagesReadCoordinator(rowsReader(emptyList()), RefusingPagesExecutionAdmission).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, unpagedReq, pres, emptyMap()),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(503, refLive.status)

        // 6. Parallel execution (`parallelBindings = 2`) & fragment binding selector on two-binding page
        val twoCompiled = compileTwoBindingPage()
        val parRes =
            PagesReadCoordinator(rowsReader(listOf(r1)), permAdm).read(
                PagesLiveReadRequest(
                    workspaceId,
                    "community",
                    ReadPurpose.SITE_READ,
                    twoCompiled,
                    pres,
                    emptyMap(),
                    limits = PagesReadLimits(parallelBindings = 2),
                ),
            ) as PagesCoordinatorReadResult.Success
        assertEquals(2, parRes.bindings.size)

        val fragRes =
            PagesReadCoordinator(rowsReader(listOf(r1)), permAdm).read(
                PagesLiveReadRequest(
                    workspaceId,
                    "community",
                    ReadPurpose.SITE_READ,
                    twoCompiled,
                    pres,
                    emptyMap(),
                    fragmentBindingId = "people_a",
                ),
            ) as PagesCoordinatorReadResult.Success
        assertEquals(setOf("people_a"), fragRes.bindings.keys)

        // 7. Presentation fault -> 500 with correlationId
        val faultyPres = mockk<PagesPresentation>(relaxed = true)
        every { faultyPres.validateField(any(), any()) } answers { pres.validateField(firstArg(), secondArg()) }
        every { faultyPres.format(any(), any(), any()) } throws IllegalStateException("presentation boom")
        val faultLive =
            PagesReadCoordinator(rowsReader(listOf(r1)), permAdm).read(
                PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, unpagedReq, faultyPres, emptyMap()),
            ) as PagesCoordinatorReadResult.Refused
        assertEquals(500, faultLive.status)
        assertTrue(faultLive.wholeReadFailure is PagesWholeReadFailure.PresentationFault)

        // 8. probeSelection: beforeWriteCommit hook, mid-slice failures, ConfirmedFull 429, Refused 503, stream whole failures
        val commitCalled = AtomicBoolean(false)
        val probeOk =
            PagesReadCoordinator(
                object : SourceReader {
                    override fun describe(request: DescribeRequest) = error("unused")

                    override fun read(request: ReadRequest): ReadOutcome {
                        val slice = listOf(r1, r2).drop(request.offset.toInt()).take(request.rowBound).iterator()
                        return ReadOutcome.Rows(
                            schema =
                                listOf(
                                    ColumnFact("staff_id", PagesType.INTEGER, false),
                                    ColumnFact("display_name", PagesType.STRING, false),
                                    ColumnFact("job_title", PagesType.STRING, false),
                                ),
                            rows =
                                object : ProjectedRows {
                                    override fun next(): Map<String, PagesValue?>? = if (slice.hasNext()) slice.next() else null

                                    override fun close() = Unit
                                },
                        )
                    }
                },
                permAdm,
            ).probeSelection(
                PagesSelectionProbeRequest(
                    workspaceId = workspaceId,
                    site = "community",
                    compiled = pagedReq,
                    presentation = pres,
                    approvedSources = emptyMap(),
                    beforeWriteCommit = { commitCalled.set(true) },
                ),
            ) as PagesProbeResult.Passed
        assertTrue(commitCalled.get())
        assertEquals(2, probeOk.slicesExecuted)

        val probeFull =
            PagesReadCoordinator(
                rowsReader(emptyList()),
                PagesExecutionAdmission { PagesAdmissionAcquireResult.ConfirmedFull },
            ).probeSelection(
                PagesSelectionProbeRequest(workspaceId, "community", pagedReq, pres, emptyMap()),
            ) as PagesProbeResult.Refused
        assertEquals(429, probeFull.status)
        assertEquals(1, probeFull.retryAfterSeconds)

        val probeRefused =
            PagesReadCoordinator(rowsReader(emptyList()), RefusingPagesExecutionAdmission).probeSelection(
                PagesSelectionProbeRequest(workspaceId, "community", pagedReq, pres, emptyMap()),
            ) as PagesProbeResult.Refused
        assertEquals(503, probeRefused.status)

        val probeStatic =
            PagesReadCoordinator(rowsReader(emptyList()), RefusingPagesExecutionAdmission).probeSelection(
                PagesSelectionProbeRequest(workspaceId, "community", staticCompiled, pres, emptyMap()),
            ) as PagesProbeResult.Passed
        assertEquals(0, probeStatic.slicesExecuted)

        for ((wf, expectedStatus) in listOf(
            PagesWholeReadFailure.SourceCapacityExhausted to 429,
            PagesWholeReadFailure.AuthorityLost("people", AuthorityLossReason.CERTIFICATION_MISSING) to 409,
            PagesWholeReadFailure.AuthorityUnavailable("people") to 503,
            PagesWholeReadFailure.ProjectedBytesExceeded("people") to 413,
            PagesWholeReadFailure.DeadlineExpired to 503,
            PagesWholeReadFailure.PresentationFault("people", UUID.randomUUID()) to 500,
        )) {
            val ex = PagesStreamFailureException(ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "x"), wf)
            val pr =
                PagesReadCoordinator(rowsReader(emptyList(), throwOnRow = ex), permAdm).probeSelection(
                    PagesSelectionProbeRequest(workspaceId, "community", pagedReq, pres, emptyMap()),
                ) as PagesProbeResult.Refused
            assertEquals(expectedStatus, pr.status, "Probe mismatch for $wf")
        }
    }
}
