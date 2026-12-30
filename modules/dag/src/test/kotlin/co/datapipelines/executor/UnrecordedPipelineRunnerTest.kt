package co.datapipelines.executor

import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.CertifiedLeaseOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.pipeline.DmlInput
import co.datapipelines.pipeline.DmlKey
import co.datapipelines.pipeline.DmlOperation
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeSource
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Parameter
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
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.Statement
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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

    @Test
    fun `NodeRunner enforces unrecorded admission and deadline before prepare, during prepare, and after statement registration`() =
        runTest {
            verifyDatasourceBoundaryMatrix(workspaceId, stubRepo(), ::pipelineNode) { directSink ->
                contextWith(directSink = directSink)
            }
        }

    @Test
    fun `NodeRunner and DmlNodeRuns enforce unrecorded lifetime at tempdb JDBC preparation and execution boundaries`() =
        runTest {
            verifyTempdbJdbcBoundaries(workspaceId)
        }
}

private enum class LifespanDropPoint {
    BEFORE_PREPARE,
    DURING_PREPARE,
    AFTER_REGISTER,
}

private enum class LifespanDropCause {
    ADMISSION_LOST,
    DEADLINE_EXPIRED,
}

private class JdbcBoundaryProbe(
    private val dropPoint: LifespanDropPoint?,
    private val onDrop: () -> Unit,
    private val handle: CancellationHandle,
) {
    val prepareOrCreateCount = AtomicInteger(0)
    val executeCount = AtomicInteger(0)
    val statementCloseCount = AtomicInteger(0)
    val connectionCloseCount = AtomicInteger(0)
    val discardCount = AtomicInteger(0)
    val registeredAtQueryTimeoutRead = AtomicInteger(-1)
    private val autoCommitReads = AtomicInteger(0)
    private var autoCommitState = true
    private var readOnlyState = false

    fun newConnection(): Connection {
        val rs = singleRowResultSet()
        val stmt = newStatement(rs)
        return java.lang.reflect.Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            handleConnectionCall(method.name, args, stmt)
        } as Connection
    }

    private fun handleConnectionCall(
        name: String,
        args: Array<out Any?>?,
        stmt: PreparedStatement,
    ): Any? =
        when (name) {
            "getAutoCommit" -> readAutoCommit()
            "setAutoCommit" -> updateAutoCommit(args?.firstOrNull() as? Boolean ?: false)
            "isReadOnly" -> readOnlyState
            "setReadOnly" -> updateReadOnly(args?.firstOrNull() as? Boolean ?: false)
            "prepareStatement", "createStatement" -> openStatement(stmt)
            "close" -> closeConnection()
            else -> null
        }

    private fun readAutoCommit(): Boolean {
        val readIndex = autoCommitReads.incrementAndGet()
        return if (dropPoint == LifespanDropPoint.BEFORE_PREPARE && readIndex == 2) true else autoCommitState
    }

    private fun updateAutoCommit(next: Boolean): Any? {
        if (dropPoint == LifespanDropPoint.BEFORE_PREPARE && autoCommitReads.get() >= 2 && !next) onDrop()
        autoCommitState = next
        return null
    }

    private fun updateReadOnly(next: Boolean): Any? {
        readOnlyState = next
        return null
    }

    private fun openStatement(stmt: PreparedStatement): PreparedStatement {
        prepareOrCreateCount.incrementAndGet()
        if (dropPoint == LifespanDropPoint.DURING_PREPARE) onDrop()
        return stmt
    }

    private fun closeConnection(): Any? {
        connectionCloseCount.incrementAndGet()
        return null
    }

    private fun newStatement(rs: ResultSet): PreparedStatement {
        var timeoutSeconds = 0
        return java.lang.reflect.Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setQueryTimeout" -> {
                    timeoutSeconds = args?.firstOrNull() as? Int ?: 0
                    null
                }

                "getQueryTimeout" -> {
                    registeredAtQueryTimeoutRead.set(handle.registeredStatements)
                    if (dropPoint == LifespanDropPoint.AFTER_REGISTER) onDrop()
                    timeoutSeconds
                }

                "executeQuery" -> {
                    executeCount.incrementAndGet()
                    rs
                }

                "executeUpdate" -> {
                    executeCount.incrementAndGet()
                    1
                }

                "execute" -> {
                    executeCount.incrementAndGet()
                    true
                }

                "close" -> {
                    statementCloseCount.incrementAndGet()
                    null
                }

                "getGeneratedKeys" -> {
                    singleRowResultSet()
                }

                else -> {
                    null
                }
            }
        } as PreparedStatement
    }

    private fun singleRowResultSet(): ResultSet {
        val md = mockk<ResultSetMetaData>(relaxed = true)
        every { md.columnCount } returns 1
        every { md.getColumnLabel(1) } returns "v"
        every { md.getColumnName(1) } returns "v"
        every { md.getColumnType(1) } returns Types.INTEGER
        every { md.isNullable(1) } returns ResultSetMetaData.columnNoNulls
        val emitted = AtomicBoolean(false)
        val rs = mockk<ResultSet>(relaxed = true)
        every { rs.metaData } returns md
        every { rs.next() } answers { emitted.compareAndSet(false, true) }
        every { rs.getObject(1) } returns 42
        every { rs.getInt(1) } returns 42
        every { rs.getLong(1) } returns 42L
        every { rs.wasNull() } returns false
        return rs
    }
}

private suspend fun verifyDatasourceBoundaryMatrix(
    workspaceId: UUID,
    repo: PipelineRepository,
    makePipelineNode: () -> ExecutableNode,
    makeCtx: (DirectResultSink) -> NodeExecutionContext,
) {
    val inc = UUID.randomUUID()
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
    val dqlNode =
        ExecutableNode(
            "q_ds",
            "dql",
            NodeType.DQL,
            NodeSource.Datasource("ro_pg"),
            TemplateRef("sql-t", 1),
            NodeOutput.Caller,
            emptySet(),
            null,
            null,
        )

    for (parameterized in listOf(true, false)) {
        for (cause in LifespanDropCause.entries) {
            assertDatasourceRefusal(workspaceId, inc, ds, dqlNode, parameterized, LifespanDropPoint.BEFORE_PREPARE, cause)
            assertDatasourceRefusal(workspaceId, inc, ds, dqlNode, parameterized, LifespanDropPoint.DURING_PREPARE, cause)
            assertDatasourceRefusal(workspaceId, inc, ds, dqlNode, parameterized, LifespanDropPoint.AFTER_REGISTER, cause)
        }
        val (retryOk, retryRows) = runUnrecordedDatasourceCase(workspaceId, inc, ds, dqlNode, parameterized, null, null)
        retryOk.prepareOrCreateCount.get() shouldBe 1
        retryOk.executeCount.get() shouldBe 1
        retryOk.statementCloseCount.get() shouldBe 1
        retryOk.discardCount.get() shouldBe 0
        retryOk.connectionCloseCount.get() shouldBe 1
        retryRows.size shouldBe 1
    }

    verifyNestedChildRetryAfterRefusal(workspaceId, inc, ds, dqlNode, repo, makePipelineNode, makeCtx)
    verifyRecordedDatasourceUnchanged(workspaceId, ds, dqlNode)
}

@Suppress("LongParameterList")
private suspend fun assertDatasourceRefusal(
    workspaceId: UUID,
    inc: UUID,
    ds: Datasource,
    dqlNode: ExecutableNode,
    parameterized: Boolean,
    dropPoint: LifespanDropPoint,
    cause: LifespanDropCause,
) {
    val (probe, rows) = runUnrecordedDatasourceCase(workspaceId, inc, ds, dqlNode, parameterized, dropPoint, cause)
    val expectedPrepared = if (dropPoint == LifespanDropPoint.BEFORE_PREPARE) 0 else 1
    if (dropPoint == LifespanDropPoint.AFTER_REGISTER) {
        probe.registeredAtQueryTimeoutRead.get() shouldBe 1
    }
    probe.prepareOrCreateCount.get() shouldBe expectedPrepared
    probe.executeCount.get() shouldBe 0
    probe.statementCloseCount.get() shouldBe expectedPrepared
    probe.discardCount.get() shouldBe 1
    probe.connectionCloseCount.get() shouldBe 1
    rows shouldBe emptyList()
}

@Suppress("LongParameterList", "LongMethod")
private suspend fun runUnrecordedDatasourceCase(
    workspaceId: UUID,
    inc: UUID,
    ds: Datasource,
    dqlNode: ExecutableNode,
    parameterized: Boolean,
    dropPoint: LifespanDropPoint?,
    cause: LifespanDropCause?,
): Pair<JdbcBoundaryProbe, List<List<Any?>>> {
    val execId = UUID.randomUUID()
    val cancelReg = InMemoryCancellationRegistry()
    val handle = cancelReg.register(execId)
    val admittedFlag = AtomicBoolean(true)
    val clock = AtomicLong(1_000_000_000L)
    val deadline = 2_000_000_000L
    val probe =
        JdbcBoundaryProbe(
            dropPoint = dropPoint,
            onDrop = {
                when (cause) {
                    LifespanDropCause.ADMISSION_LOST -> admittedFlag.set(false)
                    LifespanDropCause.DEADLINE_EXPIRED -> clock.set(deadline + 1L)
                    null -> Unit
                }
            },
            handle = handle,
        )
    val conn = probe.newConnection()
    val fakePool = mockk<ConnectionPool>(relaxed = true)
    every { fakePool.discard(any()) } answers { probe.discardCount.incrementAndGet() }
    val registry = mockk<DatasourceRegistry>(relaxed = true)
    every {
        registry.acquireCertifiedConnection("ro_pg", workspaceId, inc, any(), any(), any(), any())
    } returns CertifiedLeaseOutcome.Leased(ds, fakePool, conn, inc, 1L)
    val templateEngine = mockk<TemplateEngine>(relaxed = true)
    every { templateEngine.render(any(), any(), any()) } returns
        if (parameterized) "SELECT :p_id AS v" else "SELECT 1 AS v"
    val runner =
        NodeRunner(
            templateEngine = templateEngine,
            datasourceRegistry = registry,
            writebackRunner = mockk(relaxed = true),
            resultStore = mockk(relaxed = true),
            config = ExecutorConfig(),
        )
    val received = mutableListOf<List<Any?>>()
    val unrecorded =
        UnrecordedNodeContext(
            site = "community",
            purpose = "SITE_READ",
            approvedSources = mapOf("ro_pg" to inc),
            deadlineNanos = deadline,
            admitted = admittedFlag::get,
            cancelled = { false },
            nanoClock = clock::get,
        )
    val ctx =
        NodeExecutionContext(
            executionId = execId,
            staging = mockk(relaxed = true),
            handle = handle,
            values = RunContext.of(if (parameterized) mapOf("p_id" to 1) else emptyMap()),
            warnings = WarningSink(),
            resultTtlSeconds = 60L,
            renderBudgetChars = 1_000_000L,
            stagingMaxMemoryMb = 16L,
            tempdbDialect = Dialect.H2,
            userId = UUID.randomUUID(),
            rootExecutionId = execId,
            directSink = DirectResultSink { _, rows -> received.addAll(rows) },
            workspaceId = workspaceId,
            unrecorded = unrecorded,
        )
    try {
        executeAndAssertBoundary(runner, dqlNode, ctx, dropPoint, cause)
        handle.registeredStatements shouldBe 0
    } finally {
        cancelReg.deregister(execId)
    }
    return probe to received
}

private suspend fun executeAndAssertBoundary(
    runner: NodeRunner,
    node: ExecutableNode,
    ctx: NodeExecutionContext,
    dropPoint: LifespanDropPoint?,
    cause: LifespanDropCause?,
) {
    when {
        dropPoint == null -> {
            runner.run(node, ctx, Instant.now()).rowsOut shouldBe 1L
        }

        cause == LifespanDropCause.ADMISSION_LOST -> {
            shouldThrow<UnrecordedExecutionException.AdmissionRefused> { runner.run(node, ctx, Instant.now()) }
        }

        else -> {
            shouldThrow<UnrecordedExecutionException.DeadlineExpired> { runner.run(node, ctx, Instant.now()) }
        }
    }
}

@Suppress("LongParameterList")
private suspend fun verifyNestedChildRetryAfterRefusal(
    workspaceId: UUID,
    inc: UUID,
    ds: Datasource,
    dqlNode: ExecutableNode,
    repo: PipelineRepository,
    makePipelineNode: () -> ExecutableNode,
    makeCtx: (DirectResultSink) -> NodeExecutionContext,
) {
    val nestedExecutor = mockk<PipelineExecutor>()
    val nestedAttempts = AtomicInteger(0)
    coEvery { nestedExecutor.executeUnrecorded(any()) } coAnswers {
        val req = firstArg<UnrecordedExecuteRequest>()
        val attempt = nestedAttempts.incrementAndGet()
        if (attempt == 1) {
            val (probe, _) =
                runUnrecordedDatasourceCase(
                    workspaceId,
                    inc,
                    ds,
                    dqlNode,
                    parameterized = true,
                    dropPoint = LifespanDropPoint.AFTER_REGISTER,
                    cause = LifespanDropCause.ADMISSION_LOST,
                )
            probe.executeCount.get() shouldBe 0
            throw UnrecordedExecutionException.AdmissionRefused()
        }
        val (_, rows) = runUnrecordedDatasourceCase(workspaceId, inc, ds, dqlNode, false, null, null)
        req.directSink.accept(listOf(ColumnSchema("v", LogicalType.INTEGER)), rows.asSequence())
        UnrecordedExecutionResult(durationMs = 1L, rowsDelivered = rows.size.toLong())
    }
    val nestedRunner = UnrecordedPipelineRunner(repo, maxCompositionDepth = 4, executorFactory = { nestedExecutor })
    val nestedRows = mutableListOf<List<Any?>>()
    shouldThrow<UnrecordedExecutionException.AdmissionRefused> {
        nestedRunner.run(makePipelineNode(), makeCtx(DirectResultSink { _, r -> nestedRows.addAll(r) }))
    }
    nestedRows shouldBe emptyList()
    nestedRunner.run(makePipelineNode(), makeCtx(DirectResultSink { _, r -> nestedRows.addAll(r) })).rowsOut shouldBe 1L
    nestedRows.size shouldBe 1
}

private suspend fun verifyRecordedDatasourceUnchanged(
    workspaceId: UUID,
    ds: Datasource,
    dqlNode: ExecutableNode,
) {
    for (parameterized in listOf(true, false)) {
        val execId = UUID.randomUUID()
        val cancelReg = InMemoryCancellationRegistry()
        val handle = cancelReg.register(execId)
        val recProbe = JdbcBoundaryProbe(dropPoint = null, onDrop = {}, handle = handle)
        val recPool = mockk<ConnectionPool>(relaxed = true)
        every { recPool.leaseConnection() } returns recProbe.newConnection()
        val recRegistry = mockk<DatasourceRegistry>(relaxed = true)
        every { recRegistry.getVisible("ro_pg", workspaceId) } returns ds
        every { recRegistry.poolFor(ds) } returns recPool
        val recTemplate = mockk<TemplateEngine>(relaxed = true)
        every { recTemplate.render(any(), any(), any()) } returns
            if (parameterized) "SELECT :p_id AS v" else "SELECT 1 AS v"
        val recRunner =
            NodeRunner(
                templateEngine = recTemplate,
                datasourceRegistry = recRegistry,
                writebackRunner = mockk(relaxed = true),
                resultStore = mockk(relaxed = true),
                config = ExecutorConfig(),
            )
        val recRows = mutableListOf<List<Any?>>()
        val recCtx =
            NodeExecutionContext(
                executionId = execId,
                staging = mockk(relaxed = true),
                handle = handle,
                values = RunContext.of(if (parameterized) mapOf("p_id" to 1) else emptyMap()),
                warnings = WarningSink(),
                resultTtlSeconds = 60L,
                renderBudgetChars = 1_000_000L,
                stagingMaxMemoryMb = 16L,
                tempdbDialect = Dialect.H2,
                userId = UUID.randomUUID(),
                rootExecutionId = execId,
                directSink = DirectResultSink { _, rows -> recRows.addAll(rows) },
                workspaceId = workspaceId,
                unrecorded = null,
            )
        try {
            recRunner.run(dqlNode, recCtx, Instant.now()).rowsOut shouldBe 1L
            recProbe.executeCount.get() shouldBe 1
            recProbe.statementCloseCount.get() shouldBe 1
            recProbe.connectionCloseCount.get() shouldBe 1
            recRows.size shouldBe 1
        } finally {
            cancelReg.deregister(execId)
        }
    }
}

private fun tempdbBoundaryCases(): Pair<ExecutableNode, List<Pair<ExecutableNode, String>>> {
    val cursorNode =
        ExecutableNode("t_cur", "cur", NodeType.DQL, NodeSource.Tempdb, TemplateRef("t", 1), NodeOutput.Caller, emptySet(), null, null)
    val ctasNode =
        ExecutableNode(
            "t_ctas",
            "ctas",
            NodeType.DQL,
            NodeSource.Tempdb,
            TemplateRef("t", 1),
            NodeOutput.Tempdb("staged_t"),
            emptySet(),
            null,
            null,
        )
    val ddlNode =
        ExecutableNode("t_ddl", "ddl", NodeType.DDL, NodeSource.Tempdb, TemplateRef("t", 1), null, emptySet(), null, null)
    val updNode =
        ExecutableNode(
            id = "t_upd",
            description = "upd",
            type = NodeType.DML,
            source = NodeSource.Tempdb,
            template = TemplateRef("t", 1),
            output = NodeOutput.Discard,
            dependsOn = emptySet(),
            pipeline = null,
            parameters = null,
            dml = DmlSpec(operation = DmlOperation.UPDATE, key = null, input = null),
        )
    val insNode =
        ExecutableNode(
            id = "t_ins",
            description = "ins",
            type = NodeType.DML,
            source = NodeSource.Tempdb,
            template = TemplateRef("t", 1),
            output = NodeOutput.Discard,
            dependsOn = emptySet(),
            pipeline = null,
            parameters = null,
            dml =
                DmlSpec(
                    operation = DmlOperation.INSERT,
                    input = DmlInput(parameters = listOf("label")),
                    key = DmlKey(column = "id", type = "INTEGER"),
                    scalarParameters = mapOf("label" to Parameter(type = LogicalType.STRING)),
                ),
        )
    val cases =
        listOf(
            cursorNode to "SELECT :p_id AS v",
            cursorNode to "SELECT 1 AS v",
            ctasNode to "SELECT :p_id AS v",
            ddlNode to "CREATE TABLE t_x (id INT)",
            updNode to "UPDATE t_x SET id = :p_id",
            insNode to "INSERT INTO t_x (label) VALUES (:label)",
        )
    return ctasNode to cases
}

private suspend fun verifyTempdbJdbcBoundaries(workspaceId: UUID) {
    val templateEngine = mockk<TemplateEngine>(relaxed = true)
    val runner =
        NodeRunner(
            templateEngine = templateEngine,
            datasourceRegistry = mockk(relaxed = true),
            writebackRunner = mockk(relaxed = true),
            resultStore = mockk(relaxed = true),
            config = ExecutorConfig(),
        )
    val (ctasNode, cases) = tempdbBoundaryCases()
    for ((node, sql) in cases) {
        for (cause in LifespanDropCause.entries) {
            val before = runTempdbCase(workspaceId, runner, templateEngine, node, sql, LifespanDropPoint.BEFORE_PREPARE, cause)
            before.prepareOrCreateCount.get() shouldBe 0
            before.executeCount.get() shouldBe 0

            val afterReg = runTempdbCase(workspaceId, runner, templateEngine, node, sql, LifespanDropPoint.AFTER_REGISTER, cause)
            afterReg.registeredAtQueryTimeoutRead.get() shouldBe 1
            afterReg.executeCount.get() shouldBe 0
            afterReg.statementCloseCount.get() shouldBe 1
        }
    }
    val countProbe =
        runTempdbCase(
            workspaceId,
            runner,
            templateEngine,
            ctasNode,
            "SELECT 1 AS v",
            LifespanDropPoint.DURING_PREPARE,
            LifespanDropCause.ADMISSION_LOST,
            dropOnSecondStatement = true,
        )
    countProbe.executeCount.get() shouldBe 1
    countProbe.statementCloseCount.get() shouldBe 2
}

@Suppress("LongParameterList", "LongMethod")
private suspend fun runTempdbCase(
    workspaceId: UUID,
    runner: NodeRunner,
    templateEngine: TemplateEngine,
    node: ExecutableNode,
    sql: String,
    dropPoint: LifespanDropPoint,
    cause: LifespanDropCause,
    dropOnSecondStatement: Boolean = false,
): JdbcBoundaryProbe {
    val execId = UUID.randomUUID()
    val cancelReg = InMemoryCancellationRegistry()
    val handle = cancelReg.register(execId)
    val admittedFlag = AtomicBoolean(true)
    val clock = AtomicLong(1_000_000_000L)
    val deadline = 2_000_000_000L
    val stmtsCreated = AtomicInteger(0)
    val trigger = {
        when (cause) {
            LifespanDropCause.ADMISSION_LOST -> admittedFlag.set(false)
            LifespanDropCause.DEADLINE_EXPIRED -> clock.set(deadline + 1L)
        }
    }
    val probe =
        JdbcBoundaryProbe(
            dropPoint = if (dropOnSecondStatement) null else dropPoint,
            onDrop = trigger,
            handle = handle,
        )
    val baseConn = probe.newConnection()
    val wrappedConn =
        if (!dropOnSecondStatement) {
            baseConn
        } else {
            java.lang.reflect.Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, args ->
                if (method.name == "createStatement" && stmtsCreated.incrementAndGet() >= 2) trigger()
                method.invoke(baseConn, *(args ?: emptyArray()))
            } as Connection
        }
    val staging = mockk<Staging>(relaxed = true)
    coEvery { staging.withConnection<Any?>(any()) } coAnswers {
        val block = firstArg<suspend (Connection) -> Any?>()
        if (dropPoint == LifespanDropPoint.BEFORE_PREPARE && !dropOnSecondStatement) trigger()
        block(wrappedConn)
    }
    coEvery { staging.stats() } returns StagingStats(tableCount = 1, totalRows = 1L, memoryUsedBytes = 64L)
    every { templateEngine.render(any(), any(), any()) } returns sql
    val unrecorded =
        UnrecordedNodeContext(
            site = "community",
            purpose = "SITE_READ",
            approvedSources = emptyMap(),
            deadlineNanos = deadline,
            admitted = admittedFlag::get,
            cancelled = { false },
            nanoClock = clock::get,
        )
    val ctx =
        NodeExecutionContext(
            executionId = execId,
            staging = staging,
            handle = handle,
            values = RunContext.of(mapOf("p_id" to 1, "label" to "ok")),
            warnings = WarningSink(),
            resultTtlSeconds = 60L,
            renderBudgetChars = 1_000_000L,
            stagingMaxMemoryMb = 16L,
            tempdbDialect = Dialect.H2,
            userId = UUID.randomUUID(),
            rootExecutionId = execId,
            directSink = DirectResultSink { _, _ -> },
            workspaceId = workspaceId,
            unrecorded = unrecorded,
        )
    try {
        executeAndAssertBoundary(runner, node, ctx, dropPoint, cause)
        handle.registeredStatements shouldBe 0
    } finally {
        cancelReg.deregister(execId)
    }
    return probe
}
