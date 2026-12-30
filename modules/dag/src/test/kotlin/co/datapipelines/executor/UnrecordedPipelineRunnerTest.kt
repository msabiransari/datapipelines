package co.datapipelines.executor

import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.CertifiedLeaseOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeSource
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineExecutionSnapshot
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.staging.StageResult
import co.datapipelines.staging.Staging
import co.datapipelines.staging.StagingMemoryLimitException
import co.datapipelines.staging.StagingStats
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.node.TextNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UnrecordedPipelineRunnerTest {
    private val workspaceId = UUID.randomUUID()
    private val childId = UUID.randomUUID()
    private val childBodyJson =
        """
        {
          "name": "child-pipe",
          "parameters": {
            "p_str": {"type": "STRING", "required": false},
            "p_int": {"type": "INTEGER", "required": false},
            "p_bigint": {"type": "BIGINTEGER", "required": false},
            "p_dec": {"type": "DECIMAL", "required": false},
            "p_bool": {"type": "BOOLEAN", "required": false},
            "p_bin": {"type": "BINARY", "required": false},
            "p_date": {"type": "DATE", "required": false},
            "p_time": {"type": "TIME", "required": false},
            "p_ts": {"type": "TIMESTAMP", "required": false}
          },
          "nodes": [
            {
              "id": "calc",
              "type": "CALCULATOR",
              "outputs": {"c_val": {"type": "STRING", "expression": "'ok'"}}
            }
          ]
        }
        """.trimIndent()

    private fun contextWith(
        unrecorded: UnrecordedNodeContext? = activeUnrecorded(),
        directSink: DirectResultSink? = null,
        staging: Staging = mockk(relaxed = true),
        compositionDepth: Int = 0,
        values: Map<String, Any?> = emptyMap(),
    ): NodeExecutionContext =
        NodeExecutionContext(
            executionId = UUID.randomUUID(),
            staging = staging,
            handle = mockk(relaxed = true),
            values = RunContext.of(values),
            warnings = WarningSink(),
            resultTtlSeconds = 60L,
            renderBudgetChars = 1_000_000L,
            stagingMaxMemoryMb = 16L,
            tempdbDialect = Dialect.H2,
            userId = UUID.randomUUID(),
            rootExecutionId = UUID.randomUUID(),
            compositionDepth = compositionDepth,
            directSink = directSink,
            workspaceId = workspaceId,
            unrecorded = unrecorded,
        )

    private fun activeUnrecorded(
        cancelled: Boolean = false,
        expired: Boolean = false,
        admitted: Boolean = true,
    ): UnrecordedNodeContext {
        val now = System.nanoTime()
        return UnrecordedNodeContext(
            site = "community",
            purpose = "SITE_READ",
            approvedSources = mapOf("ro_pg" to UUID.randomUUID()),
            deadlineNanos = if (expired) now - 1L else now + 30_000_000_000L,
            admitted = { admitted },
            cancelled = { cancelled },
        )
    }

    private fun pipelineNode(
        output: NodeOutput? = NodeOutput.Caller,
        params: Map<String, com.fasterxml.jackson.databind.JsonNode>? = null,
        ref: PipelineNodeRef? = PipelineNodeRef("child-pipe", 1),
    ): ExecutableNode =
        ExecutableNode(
            id = "call_child",
            description = "test child",
            type = NodeType.PIPELINE,
            source = NodeSource.Tempdb,
            template = TemplateRef("unused", 1),
            output = output,
            dependsOn = emptySet(),
            pipeline = ref,
            parameters = params,
        )

    private fun stubRepo(
        status: PipelineVersionStatus = PipelineVersionStatus.RELEASED,
        missingRecord: Boolean = false,
        missingSnapshot: Boolean = false,
    ): PipelineRepository {
        val repo = mockk<PipelineRepository>()
        val rec = mockk<PipelineRecord>(relaxed = true)
        every { rec.id } returns childId
        every { repo.findByNameAnyStatus(workspaceId, "child-pipe") } returns if (missingRecord) null else rec
        every { repo.findExecutionSnapshot(workspaceId, childId, 1) } returns
            if (missingSnapshot) {
                null
            } else {
                PipelineExecutionSnapshot(childBodyJson, "a".repeat(64), status, false)
            }
        return repo
    }

    @Test
    fun `caller output streams child rows and maps all parameter types`() =
        runTest {
            val repo = stubRepo()
            val executor = mockk<PipelineExecutor>()
            var capturedReq: UnrecordedExecuteRequest? = null
            coEvery { executor.executeUnrecorded(any()) } coAnswers {
                val req = firstArg<UnrecordedExecuteRequest>()
                capturedReq = req
                req.toString() shouldContain "SITE_READ"
                val schema = listOf(ColumnSchema("id", LogicalType.INTEGER))
                req.directSink.accept(schema, sequenceOf(listOf(1), listOf(2)))
                UnrecordedExecutionResult(durationMs = 1L, rowsDelivered = 2L)
            }

            val received = mutableListOf<List<Any?>>()
            val upstream = DirectResultSink { _, rows -> received.addAll(rows) }
            val runner = UnrecordedPipelineRunner(repo, maxCompositionDepth = 4, executorFactory = { executor })
            val node =
                pipelineNode(
                    output = NodeOutput.Caller,
                    params =
                        mapOf(
                            "p_str" to TextNode("\${v_str}"),
                            "p_int" to TextNode("\${v_int}"),
                            "p_bigint" to TextNode("\${v_bigint}"),
                            "p_dec" to TextNode("\${v_dec}"),
                            "p_bool" to TextNode("\${v_bool}"),
                            "p_bin" to TextNode("\${v_bin}"),
                            "p_date" to TextNode("\${v_date}"),
                            "p_time" to TextNode("\${v_time}"),
                            "p_ts" to TextNode("\${v_ts}"),
                            "c_val" to TextNode("literal"),
                        ),
                )
            val ctx =
                contextWith(
                    directSink = upstream,
                    values =
                        mapOf(
                            "v_str" to "hello",
                            "v_int" to 7,
                            "v_bigint" to BigInteger.TEN,
                            "v_dec" to BigDecimal("12.34"),
                            "v_bool" to true,
                            "v_bin" to byteArrayOf(1, 2),
                            "v_date" to LocalDate.of(2026, 12, 30),
                            "v_time" to LocalTime.of(10, 15, 0),
                            "v_ts" to Instant.parse("2026-12-30T10:15:00Z"),
                        ),
                )

            val result = runner.run(node, ctx)
            result.rowsOut shouldBe 2L
            received.size shouldBe 2
            val req = checkNotNull(capturedReq)
            req.compositionDepth shouldBe 1
            req.parameters.size shouldBe 10
        }

    @Test
    fun `tempdb staging, staging memory limit, discard output and datasource write refusal`() =
        runTest {
            val repo = stubRepo()
            val executor = mockk<PipelineExecutor>()
            val col = ColumnSchema("x", LogicalType.STRING)
            coEvery { executor.executeUnrecorded(any()) } coAnswers {
                val req = firstArg<UnrecordedExecuteRequest>()
                req.directSink.accept(listOf(col), sequenceOf(listOf("a")))
                UnrecordedExecutionResult(1L, 1L)
            }
            val runner = UnrecordedPipelineRunner(repo, maxCompositionDepth = 4, executorFactory = { executor })

            val stagingOk = mockk<Staging>()
            coEvery { stagingOk.stageRows(any(), any(), any(), any()) } returns StageResult("t_ok", 1L, listOf(col))
            coEvery { stagingOk.stats() } returns StagingStats(tableCount = 1, totalRows = 1L, memoryUsedBytes = 1024L)
            runner.run(pipelineNode(output = NodeOutput.Tempdb("t_ok")), contextWith(staging = stagingOk)).rowsOut shouldBe 1L

            val stagingOver = mockk<Staging>()
            coEvery { stagingOver.stageRows(any(), any(), any(), any()) } returns StageResult("t_over", 1L, listOf(col))
            coEvery { stagingOver.stats() } returns StagingStats(tableCount = 1, totalRows = 1L, memoryUsedBytes = 64L * 1024L * 1024L)
            val stagingOverEx =
                shouldThrow<UnrecordedExecutionException.BindingDefect> {
                    runner.run(pipelineNode(output = NodeOutput.Tempdb("t_over")), contextWith(staging = stagingOver))
                }
            (stagingOverEx.cause is StagingMemoryLimitException) shouldBe true

            runner.run(pipelineNode(output = NodeOutput.Discard), contextWith()).rowsOut shouldBe 0L

            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(output = NodeOutput.Datasource("ds", "tbl", WriteMode.APPEND)), contextWith())
            }.code shouldBe PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY
        }

    @Test
    fun `runner validates preconditions, depth, pin resolution and undelivered output`() =
        runTest {
            val executor = mockk<PipelineExecutor>()
            val runner = UnrecordedPipelineRunner(stubRepo(), maxCompositionDepth = 2, executorFactory = { executor })

            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(), contextWith(unrecorded = null))
            }
            shouldThrow<UnrecordedExecutionException.Cancelled> {
                runner.run(pipelineNode(), contextWith(unrecorded = activeUnrecorded(cancelled = true)))
            }
            shouldThrow<UnrecordedExecutionException.DeadlineExpired> {
                runner.run(pipelineNode(), contextWith(unrecorded = activeUnrecorded(expired = true)))
            }
            shouldThrow<UnrecordedExecutionException.AdmissionRefused> {
                runner.run(pipelineNode(), contextWith(unrecorded = activeUnrecorded(admitted = false)))
            }
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(ref = null), contextWith())
            }
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(), contextWith(compositionDepth = 1))
            }.code shouldBe PipelineErrorCodes.Node.COMPOSITION_DEPTH_EXCEEDED

            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                UnrecordedPipelineRunner(stubRepo(missingRecord = true), 4, { executor }).run(pipelineNode(), contextWith())
            }
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                UnrecordedPipelineRunner(stubRepo(missingSnapshot = true), 4, { executor }).run(pipelineNode(), contextWith())
            }
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                UnrecordedPipelineRunner(stubRepo(status = PipelineVersionStatus.DRAFT), 4, { executor }).run(pipelineNode(), contextWith())
            }
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(output = NodeOutput.Caller), contextWith(directSink = null))
            }

            coEvery { executor.executeUnrecorded(any()) } returns UnrecordedExecutionResult(1L, 0L)
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(output = NodeOutput.Caller), contextWith(directSink = DirectResultSink { _, _ -> }))
            }
        }

    @Test
    fun `runner validates parameters and propagates child exceptions`() =
        runTest {
            val executor = mockk<PipelineExecutor>()
            val runner = UnrecordedPipelineRunner(stubRepo(), maxCompositionDepth = 2, executorFactory = { executor })

            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(
                    pipelineNode(params = mapOf("undeclared" to TextNode("\${x}"))),
                    contextWith(directSink = DirectResultSink { _, _ -> }, values = mapOf("x" to "v")),
                )
            }
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(
                    pipelineNode(params = mapOf("p_int" to TextNode("\${x}"))),
                    contextWith(directSink = DirectResultSink { _, _ -> }, values = mapOf("x" to "not-an-int")),
                )
            }

            coEvery { executor.executeUnrecorded(any()) } throws CancellationException("cancel")
            shouldThrow<CancellationException> {
                runner.run(pipelineNode(), contextWith(directSink = DirectResultSink { _, _ -> }))
            }
            coEvery { executor.executeUnrecorded(any()) } throws
                UnrecordedExecutionException.AuthorityLost(AuthorityLossReason.CERTIFICATION_MISSING)
            shouldThrow<UnrecordedExecutionException.AuthorityLost> {
                runner.run(pipelineNode(), contextWith(directSink = DirectResultSink { _, _ -> }))
            }
            coEvery { executor.executeUnrecorded(any()) } throws IllegalStateException("boom")
            shouldThrow<UnrecordedExecutionException.BindingDefect> {
                runner.run(pipelineNode(), contextWith(directSink = DirectResultSink { _, _ -> }))
            }
        }

    @Test
    fun `bounded field reader enforces UTF-8 string and binary byte caps including surrogates and nulls`() {
        val rs = mockk<ResultSet>()
        val strCol = ColumnSchema("s", LogicalType.STRING)
        val binCol = ColumnSchema("b", LogicalType.BINARY)

        every { rs.getCharacterStream(1) } returns null
        BoundedFieldReader.readValue(rs, 1, strCol, 10L) shouldBe null

        // Mix 1-byte ('a'), 2-byte ('é'), 3-byte ('€'), 4-byte surrogate ('😀') = 1+2+3+4 = 10 UTF-8 bytes!
        val mixed = "aé€😀"
        every { rs.getCharacterStream(1) } returns StringReader(mixed)
        BoundedFieldReader.readValue(rs, 1, strCol, 10L) shouldBe mixed

        every { rs.getCharacterStream(1) } returns StringReader(mixed)
        shouldThrow<UnrecordedExecutionException.SourceBytesExceeded> {
            BoundedFieldReader.readValue(rs, 1, strCol, 9L)
        }

        every { rs.getBinaryStream(2) } returns null
        BoundedFieldReader.readValue(rs, 2, binCol, 4L) shouldBe null

        every { rs.getBinaryStream(2) } returns ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
        (BoundedFieldReader.readValue(rs, 2, binCol, 4L) as ByteArray).size shouldBe 4

        every { rs.getBinaryStream(2) } returns ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5))
        shouldThrow<UnrecordedExecutionException.SourceBytesExceeded> {
            BoundedFieldReader.readValue(rs, 2, binCol, 4L)
        }

        activeUnrecorded().toString() shouldContain "SITE_READ"
        UnrecordedExecutionException.AuthorityUnavailable().message shouldContain "verified"
        UnrecordedExecutionException.BindingLocalTemporary(RuntimeException("t")).message shouldContain "Temporary"
    }

    @Test
    @Suppress("LongMethod")
    fun `NodeRunner closes leased connection with zero SQL statements when admission is lost right after acquisition`() =
        runTest {
            val inc = UUID.randomUUID()
            val closeCount = AtomicInteger(0)
            val prepareCount = AtomicInteger(0)
            val fakeConn =
                java.lang.reflect.Proxy.newProxyInstance(
                    Connection::class.java.classLoader,
                    arrayOf(Connection::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "close" -> {
                            closeCount.incrementAndGet()
                            null
                        }

                        "prepareStatement", "createStatement" -> {
                            prepareCount.incrementAndGet()
                            error("No SQL statement may start after admission is lost")
                        }

                        else -> {
                            null
                        }
                    }
                } as Connection
            val fakePool = mockk<ConnectionPool>(relaxed = true)
            val ds =
                Datasource(
                    name = "ro_pg",
                    displayName = "ro_pg",
                    dialect = Dialect.POSTGRES,
                    jdbcUrl = "jdbc:postgresql://localhost:5432/db",
                    username = "ro",
                    secret = null,
                    isReadonly = true,
                )
            val admittedFlag = AtomicBoolean(true)
            val registry = mockk<DatasourceRegistry>(relaxed = true)
            every {
                registry.acquireCertifiedConnection("ro_pg", workspaceId, inc, any(), any(), any(), any())
            } answers {
                // Flip admission to false right as lease acquisition returns!
                admittedFlag.set(false)
                CertifiedLeaseOutcome.Leased(ds, fakePool, fakeConn, inc, 1L)
            }
            val templateEngine = mockk<TemplateEngine>(relaxed = true)
            every { templateEngine.render(any(), any(), any()) } returns "SELECT 1"

            val runner =
                NodeRunner(
                    templateEngine = templateEngine,
                    datasourceRegistry = registry,
                    writebackRunner = mockk(relaxed = true),
                    resultStore = mockk(relaxed = true),
                    config = ExecutorConfig(),
                )
            val dqlNode =
                ExecutableNode(
                    id = "q_ds",
                    description = "dql",
                    type = NodeType.DQL,
                    source = NodeSource.Datasource("ro_pg"),
                    template = TemplateRef("sql-t", 1),
                    output = NodeOutput.Caller,
                    dependsOn = emptySet(),
                    pipeline = null,
                    parameters = null,
                )
            val unrecorded =
                UnrecordedNodeContext(
                    site = "community",
                    purpose = "SITE_READ",
                    approvedSources = mapOf("ro_pg" to inc),
                    deadlineNanos = System.nanoTime() + 30_000_000_000L,
                    admitted = admittedFlag::get,
                    cancelled = { false },
                )
            val ctx = contextWith(unrecorded = unrecorded, directSink = DirectResultSink { _, _ -> })
            shouldThrow<UnrecordedExecutionException.AdmissionRefused> {
                runner.run(dqlNode, ctx, Instant.now())
            }
            closeCount.get() shouldBe 1
            prepareCount.get() shouldBe 0
        }
}
