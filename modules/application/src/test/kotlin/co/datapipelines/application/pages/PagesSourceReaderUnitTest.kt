package co.datapipelines.application.pages

import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.DatasourceGraphFacts
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultBytes
import co.datapipelines.executor.UnrecordedExecuteRequest
import co.datapipelines.executor.UnrecordedExecutionException
import co.datapipelines.executor.UnrecordedExecutionResult
import co.datapipelines.executor.UnrecordedSubPipelineRunner
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRejection
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PermanentReason
import co.datapipelines.pages.PipelineParameter
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.ReadCancellation
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.pipeline.BindReading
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
import co.datapipelines.pipeline.ScriptContractView
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.capturedTemplates
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.node.BooleanNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.DoubleNode
import com.fasterxml.jackson.databind.node.LongNode
import com.fasterxml.jackson.databind.node.NullNode
import com.fasterxml.jackson.databind.node.TextNode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Direct `:modules:application` unit tests for [PagesSourceReader], [PagesExecutionAdmission],
 * [PagesReadContext], [PagesCertificationLookupService], [DesignCompilation], and [PagesGraphAdmission]
 * branches (#1352-r2.11).
 */
@Suppress("LargeClass", "LongMethod", "TooManyFunctions")
class PagesSourceReaderUnitTest {
    private val workspaceId = UUID.randomUUID()
    private val pipelineId = UUID.randomUUID()
    private val dsIncarnation = UUID.randomUUID()
    private val bodyHash = "b".repeat(64)

    private fun permissiveAdmission(
        isCurrentFn: () -> Boolean = { true },
        closedCount: AtomicInteger = AtomicInteger(0),
    ): PagesExecutionAdmission =
        PagesExecutionAdmission { scope ->
            PagesAdmissionAcquireResult.Admitted(
                object : PagesExecutionAdmissionHandle {
                    override val admissionId: String = "adm-${UUID.randomUUID()}"
                    override val deadlineNanos: Long = scope.deadlineNanos

                    override fun isCurrent(): Boolean = isCurrentFn()

                    override fun close() {
                        closedCount.incrementAndGet()
                    }
                },
            )
        }

    private fun sampleGraph(dsName: String = "staff_ro"): AdmittedPagesGraph {
        val pipe =
            Pipeline(
                schemaVersion = 1,
                name = "people/staff",
                displayName = "Staff",
                description = "Staff",
                settings = PipelineSettings(),
                parameters = mapOf("start_row" to Parameter(LogicalType.INTEGER, required = false)),
                nodes =
                    listOf(
                        Node(
                            id = "q",
                            type = NodeType.DQL,
                            description = "q",
                            source = dsName,
                            template = TemplateRef("staff_q", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )
        val node =
            ResolvedPipelineNode(
                pipelineId = pipelineId,
                name = "people/staff",
                version = 1,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = bodyHash,
                writesManagedLake = false,
                callerOutputJson = null,
                pipeline = pipe,
            )
        val facts =
            mockk<DatasourceGraphFacts> {
                every { name } returns dsName
                every { displayName } returns dsName
                every { dialect } returns Dialect.POSTGRES
                every { isReadonly } returns true
                every { incarnationId } returns dsIncarnation
                every { generation } returns 1L
            }
        return AdmittedPagesGraph(
            rootPipelineId = pipelineId,
            rootVersion = 1,
            rootBodyHash = bodyHash,
            rootPipeline = pipe,
            callerKind = CallerKind.SQL,
            parameters = listOf(PipelineParameter("start_row", PagesType.INTEGER, false)),
            pagingEvidence = setOf("start_row"),
            columns = null,
            pipelinesByRef = mapOf(PipelineNodeRef("people/staff", 1) to node),
            templatesByRef = emptyMap(),
            persistentSources = mapOf(dsName to facts),
            templateSnapshot = capturedTemplates(workspaceId, emptyMap()),
        )
    }

    private fun baseReadRequest(
        deadlineNanos: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
        purpose: ReadPurpose = ReadPurpose.SITE_READ,
        cancelled: () -> Boolean = { false },
        sourceByteBudget: Long = 1024L * 1024L,
        projectedByteBudget: Long = 1024L * 1024L,
        approvedSources: List<String> = listOf("staff_ro=$dsIncarnation", "malformed", "bad=not-a-uuid"),
        binds: Map<String, PagesValue?> = emptyMap(),
        projection: Map<String, String> = mapOf("name" to "display_name", "flag" to "is_active"),
        order: List<String> = listOf("staff_id"),
        pins: List<DesignPin> = listOf(DesignPin("pipeline", "people/staff", 1, true, bodyHash)),
        workspace: String = workspaceId.toString(),
    ): ReadRequest =
        ReadRequest(
            workspaceId = workspace,
            purpose = purpose,
            pins = pins,
            binds = binds,
            projection = projection,
            order = order,
            offset = 0L,
            rowBound = 10,
            sourceByteBudget = sourceByteBudget,
            projectedByteBudget = projectedByteBudget,
            deadlineNanos = deadlineNanos,
            approvedSources = approvedSources,
            cancellation = ReadCancellation { cancelled() },
        )

    @Test
    fun `PagesSourceReader streams all LogicalTypes, encodes all binds, enforces exact-fit vs overflow source and projected bytes`() {
        val graph = sampleGraph()
        val ga = mockk<PagesGraphAdmission>()
        every { ga.resolveForRead(workspaceId, any(), any()) } returns GraphAdmissionResult.Admitted(graph)
        every { ga.checkPipelinePagesRules(any()) } returns null
        every { ga.describe(any()) } returns DescribeOutcome.ProviderUnavailable

        val fullSchema =
            listOf(
                ColumnSchema("staff_id", LogicalType.INTEGER, nullable = false),
                ColumnSchema("display_name", LogicalType.STRING, nullable = false),
                ColumnSchema("is_active", LogicalType.BOOLEAN, nullable = false),
                ColumnSchema("big_i", LogicalType.BIGINTEGER, nullable = true),
                ColumnSchema("exact_d", LogicalType.DECIMAL, precision = 10, scale = 2, nullable = true),
                ColumnSchema("approx_d", LogicalType.DECIMAL, precision = 15, scale = null, nullable = true),
                ColumnSchema("big_d", LogicalType.BIGDECIMAL, nullable = true),
                ColumnSchema("dt", LogicalType.DATE, nullable = true),
                ColumnSchema("tm", LogicalType.TIME, nullable = true),
                ColumnSchema("ts", LogicalType.TIMESTAMP, nullable = true),
                ColumnSchema("bin", LogicalType.BINARY, nullable = true),
                ColumnSchema("nul", LogicalType.NULL, nullable = true),
            )
        val row1 =
            listOf<Any?>(
                1L,
                "Alice",
                true,
                BigInteger.valueOf(999999999999L),
                BigDecimal("12.34"),
                1.5,
                BigDecimal("99.999"),
                LocalDate.of(2026, 1, 2),
                LocalTime.of(9, 30, 0),
                Instant.parse("2026-01-02T09:30:00Z"),
                byteArrayOf(1, 2),
                null,
            )
        val row2 =
            listOf<Any?>(
                2L,
                "Bob",
                false,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
            )

        val capturedReq = slot<UnrecordedExecuteRequest>()
        val executor = mockk<PipelineExecutor>()
        coEvery { executor.executeUnrecorded(capture(capturedReq)) } coAnswers {
            val req = capturedReq.captured
            // Verify pinned hash and pipelineAdmission callbacks directly!
            req.requirePinnedBodyHash?.invoke(pipelineId, 1, bodyHash)
            assertThrows(UnrecordedExecutionException.BindingDefect::class.java) {
                req.requirePinnedBodyHash?.invoke(pipelineId, 1, "wrong-hash")
            }
            assertThrows(UnrecordedExecutionException.BindingDefect::class.java) {
                req.requirePinnedBodyHash?.invoke(UUID.randomUUID(), 1, bodyHash)
            }
            req.pipelineAdmission?.invoke(graph.rootPipeline, pipelineId, 1)
            req.directSink.accept(fullSchema, sequenceOf(row1, row2))
            UnrecordedExecutionResult(1L, 2L)
        }

        val started = AtomicInteger(0)
        val closed = AtomicInteger(0)
        val baseReader =
            PagesSourceReader(
                graphAdmission = ga,
                executorFactory = { executor },
                subPipelineRunner = UnrecordedSubPipelineRunner { _, _ -> error("unused") },
                admission = RefusingPagesExecutionAdmission,
            )
        assertEquals(DescribeOutcome.ProviderUnavailable, baseReader.describe(mockk(relaxed = true)))
        val reader =
            baseReader.withAdmission(
                admission = permissiveAdmission(closedCount = closed),
                onExecutionStarted = { started.incrementAndGet() },
            )

        // Check encodeBinds across all PagesValue subtypes
        val binds =
            mapOf(
                "n" to null,
                "b" to PagesValue.Bool(true),
                "i" to PagesValue.Integral(42L),
                "a" to PagesValue.Approximate(3.5),
                "e" to PagesValue.Exact(BigDecimal("10.25")),
                "t" to PagesValue.Text("hi"),
            )
        val encoded = reader.encodeBinds(binds)
        assertEquals(NullNode.instance, encoded["n"])
        assertEquals(BooleanNode.TRUE, encoded["b"])
        assertEquals(LongNode.valueOf(42L), encoded["i"])
        assertEquals(DoubleNode.valueOf(3.5), encoded["a"])
        assertEquals(DecimalNode.valueOf(BigDecimal("10.25")), encoded["e"])
        assertEquals(TextNode.valueOf("hi"), encoded["t"])

        // Stream all types with extra order column & projection
        val projection =
            linkedMapOf(
                "name" to "display_name",
                "flag" to "is_active",
                "bi" to "big_i",
                "ex" to "exact_d",
                "ap" to "approx_d",
                "bd" to "big_d",
                "dt" to "dt",
                "tm" to "tm",
                "ts" to "ts",
                "bin" to "bin",
                "nul" to "nul",
                "missing" to "no_such_col",
            )
        val out =
            reader.read(
                baseReadRequest(
                    purpose = ReadPurpose.PREVIEW,
                    binds = binds,
                    projection = projection,
                    order = listOf("staff_id", "missing_order"),
                ),
            ) as ReadOutcome.Rows
        assertEquals(1, started.get())
        assertTrue(out.schema.any { it.name == "display_name" && it.type == PagesType.STRING })
        val first = out.rows.next()!!
        assertEquals(PagesValue.Text("Alice"), first["name"])
        assertEquals(PagesValue.Bool(true), first["flag"])
        assertEquals(PagesValue.Text("999999999999"), first["bi"])
        assertEquals(PagesValue.Exact(BigDecimal("12.34")), first["ex"])
        assertEquals(PagesValue.Approximate(1.5), first["ap"])
        assertEquals(PagesValue.Text("99.999"), first["bd"])
        assertEquals(PagesValue.Integral(1L), first["staff_id"])
        assertNull(first["bin"])
        assertNull(first["nul"])
        assertNull(first["missing"])
        val second = out.rows.next()!!
        assertEquals(PagesValue.Text("Bob"), second["name"])
        assertNull(out.rows.next())
        assertNull(out.rows.next()) // idempotent after finished
        out.rows.close()
        out.rows.close() // idempotent close
        assertEquals(1, closed.get())

        // Exact-fit maxSourceBytes at cursor end succeeds (1 row), exact-fit with row 2 remaining fails!
        val tinySchema = listOf(ColumnSchema("display_name", LogicalType.STRING, nullable = false))
        val tinyRow = listOf<Any?>("Alice")
        val exactBytes = ResultBytes.rowBytes(tinyRow, tinySchema)

        coEvery { executor.executeUnrecorded(any()) } coAnswers {
            firstArg<UnrecordedExecuteRequest>().directSink.accept(tinySchema, sequenceOf(tinyRow))
            UnrecordedExecutionResult(1L, 1L)
        }
        val exactFit =
            reader.read(
                baseReadRequest(
                    sourceByteBudget = exactBytes,
                    projection = mapOf("name" to "display_name"),
                    order = emptyList(),
                ),
            ) as ReadOutcome.Rows
        assertEquals(PagesValue.Text("Alice"), exactFit.rows.next()!!["name"])
        assertNull(exactFit.rows.next())
        exactFit.rows.close()

        coEvery { executor.executeUnrecorded(any()) } coAnswers {
            firstArg<UnrecordedExecuteRequest>().directSink.accept(tinySchema, sequenceOf(tinyRow, listOf("Bob")))
            UnrecordedExecutionResult(1L, 2L)
        }
        val exactFitPlusRow =
            reader.read(
                baseReadRequest(
                    sourceByteBudget = exactBytes,
                    projection = mapOf("name" to "display_name"),
                    order = emptyList(),
                ),
            ) as ReadOutcome.Rows
        val srcOverflow = assertThrows(PagesStreamFailureException::class.java) { exactFitPlusRow.rows.next() }
        assertTrue(srcOverflow.outcome is ReadOutcome.Permanent)
        exactFitPlusRow.rows.close()

        // Single-row > maxSourceBytes fails
        val oneByteTooSmall =
            reader.read(
                baseReadRequest(
                    sourceByteBudget = exactBytes - 1,
                    projection = mapOf("name" to "display_name"),
                    order = emptyList(),
                ),
            ) as ReadOutcome.Rows
        assertThrows(PagesStreamFailureException::class.java) { oneByteTooSmall.rows.next() }
        oneByteTooSmall.rows.close()

        // Projected byte overflow standalone AND under activeCtx
        val projOverflowStandalone =
            reader.read(
                baseReadRequest(
                    projectedByteBudget = 1L,
                    projection = mapOf("name" to "display_name"),
                    order = emptyList(),
                ),
            ) as ReadOutcome.Rows
        val projEx1 = assertThrows(PagesStreamFailureException::class.java) { projOverflowStandalone.rows.next() }
        assertTrue(projEx1.outcome is ReadOutcome.ProjectedBytesExceeded)
        assertTrue(projEx1.wholeReadFailure is PagesWholeReadFailure.ProjectedBytesExceeded)
        projOverflowStandalone.rows.close()

        val handle =
            (
                permissiveAdmission().acquire(
                    PagesAdmissionScope(
                        workspaceId,
                        "s",
                        PagesAdmissionPurpose.PROBE,
                        System.nanoTime() + 5_000_000_000L,
                    ),
                ) as PagesAdmissionAcquireResult.Admitted
            ).handle
        val ctx =
            PagesReadContext(
                workspaceId,
                "s",
                ReadPurpose.PROBE,
                handle,
                maxProjectedBytes = 1L,
                approvedSources =
                    mapOf("staff_ro" to dsIncarnation),
            )
        PagesActiveReadContext.withContext(ctx, "b1") {
            PagesActiveReadContext.setBindingId("b2")
            assertEquals("b2", PagesActiveReadContext.currentBindingId())
            val rows =
                reader.read(
                    baseReadRequest(
                        purpose = ReadPurpose.PROBE,
                        projection = mapOf("name" to "display_name"),
                        order = emptyList(),
                    ),
                ) as ReadOutcome.Rows
            val projEx2 = assertThrows(PagesStreamFailureException::class.java) { rows.rows.next() }
            assertTrue(projEx2.outcome is ReadOutcome.ProjectedBytesExceeded)
            assertEquals(PagesWholeReadFailure.ProjectedBytesExceeded("b2"), ctx.currentWholeFailure())
            rows.rows.close()
        }
    }

    @Test
    fun `PagesSourceReader handles pre-start refusals, resolveForRead, cancellation, deadline, and mapFailure`() {
        val graph = sampleGraph()
        val ga = mockk<PagesGraphAdmission>()
        every { ga.resolveForRead(workspaceId, any(), any()) } returns GraphAdmissionResult.Admitted(graph)
        every { ga.checkPipelinePagesRules(any()) } returns null
        val executor = mockk<PipelineExecutor>()

        val now = AtomicLong(1_000_000_000L)
        val reader =
            PagesSourceReader(
                graphAdmission = ga,
                executorFactory = { executor },
                subPipelineRunner = UnrecordedSubPipelineRunner { _, _ -> error("unused") },
                admission = permissiveAdmission(),
                nanoClock = { now.get() },
            )

        // 1. Pre-start expired deadline
        val exp = reader.read(baseReadRequest(deadlineNanos = now.get() - 1)) as ReadOutcome.Temporary
        assertEquals(TemporaryReason.BINDING_LOCAL, exp.reason)

        // 2. Pre-start cancelled
        val canc = reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L, cancelled = { true })) as ReadOutcome.Temporary
        assertEquals(TemporaryReason.BINDING_LOCAL, canc.reason)

        // 3. Standalone admission refused / ConfirmedFull
        val refusing = reader.withAdmission(admission = RefusingPagesExecutionAdmission)
        assertEquals(
            TemporaryReason.AUTHORITY_UNAVAILABLE,
            (refusing.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Temporary).reason,
        )
        val fullReader = reader.withAdmission(admission = PagesExecutionAdmission { PagesAdmissionAcquireResult.ConfirmedFull })
        assertEquals(
            TemporaryReason.AUTHORITY_UNAVAILABLE,
            (fullReader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Temporary).reason,
        )

        // 4. Active context with lost admission
        val lostHandle =
            object : PagesExecutionAdmissionHandle {
                override val admissionId = "lost"
                override val deadlineNanos = now.get() + 5_000_000_000L

                override fun isCurrent() = false

                override fun close() = Unit
            }
        val lostCtx =
            PagesReadContext(workspaceId, "s", ReadPurpose.SITE_READ, lostHandle, maxProjectedBytes = 1000L, nanoClock = { now.get() })
        assertFalse(lostCtx.isAdmitted())
        assertTrue(lostCtx.toString().contains("PagesReadContext"))
        PagesActiveReadContext.withContext(lostCtx, "b") {
            val out = reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Temporary
            assertEquals(TemporaryReason.AUTHORITY_UNAVAILABLE, out.reason)
            assertEquals(PagesWholeReadFailure.AdmissionRefused, lostCtx.currentWholeFailure())
        }

        // 5. Invalid workspace UUID & missing pipeline pin
        val badWs =
            reader.read(
                baseReadRequest(workspace = "not-a-uuid", deadlineNanos = now.get() + 5_000_000_000L),
            ) as ReadOutcome.Temporary
        assertEquals(TemporaryReason.AUTHORITY_UNAVAILABLE, badWs.reason)
        val noPin = reader.read(baseReadRequest(pins = emptyList(), deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Permanent
        assertEquals(PermanentReason.BINDING_DEFECT, noPin.reason)

        // 6. GraphAdmissionResult: Rejected, AuthorityLost, ProviderUnavailable
        every { ga.resolveForRead(workspaceId, any(), any()) } returns
            GraphAdmissionResult.Rejected(DescribeRejection.UNRESOLVED_PIN, "bad")
        assertEquals(
            PermanentReason.BINDING_DEFECT,
            (reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Permanent).reason,
        )
        every { ga.resolveForRead(workspaceId, any(), any()) } returns
            GraphAdmissionResult.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE, "gone")
        assertEquals(
            PermanentReason.AUTHORITY_LOST,
            (reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Permanent).reason,
        )
        every { ga.resolveForRead(workspaceId, any(), any()) } returns GraphAdmissionResult.ProviderUnavailable
        assertEquals(
            TemporaryReason.AUTHORITY_UNAVAILABLE,
            (reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Temporary).reason,
        )

        // 7. Producer delivers no header -> BINDING_DEFECT
        every { ga.resolveForRead(workspaceId, any(), any()) } returns GraphAdmissionResult.Admitted(graph)
        coEvery { executor.executeUnrecorded(any()) } returns UnrecordedExecutionResult(0L, 0L)
        val noHeader = reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L)) as ReadOutcome.Permanent
        assertEquals(PermanentReason.BINDING_DEFECT, noHeader.reason)

        // 8. Every mapFailure exception variant (before header)
        val cases =
            listOf<Pair<Throwable, (ReadOutcome) -> Boolean>>(
                UnrecordedExecutionException.CapacityExhausted(RuntimeException("pool")) to { it is ReadOutcome.Temporary },
                UnrecordedExecutionException.AdmissionRefused() to
                    { it is ReadOutcome.Temporary && it.reason == TemporaryReason.AUTHORITY_UNAVAILABLE },
                UnrecordedExecutionException.DeadlineExpired() to { it is ReadOutcome.Temporary },
                UnrecordedExecutionException.AuthorityLost(AuthorityLossReason.CERTIFICATION_MISSING) to
                    { it is ReadOutcome.Permanent && it.reason == PermanentReason.AUTHORITY_LOST },
                UnrecordedExecutionException.AuthorityUnavailable() to
                    { it is ReadOutcome.Temporary && it.reason == TemporaryReason.AUTHORITY_UNAVAILABLE },
                UnrecordedExecutionException.SourceBytesExceeded() to
                    { it is ReadOutcome.Permanent && it.reason == PermanentReason.BINDING_DEFECT },
                UnrecordedExecutionException.BindingLocalTemporary(RuntimeException("tmp")) to
                    { it is ReadOutcome.Temporary && it.reason == TemporaryReason.BINDING_LOCAL },
                UnrecordedExecutionException.BindingDefect("c", "m") to
                    { it is ReadOutcome.Permanent && it.reason == PermanentReason.BINDING_DEFECT },
                UnrecordedExecutionException.Cancelled() to { it is ReadOutcome.Temporary },
                CancellationException("cancel") to { it is ReadOutcome.Temporary },
                RuntimeException("wrapped", UnrecordedExecutionException.DeadlineExpired()) to { it is ReadOutcome.Temporary },
                IllegalStateException("generic") to { it is ReadOutcome.Permanent && it.reason == PermanentReason.BINDING_DEFECT },
            )
        for ((ex, pred) in cases) {
            coEvery { executor.executeUnrecorded(any()) } throws ex
            val outcome = reader.read(baseReadRequest(deadlineNanos = now.get() + 5_000_000_000L))
            assertTrue(pred(outcome), "Unexpected outcome $outcome for $ex")
        }

        // 9. Mid-stream deadline expiry & mid-stream cancellation in BoundedProjectedRows
        val tinySchema = listOf(ColumnSchema("display_name", LogicalType.STRING, nullable = false))
        val gate = CountDownLatch(1)
        coEvery { executor.executeUnrecorded(any()) } coAnswers {
            firstArg<UnrecordedExecuteRequest>().directSink.accept(
                tinySchema,
                sequence {
                    yield(listOf("Alice"))
                    gate.await(2, TimeUnit.SECONDS)
                    yield(listOf("Bob"))
                },
            )
            UnrecordedExecutionResult(1L, 1L)
        }
        val rowsDl =
            reader.read(
                baseReadRequest(
                    deadlineNanos = now.get() + 5_000_000_000L,
                    projection = mapOf("name" to "display_name"),
                    order = emptyList(),
                ),
            ) as ReadOutcome.Rows
        assertEquals(PagesValue.Text("Alice"), rowsDl.rows.next()!!["name"])
        now.addAndGet(6_000_000_000L)
        val dlEx = assertThrows(PagesStreamFailureException::class.java) { rowsDl.rows.next() }
        assertEquals(PagesWholeReadFailure.DeadlineExpired, dlEx.wholeReadFailure)
        rowsDl.rows.close()
        gate.countDown()

        val extCancel = AtomicBoolean(false)
        val gate2 = CountDownLatch(1)
        coEvery { executor.executeUnrecorded(any()) } coAnswers {
            firstArg<UnrecordedExecuteRequest>().directSink.accept(
                tinySchema,
                sequence {
                    yield(listOf("Alice"))
                    gate2.await(2, TimeUnit.SECONDS)
                    yield(listOf("Bob"))
                },
            )
            UnrecordedExecutionResult(1L, 1L)
        }
        val rowsCanc =
            reader.read(
                baseReadRequest(
                    deadlineNanos = now.get() + 5_000_000_000L,
                    cancelled = { extCancel.get() },
                    projection = mapOf("name" to "display_name"),
                    order = emptyList(),
                ),
            ) as ReadOutcome.Rows
        assertEquals(PagesValue.Text("Alice"), rowsCanc.rows.next()!!["name"])
        extCancel.set(true)
        assertThrows(PagesStreamFailureException::class.java) { rowsCanc.rows.next() }
        rowsCanc.rows.close()
        gate2.countDown()

        // 10. awaitHeader deadline expiry while worker stalls
        val headerGate = CountDownLatch(1)
        coEvery { executor.executeUnrecorded(any()) } coAnswers {
            headerGate.await(2, TimeUnit.SECONDS)
            UnrecordedExecutionResult(0L, 0L)
        }
        val stallReader =
            reader.withAdmission(
                nanoClock = System::nanoTime,
            )
        val headerExp =
            stallReader.read(
                baseReadRequest(deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(40)),
            ) as ReadOutcome.Temporary
        assertEquals(TemporaryReason.BINDING_LOCAL, headerExp.reason)
        headerGate.countDown()
    }

    @Test
    fun `PagesCertificationLookupService, ClosedDesignReader, DesignCompilation, and PagesGraphAdmission cover all edge branches`() {
        // 1. ClosedDesignReader
        val closedReader = ClosedDesignReader()
        assertEquals(DescribeOutcome.ProviderUnavailable, closedReader.describe(mockk(relaxed = true)))
        assertEquals(
            TemporaryReason.AUTHORITY_UNAVAILABLE,
            (closedReader.read(baseReadRequest()) as ReadOutcome.Temporary).reason,
        )

        // 2. PagesCertificationLookupService: empty pages, pre-expired deadline, Unavailable, Resolved
        val dsReg = mockk<DatasourceRegistry>()
        val now = AtomicLong(1_000_000_000L)
        val lookup = PagesCertificationLookupService(dsReg, nanoClock = { now.get() })
        val emptyRes = lookup.checkPagesByMap(workspaceId, mapOf("p1" to emptyMap())) as ScopedPagesCertificationResult.Resolved
        assertTrue(emptyRes.pages.getValue("p1").eligible)
        val preExpired =
            lookup.checkPagesByMap(
                workspaceId,
                mapOf("p1" to mapOf("staff_ro" to dsIncarnation)),
                deadlineNanos = now.get() - 1,
            )
        assertEquals(ScopedPagesCertificationResult.Unavailable, preExpired)

        every { dsReg.checkCertifiedSources(workspaceId, any(), any(), any()) } returns ScopedCertificationBatchResult.RegisterUnavailable
        assertEquals(
            ScopedPagesCertificationResult.Unavailable,
            lookup.checkPagesByMap(workspaceId, mapOf("p1" to mapOf("staff_ro" to dsIncarnation))),
        )
        val expPair = ExpectedDatasourceIncarnation("staff_ro", dsIncarnation)
        every { dsReg.checkCertifiedSources(workspaceId, any(), any(), any()) } returns
            ScopedCertificationBatchResult.Resolved(
                mapOf(expPair to ScopedCertificationStatus.CERTIFIED),
            )
        val resolved =
            lookup.checkPagesByMap(
                workspaceId,
                mapOf("p1" to mapOf("staff_ro" to dsIncarnation)),
            ) as ScopedPagesCertificationResult.Resolved
        assertTrue(resolved.pages.getValue("p1").eligible)
        assertTrue(resolved.pages.getValue("p1").sourceCurrent)
        assertFalse(resolved.pages.getValue("p1").certificationRequired)

        // 3. PagesGraphAdmission edge branches: logicalToPagesType, verifyGrant, resolveForRead, describe errors
        assertEquals(PagesType.BOOLEAN, PagesGraphAdmission.logicalToPagesType(LogicalType.BOOLEAN))
        assertEquals(PagesType.INTEGER, PagesGraphAdmission.logicalToPagesType(LogicalType.INTEGER))
        assertEquals(PagesType.BIGINTEGER, PagesGraphAdmission.logicalToPagesType(LogicalType.BIGINTEGER))
        assertEquals(PagesType.DECIMAL, PagesGraphAdmission.logicalToPagesType(LogicalType.DECIMAL))
        assertEquals(PagesType.BIGDECIMAL, PagesGraphAdmission.logicalToPagesType(LogicalType.BIGDECIMAL))
        assertEquals(PagesType.STRING, PagesGraphAdmission.logicalToPagesType(LogicalType.STRING))
        assertEquals(PagesType.DATE, PagesGraphAdmission.logicalToPagesType(LogicalType.DATE))
        assertEquals(PagesType.TIME, PagesGraphAdmission.logicalToPagesType(LogicalType.TIME))
        assertEquals(PagesType.TIMESTAMP, PagesGraphAdmission.logicalToPagesType(LogicalType.TIMESTAMP))
        assertNull(PagesGraphAdmission.logicalToPagesType(LogicalType.BINARY))
        assertNull(PagesGraphAdmission.logicalToPagesType(LogicalType.NULL))

        val pipelinesRepo = mockk<PipelineRepository>(relaxed = true)
        val templatesRepo = mockk<TemplateRepository>(relaxed = true)
        val datasourcesRepo = mockk<DatasourceRepository>(relaxed = true)
        val dryRenderer = mockk<TemplateDryRenderer>(relaxed = true)
        val roRule = ReadOnlyPipelineRule(PipelineResolver { _, _, _ -> null }, maxCompositionDepth = 5)
        val scriptTpl = TemplateRef("scr", 1)
        val scriptPipe =
            Pipeline(
                schemaVersion = 1,
                name = "scr-pipe",
                displayName = "Scr",
                description = "Scr",
                settings = PipelineSettings(),
                parameters = mapOf("offset" to Parameter(LogicalType.INTEGER, required = false)),
                nodes =
                    listOf(
                        Node(
                            id = "c",
                            type = NodeType.CALCULATOR,
                            description = "c",
                            source = "",
                            template = TemplateRef("", 0),
                            dependsOn = emptyList(),
                            output = NodeOutput.Discard,
                        ),
                        Node(
                            id = "t1",
                            type = NodeType.DDL,
                            description = "t1",
                            source = "tempdb",
                            template = TemplateRef("sql_ddl", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Discard,
                        ),
                        Node(
                            id = "t2",
                            type = NodeType.DML,
                            description = "t2",
                            source = "tempdb",
                            template = TemplateRef("sql_dml", 1),
                            dependsOn = emptyList(),
                            output = NodeOutput.Discard,
                        ),
                        Node(
                            id = "s",
                            type = NodeType.SCRIPT,
                            description = "s",
                            source = "",
                            template = scriptTpl,
                            dependsOn = emptyList(),
                            inputs = mapOf("o" to TextNode("\$offset")),
                            output = NodeOutput.Caller,
                        ),
                    ),
            )
        val resolvedScr =
            ResolvedPipelineNode(
                pipelineId = pipelineId,
                name = "scr-pipe",
                version = 1,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = bodyHash,
                writesManagedLake = false,
                callerOutputJson = null,
                pipeline = scriptPipe,
            )
        every { templatesRepo.lookupVersion(workspaceId, "scr", 1) } returns
            TemplateVersion(
                id = "scr",
                version = 1,
                type = TemplateType.JAVASCRIPT,
                dialect = null,
                body = "return [];",
                isLibrary = false,
                imports = emptyList(),
                createdAt = Instant.now(),
                createdBy = UUID.randomUUID(),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = bodyHash,
            )
        every { templatesRepo.lookupVersion(workspaceId, "sql_ddl", 1) } returns
            TemplateVersion(
                id = "sql_ddl",
                version = 1,
                type = TemplateType.SQL,
                dialect = Dialect.H2,
                body = "CREATE TABLE t(id INT)",
                isLibrary = false,
                imports = emptyList(),
                createdAt = Instant.now(),
                createdBy = UUID.randomUUID(),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = bodyHash,
            )
        every { templatesRepo.lookupVersion(workspaceId, "sql_dml", 1) } returns
            TemplateVersion(
                id = "sql_dml",
                version = 1,
                type = TemplateType.SQL,
                dialect = Dialect.H2,
                body = "DELETE FROM t",
                isLibrary = false,
                imports = emptyList(),
                createdAt = Instant.now(),
                createdBy = UUID.randomUUID(),
                status = PipelineVersionStatus.RELEASED,
                bodyHash = bodyHash,
            )
        every { dryRenderer.scriptContract(workspaceId, scriptTpl) } returns
            ScriptContractView(
                mode = ScriptContractView.Mode.TABLE,
                inputs = emptyMap(),
                output = ScriptContractView.Output.Table(listOf(ScriptContractView.Column("id", LogicalType.INTEGER, false))),
                rejects = false,
            )
        every { dryRenderer.bindReading(workspaceId, any(), any()) } returns BindReading.BINDS
        val ga =
            PagesGraphAdmission(
                pipelines = pipelinesRepo,
                templates = templatesRepo,
                datasources = datasourcesRepo,
                dryRenderer = dryRenderer,
                readOnlyRule = roRule,
                maxCompositionDepth = 5,
                allowDraftForAuthoring = { true },
                customPipelineLoader = { _, name, _ -> if (name == "scr-pipe") resolvedScr else null },
            )
        val pin = DesignPin("pipeline", "scr-pipe", 1, true, bodyHash)
        val desc = ga.describe(DescribeRequest(workspaceId.toString(), ReadPurpose.DESIGN_VALIDATION, null, pin, emptyList()))
        assertTrue(desc is DescribeOutcome.Described)
        assertEquals(CallerKind.SCRIPT, (desc as DescribeOutcome.Described).callerKind)
        assertEquals(1, desc.columns?.size)

        // Invalid UUID on describe
        val badUuidDesc = ga.describe(DescribeRequest("bad-uuid", ReadPurpose.DESIGN_VALIDATION, null, pin, emptyList()))
        assertTrue(badUuidDesc is DescribeOutcome.Rejected)

        // verifyGrant match & mismatch
        val shapePin = DesignPin("shape", "S", 1, true, bodyHash)
        val grant = PagesGrantExpectation("site1", "public", pin, shapePin, mapOf("a" to "b"), null, emptySet())
        assertTrue(
            ga.verifyGrant(workspaceId, grant, "site1", "public", shapePin, mapOf("a" to "b"), null) is GraphAdmissionResult.Admitted,
        )
        assertTrue(
            ga.verifyGrant(workspaceId, grant, "site2", "public", shapePin, mapOf("a" to "b"), null) is GraphAdmissionResult.Rejected,
        )
        val wrongSourcesGrant = grant.copy(approvedSources = setOf(expPair))
        assertTrue(
            ga.verifyGrant(workspaceId, wrongSourcesGrant, "site1", "public", shapePin, mapOf("a" to "b"), null)
                is GraphAdmissionResult.Rejected,
        )

        // DataAccessException -> ProviderUnavailable
        val brokenGa =
            PagesGraphAdmission(
                pipelines = pipelinesRepo,
                templates = templatesRepo,
                datasources = datasourcesRepo,
                dryRenderer = dryRenderer,
                readOnlyRule = roRule,
                maxCompositionDepth = 5,
                customPipelineLoader = { _, _, _ -> throw DataAccessResourceFailureException("db down") },
            )
        assertEquals(
            DescribeOutcome.ProviderUnavailable,
            brokenGa.describe(DescribeRequest(workspaceId.toString(), ReadPurpose.DESIGN_VALIDATION, null, pin, emptyList())),
        )
        assertEquals(
            GraphAdmissionResult.ProviderUnavailable,
            brokenGa.resolveForRead(workspaceId, pin, emptyMap()),
        )

        // 4. DesignCompilation.verifyFinalReleaseAuthority & runReleaseProbe failure paths
        val compiled = compileSimplePage(pageable = true)
        val pageAddr = DesignAddress(workspaceId, DesignKind.PAGE, UUID.randomUUID())
        val mockReader = mockk<PagesSourceReader>(relaxed = true)
        val mockGa = mockk<PagesGraphAdmission>()
        every { mockReader.graphAdmission } returns mockGa
        every { mockReader.datasourceRegistry } returns dsReg
        every { mockReader.admission } returns RefusingPagesExecutionAdmission
        every { mockReader.nanoClock } returns { now.get() }
        val comp =
            DesignCompilation(
                compiler = Pages.compiler(),
                pipelines = pipelinesRepo,
                reader = mockReader,
                limits = DesignLimits(),
                presentation = PagesPresentations.productionDefault("USD"),
                graphAdmission = mockGa,
                datasourceRegistry = dsReg,
                nanoClock = { now.get() },
            )
        // Expired handle -> 503 PAGE_UNAVAILABLE
        val expiredHandle =
            object : PagesExecutionAdmissionHandle {
                override val admissionId = "e"
                override val deadlineNanos = now.get() - 1

                override fun isCurrent() = true

                override fun close() = Unit
            }
        val exExp =
            assertThrows(DatapipelinesException::class.java) {
                comp.verifyFinalReleaseAuthority(pageAddr, compiled, ActiveReleaseProbeSession(expiredHandle, false, emptyMap()))
            }
        assertEquals(PagesErrorCodes.PAGE_UNAVAILABLE, exExp.code)

        // Lost admission -> 503 PAGE_UNAVAILABLE
        val lostH =
            object : PagesExecutionAdmissionHandle {
                override val admissionId = "l"
                override val deadlineNanos = now.get() + 5_000_000_000L

                override fun isCurrent() = false

                override fun close() = Unit
            }
        val exLost =
            assertThrows(DatapipelinesException::class.java) {
                comp.verifyFinalReleaseAuthority(pageAddr, compiled, ActiveReleaseProbeSession(lostH, false, emptyMap()))
            }
        assertEquals(PagesErrorCodes.PAGE_UNAVAILABLE, exLost.code)

        // AuthorityLost on resolveForRead -> 409 PAGE_REQUIREMENT_MISSING naming binding_id
        val okHandle =
            object : PagesExecutionAdmissionHandle {
                override val admissionId = "ok"
                override val deadlineNanos = now.get() + 5_000_000_000L

                override fun isCurrent() = true

                override fun close() = Unit
            }
        every { mockGa.resolveForRead(workspaceId, any(), any()) } returns
            GraphAdmissionResult.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE, "revoked")
        val exAuth =
            assertThrows(DatapipelinesException::class.java) {
                comp.verifyFinalReleaseAuthority(pageAddr, compiled, ActiveReleaseProbeSession(okHandle, false, emptyMap()))
            }
        assertEquals(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, exAuth.code)
        assertEquals("people", exAuth.details["binding_id"])

        // Certification missing on final check -> 409 PAGE_REQUIREMENT_MISSING naming binding_id
        every { mockGa.resolveForRead(workspaceId, any(), any()) } returns GraphAdmissionResult.Admitted(sampleGraph())
        every { dsReg.checkCertifiedSources(workspaceId, any(), any(), any()) } returns
            ScopedCertificationBatchResult.Resolved(mapOf(expPair to ScopedCertificationStatus.CERTIFICATION_MISSING))
        val exCert =
            assertThrows(DatapipelinesException::class.java) {
                comp.verifyFinalReleaseAuthority(
                    pageAddr,
                    compiled,
                    ActiveReleaseProbeSession(okHandle, false, mapOf("staff_ro" to dsIncarnation)),
                )
            }
        assertEquals(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, exCert.code)
        assertEquals("people", exCert.details["binding_id"])

        // Register unavailable on final check -> 503 PAGE_UNAVAILABLE
        every { dsReg.checkCertifiedSources(workspaceId, any(), any(), any()) } returns ScopedCertificationBatchResult.RegisterUnavailable
        val exUnr =
            assertThrows(DatapipelinesException::class.java) {
                comp.verifyFinalReleaseAuthority(
                    pageAddr,
                    compiled,
                    ActiveReleaseProbeSession(okHandle, false, mapOf("staff_ro" to dsIncarnation)),
                )
            }
        assertEquals(PagesErrorCodes.PAGE_UNAVAILABLE, exUnr.code)

        // ConfirmedFull / Refused admission on runReleaseProbe -> 429 / 503
        val fullCoord = PagesReadCoordinator(mockReader, PagesExecutionAdmission { PagesAdmissionAcquireResult.ConfirmedFull })
        val fullComp =
            DesignCompilation(
                compiler = Pages.compiler(),
                pipelines = pipelinesRepo,
                reader = mockReader,
                limits = DesignLimits(),
                presentation = PagesPresentations.productionDefault("USD"),
                coordinator = fullCoord,
                graphAdmission = mockGa,
                datasourceRegistry = dsReg,
                nanoClock = { now.get() },
            )
        every { mockGa.resolveForRead(workspaceId, any(), any()) } returns GraphAdmissionResult.Admitted(sampleGraph())
        val exFull =
            assertThrows(DatapipelinesException::class.java) {
                fullComp.runReleaseProbe(pageAddr, compiled, approvedSources = mapOf("staff_ro" to dsIncarnation))
            }
        assertEquals(PagesErrorCodes.PAGE_BUSY, exFull.code)
    }

    private fun compileSimplePage(pageable: Boolean): CompileResult.Compiled {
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
        val pageJson =
            """
            {
              "name":"Dir",
              "site":"community",
              "route":"/dir",
              "title":"Dir",
              "metadata":{"description":"d","index":true},
              "layout":"single-column@1",
              "theme":{"preset":"light","accent":"ocean"},
              "access_policy":"public-directory",
              "slots":{"main":[{"id":"t1","component":"table@1","binding":"people","props":{"caption":"A","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]},
              "parameters":{},
              "bindings":{"people":{"pipeline":"people/staff@1","shape":"StaffSummary@1/public","cardinality":"many","required":true,"inputs":{},"fields":{"name":"display_name","title":"job_title"}$pagingJson}}
            }
            """.trimIndent().toByteArray()
        val shapePin = DesignPin("shape", "StaffSummary", 1, true, bodyHash)
        val pipePin = DesignPin("pipeline", "people/staff", 1, true, bodyHash)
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
        return Pages.compiler().compile(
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
        ) as CompileResult.Compiled
    }
}
