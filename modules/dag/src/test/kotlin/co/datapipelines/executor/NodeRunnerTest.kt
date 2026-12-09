package co.datapipelines.executor

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.LakeBrokenTable
import co.datapipelines.datasources.ManagedLakeTable
import co.datapipelines.datasources.pooling.ManagedLakeGeneration
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.WriteMode
import co.datapipelines.staging.Staging
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.templates.TemplateRenderException
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `NodeRunner` against real H2 databases — one standing in for an external datasource, one the
 * real per-execution tempdb (dag-executor.md §6, §14 "unit tests for executeNode").
 *
 * Every code path §14 lists: DQL with each output (tempdb / caller / datasource), DML, DDL;
 * success; template failure; connection failure; query failure; write-back failure.
 */
@Suppress("LargeClass") // one runner contract over one H2 fixture pair; the managed-lake CONNECT cases share it (#818b)
class NodeRunnerTest {
    private val executionId = UUID.randomUUID()
    private val staging: Staging = Fixtures.stagingFactory().create(executionId)
    private val handle = InMemoryCancellationRegistry().register(executionId)
    private val warnings = WarningSink()

    @AfterEach
    fun tearDown() = staging.close()

    /**
     * The 2026-12-08 ruling (#1124 r10): a supported query executes with its bound id even when
     * the driver can trace it. Both shapes the old refusal covered — an H2 registration and a
     * Postgres-labeled one over the same H2 subprotocol — now run inside the existing identity
     * scope, and each staged table reads back the exact synthetic id. The run without an id
     * stays the control, and its pool lease still closes.
     */
    @Test
    fun `a supported query executes with its bound id even when the driver can trace it`() {
        runBlocking {
            val source = h2Datasource("identity_bound", emptyList())
            val marker = "IDENTITY-H2-SOURCE-ef2"
            val ctx = context(values = mapOf("viewer" to marker))
            val sql = "SELECT CAST(:viewer AS VARCHAR) AS who"
            listOf(
                source,
                source.copy(dialect = Dialect.POSTGRES),
            ).forEachIndexed { index, registration ->
                val node =
                    ExecutableNode.from(
                        Fixtures.node("identity_$index", source = source.name, output = NodeOutput.Tempdb("stg_who_$index")),
                    )
                val registry = FakeDatasourceRegistry(mapOf(source.name to registration))
                val result = runner(sql, registry).run(node, ctx.copy(endUserIdentity = IdentityBind(marker)))
                result.status shouldBe NodeStatus.SUCCESS
                result.rowsOut shouldBe 1
                staging.withQuery("""SELECT who FROM "stg_who_$index" """) { rs ->
                    rs.next()
                    rs.getString(1)
                } shouldBe marker
            }

            val registry = FakeDatasourceRegistry(mapOf(source.name to source))
            val plain =
                ExecutableNode.from(
                    Fixtures.node("identity_plain", source = source.name, output = NodeOutput.Tempdb("stg_who_plain")),
                )
            runner(sql, registry).run(plain, ctx).rowsOut shouldBe 1
            registry.leased.get() shouldBe 1
            registry.closed.get() shouldBe 1
        }
    }

    @Test
    fun `DQL from a datasource stages into tempdb through the SOURCE dialect`() =
        runBlocking<Unit> {
            val ddl = listOf("CREATE TABLE orders (id INT, total DECIMAL(10,2))", "INSERT INTO orders VALUES (1, 9.99), (2, 1.50)")
            val source = h2Datasource("orders", ddl)
            val runner = runner(sql = "SELECT id, total FROM orders", registry = FakeDatasourceRegistry(mapOf("orders" to source)))
            val node = Fixtures.node("stage_orders", source = "orders", output = NodeOutput.Tempdb("stg_orders"))

            val result = runner.run(ExecutableNode.from(node), context())

            result.rowsOut shouldBe 2
            result.status shouldBe NodeStatus.SUCCESS
            staging.withQuery("""SELECT COUNT(*) FROM "stg_orders" """) { rs ->
                rs.next()
                rs.getInt(1)
            } shouldBe 2
        }

    @Test
    fun `DQL to the caller materializes into the result store and returns its key`() =
        runBlocking<Unit> {
            val source = h2Datasource("rep", listOf("CREATE TABLE rep (n INT)", "INSERT INTO rep VALUES (7)"))
            val store = InMemoryResultStore()
            val runner =
                runner(
                    sql = "SELECT n FROM rep",
                    registry = FakeDatasourceRegistry(mapOf("rep" to source)),
                    resultStore = store,
                )

            val result = runner.run(ExecutableNode.from(Fixtures.node("caller", source = "rep")), context())

            val key = result.callerResultRef.shouldNotBeNull()
            result.rowsOut shouldBe 1
            store.describe(key).shouldNotBeNull().firstPage shouldBe listOf(listOf(7))
        }

    @Test
    fun `a datasource caller node with a direct sink streams to it and never touches the result store`() =
        runBlocking<Unit> {
            // Design §4.2 `direct` delivery: the child execution's caller ResultSet goes straight
            // to the parent's in-process consumer; nothing is materialized into Redis.
            val source =
                h2Datasource(
                    "dsink",
                    listOf("CREATE TABLE t (n INT, s VARCHAR)", "INSERT INTO t VALUES (1, 'a'), (2, 'b')"),
                )
            val store = mockk<ResultStore>()
            val runner =
                runner(
                    sql = "SELECT n, s FROM t",
                    registry = FakeDatasourceRegistry(mapOf("dsink" to source)),
                    resultStore = store,
                )
            val sink = RecordingSink()

            val result = runner.run(ExecutableNode.from(Fixtures.node("caller", source = "dsink")), context(directSink = sink))

            result.callerResultRef.shouldBeNull()
            result.rowsOut shouldBe 2
            sink.schema.shouldNotBeNull().map { it.name } shouldBe listOf("n", "s")
            sink.rows shouldBe listOf(listOf(1, "a"), listOf(2, "b"))
            coVerify(exactly = 0) { store.materialize(any(), any(), any(), any()) }
            coVerify(exactly = 0) { store.materializeRows(any(), any(), any(), any()) }
        }

    @Test
    fun `a tempdb caller node with a direct sink streams to it and never touches the result store`() =
        runBlocking<Unit> {
            staging.execute("""CREATE TABLE "seed" (n INT)""")
            staging.execute("""INSERT INTO "seed" VALUES (1), (2), (3)""")
            val store = mockk<ResultStore>()
            val runner = runner(sql = """SELECT n FROM "seed" WHERE n > 1""", resultStore = store)
            val sink = RecordingSink()

            val result = runner.run(ExecutableNode.from(Fixtures.node("caller")), context(directSink = sink))

            result.callerResultRef.shouldBeNull()
            result.rowsOut shouldBe 2
            sink.rows shouldBe listOf(listOf(2), listOf(3))
            coVerify(exactly = 0) { store.materialize(any(), any(), any(), any()) }
        }

    @Test
    fun `DQL from tempdb to tempdb runs as CREATE TABLE AS and stays inside the staging lock`() =
        runBlocking<Unit> {
            staging.execute("""CREATE TABLE "seed" (n INT)""")
            staging.execute("""INSERT INTO "seed" VALUES (1), (2), (3)""")
            val runner = runner(sql = """SELECT n FROM "seed" WHERE n > 1""")
            val node = Fixtures.node("derive", output = NodeOutput.Tempdb("derived"))

            runner.run(ExecutableNode.from(node), context()).rowsOut shouldBe 2

            staging.withQuery("""SELECT COUNT(*) FROM "derived" """) { rs ->
                rs.next()
                rs.getInt(1)
            } shouldBe 2
        }

    @Test
    fun `DML reports affected rows and DDL reports zero`() =
        runBlocking<Unit> {
            staging.execute("""CREATE TABLE "acc" (n INT)""")
            val dml = runner(sql = """INSERT INTO "acc" VALUES (1), (2)""")
            val ddl = runner(sql = """CREATE TABLE "made" (n INT)""")

            dml.run(ExecutableNode.from(Fixtures.node("ins", type = NodeType.DML)), context()).rowsOut shouldBe 2
            ddl.run(ExecutableNode.from(Fixtures.node("ddl", type = NodeType.DDL)), context()).rowsOut shouldBe 0
        }

    @Test
    fun `write-back streams into the target datasource and replaces on REPLACE`() =
        runBlocking<Unit> {
            val source = h2Datasource("src", listOf("CREATE TABLE src (n INT)", "INSERT INTO src VALUES (1), (2)"))
            val target = h2Datasource("tgt", listOf("CREATE TABLE tgt (n INT)", "INSERT INTO tgt VALUES (99)"))
            val registry = FakeDatasourceRegistry(mapOf("src" to source, "tgt" to target))
            val runner = runner(sql = "SELECT n FROM src", registry = registry)
            val node = Fixtures.node("wb", source = "src", output = NodeOutput.Datasource("tgt", "tgt", WriteMode.REPLACE))

            runner.run(ExecutableNode.from(node), context()).rowsOut shouldBe 2

            DriverManager.getConnection(target.jdbcUrl, "sa", "").use { connection ->
                connection.createStatement().use { statement ->
                    val rs = statement.executeQuery("SELECT COUNT(*), SUM(n) FROM tgt")
                    rs.next()
                    rs.getInt(1) shouldBe 2
                    rs.getInt(2) shouldBe 3
                }
            }
        }

    @Test
    fun `an upper-folded write-back target is reported as writeback_target_missing`() =
        runBlocking<Unit> {
            // Author DDL `CREATE TABLE tgt` in an upper-folding dialect stores `TGT`; write-back
            // quotes `"tgt"` per staging §4.5 and cannot match it. The contract under test is that
            // this surfaces as the actionable catalogued code, never as a silent no-op.
            val source = h2Datasource("srcU", listOf("CREATE TABLE srcU (n INT)", "INSERT INTO srcU VALUES (1)"))
            val target = upperFoldingH2Datasource("tgtU", listOf("CREATE TABLE tgt (n INT)"))
            val registry = FakeDatasourceRegistry(mapOf("srcU" to source, "tgtU" to target))
            val runner = runner(sql = "SELECT n FROM srcU", registry = registry)
            val node = Fixtures.node("wb", source = "srcU", output = NodeOutput.Datasource("tgtU", "tgt", WriteMode.REPLACE))

            failureOf(runner, node).code shouldBe PipelineErrorCodes.Node.WRITEBACK_TARGET_MISSING
        }

    @Test
    fun `a missing write-back target is writeback_target_missing`() =
        runBlocking<Unit> {
            val source = h2Datasource("src2", listOf("CREATE TABLE src2 (n INT)", "INSERT INTO src2 VALUES (1)"))
            val target = h2Datasource("tgt2", listOf("CREATE TABLE present (n INT)"))
            val registry = FakeDatasourceRegistry(mapOf("src2" to source, "tgt2" to target))
            val runner = runner(sql = "SELECT n FROM src2", registry = registry)
            val node = Fixtures.node("wb", source = "src2", output = NodeOutput.Datasource("tgt2", "absent", WriteMode.APPEND))

            failureOf(runner, node).code shouldBe PipelineErrorCodes.Node.WRITEBACK_TARGET_MISSING
        }

    @Test
    fun `a template render failure keeps the engine's own code`() =
        runBlocking<Unit> {
            val engine = mockk<TemplateEngine>()
            every { engine.render(any(), any(), any()) } throws
                TemplateRenderException("undefined variable: x", TemplateRef("test/t", 1))
            val runner = runnerWith(engine)

            failureOf(runner, Fixtures.node("render")).code shouldBe PipelineErrorCodes.Node.TEMPLATE_RENDER_FAILED
        }

    @Test
    fun `an unregistered datasource is datasource_not_found`() =
        runBlocking<Unit> {
            val runner = runner(sql = "SELECT 1")

            failureOf(runner, Fixtures.node("missing", source = "ghost")).code shouldBe
                PipelineErrorCodes.Node.DATASOURCE_NOT_FOUND
        }

    // ------------------------------- readonly backstop (workspaces §6 layer 2a, D10)

    @Test
    fun `a DML node sourcing a readonly datasource fails datasource_readonly before connecting`() =
        runBlocking<Unit> {
            val source = h2Datasource("ro", listOf("CREATE TABLE t (n INT)")).copy(isReadonly = true)
            val registry = FakeDatasourceRegistry(mapOf("ro" to source))
            val runner = runner(sql = "INSERT INTO t VALUES (1)", registry = registry)

            val error = failureOf(runner, Fixtures.node("dml", type = NodeType.DML, source = "ro"))

            error.code shouldBe PipelineErrorCodes.Node.DATASOURCE_READONLY
            error.details["datasource"] shouldBe "ro"
            error.details["node_type"] shouldBe "DML"
            // The refusal happens before a connection is leased — no pool traffic for a refused write.
            registry.leased.get() shouldBe 0
        }

    @Test
    fun `a DDL node sourcing a readonly datasource fails datasource_readonly`() =
        runBlocking<Unit> {
            val source = h2Datasource("roD", listOf("CREATE TABLE t (n INT)")).copy(isReadonly = true)
            val registry = FakeDatasourceRegistry(mapOf("roD" to source))
            val runner = runner(sql = "CREATE TABLE made (n INT)", registry = registry)

            failureOf(runner, Fixtures.node("ddl", type = NodeType.DDL, source = "roD")).code shouldBe
                PipelineErrorCodes.Node.DATASOURCE_READONLY
        }

    @Test
    fun `a readonly flag flipped after the save is caught by the LIVE read, not the cached one (D10)`() =
        runBlocking<Unit> {
            // get() serves the pre-flip (writable) entry the save validated against; getLive()
            // serves the post-flip row — the shape of a DB-level flag flip the metadata cache
            // has not seen. The backstop must act on the live one or the flip window ships the write.
            val writable = h2Datasource("flipped", listOf("CREATE TABLE t (n INT)"))
            val registry =
                FakeDatasourceRegistry(
                    datasources = mapOf("flipped" to writable),
                    liveEntries = mapOf("flipped" to writable.copy(isReadonly = true)),
                )
            val runner = runner(sql = "INSERT INTO t VALUES (1)", registry = registry)

            failureOf(runner, Fixtures.node("dml", type = NodeType.DML, source = "flipped")).code shouldBe
                PipelineErrorCodes.Node.DATASOURCE_READONLY
        }

    @Test
    fun `DQL reads from a readonly datasource are untouched by the backstop`() =
        runBlocking<Unit> {
            val source =
                h2Datasource("roq", listOf("CREATE TABLE q (n INT)", "INSERT INTO q VALUES (1)"))
                    .copy(isReadonly = true)
            val registry = FakeDatasourceRegistry(mapOf("roq" to source))
            val runner = runner(sql = "SELECT n FROM q", registry = registry)

            runner
                .run(ExecutableNode.from(Fixtures.node("read", source = "roq")), context())
                .rowsOut shouldBe 1
        }

    // ------------------------------- lake table availability (109 §A, datasources.md §8C.2)

    /** An in-memory LAKE datasource — the refusal under test fires at CONNECT, before any lease. */
    private fun lakeDatasource(name: String) = Datasource(name = name, displayName = name, dialect = Dialect.LAKE, jdbcUrl = "jdbc:duckdb:")

    @Test
    fun `a node referencing a broken lake table fails lake_table_unavailable before connecting`() =
        runBlocking<Unit> {
            val broken =
                LakeBrokenTable(
                    listOf("nyc", "mobility"),
                    "hvfhv_trips",
                    "IO Error: No files found that match the pattern 's3://b/t/pickup_date=*/part-*.parquet'",
                )
            val registry =
                FakeDatasourceRegistry(
                    mapOf("lakeds" to lakeDatasource("lakeds")),
                    brokenLakeTables = mapOf("lakeds" to listOf(broken)),
                )
            val runner = runner(sql = "SELECT count(*) FROM nyc.mobility.hvfhv_trips", registry = registry)

            val error = failureOf(runner, Fixtures.node("read", source = "lakeds"))

            assertAll(
                { error.code shouldBe PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE },
                { error.details["table"] shouldBe "nyc.mobility.hvfhv_trips" },
                { error.details["last_error"].toString().contains("No files found") shouldBe true },
                // The refusal leases no connection — the check is a registry read, not a probe.
                { registry.leased.get() shouldBe 0 },
            )
        }

    @Test
    fun `a bare reference under the single-namespace search-path rule resolves to the broken table`() =
        runBlocking<Unit> {
            val broken = LakeBrokenTable(listOf("nyc"), "zones", "the file is not Parquet")
            val registry =
                FakeDatasourceRegistry(
                    mapOf("lakeds2" to lakeDatasource("lakeds2")),
                    brokenLakeTables = mapOf("lakeds2" to listOf(broken)),
                )
            val runner = runner(sql = "SELECT count(*) FROM zones", registry = registry)

            failureOf(runner, Fixtures.node("read", source = "lakeds2")).code shouldBe
                PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE
        }

    @Test
    fun `a similarly-named healthy table is not refused - the match is token-bounded, not substring`() =
        runBlocking<Unit> {
            val broken = LakeBrokenTable(listOf("nyc", "mobility"), "trips", "boom")
            val registry =
                FakeDatasourceRegistry(
                    mapOf("lakeds3" to lakeDatasource("lakeds3")),
                    brokenLakeTables = mapOf("lakeds3" to listOf(broken)),
                )
            // `trips_2024` is NOT `trips`: the node passes the availability check and proceeds
            // to the real (in-memory DuckDB) connect, whose catalog error is the ENGINE's —
            // the honest diagnosis, not this round's refusal.
            val runner = runner(sql = "SELECT count(*) FROM trips_2024", registry = registry)

            failureOf(runner, Fixtures.node("read", source = "lakeds3")).code shouldNotBe
                PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE
        }

    // ------------------------------- managed lake: unavailable tables (#818, record §10)

    @Test
    fun `a node naming an archived managed table fails lake_table_unavailable at connect, with the reason`() =
        runBlocking<Unit> {
            val registry =
                FakeDatasourceRegistry(
                    mapOf("lake" to lakeDatasource("lake")),
                    managedGenerations = mapOf("lake" to generation("lake", managedTable("lake", "orders", status = "archived"))),
                )
            val runner = runner(sql = "SELECT count(*) FROM lake.sales.orders", registry = registry)

            val error = failureOf(runner, Fixtures.node("read", source = "lake"))

            assertAll(
                { error.code shouldBe PipelineErrorCodes.Lake.TABLE_UNAVAILABLE },
                { error.details["table"] shouldBe "lake.sales.orders" },
                { error.details["reason"] shouldBe "status archived" },
                { error.details["datasource"] shouldBe "lake" },
                // Judged on the pool's generation before the lease: no connection was leased.
                { registry.leased.get() shouldBe 0 },
            )
        }

    @Test
    fun `quoted and bare spellings of an unavailable managed table are refused, a longer name is not`() =
        runBlocking<Unit> {
            val registry =
                FakeDatasourceRegistry(
                    mapOf("lake2" to lakeDatasource("lake2")),
                    managedGenerations = mapOf("lake2" to generation("lake2", managedTable("lake", "orders", status = "purged"))),
                )
            listOf("SELECT * FROM \"lake\".\"sales\".\"orders\"", "SELECT * FROM orders", "SELECT * FROM \"orders\"").forEach { sql ->
                withClue(sql) {
                    failureOf(runner(sql = sql, registry = registry), Fixtures.node("read", source = "lake2")).code shouldBe
                        PipelineErrorCodes.Lake.TABLE_UNAVAILABLE
                }
            }
            failureOf(
                runner(sql = "SELECT * FROM orders_v2", registry = registry),
                Fixtures.node("read", source = "lake2"),
            ).code shouldNotBe
                PipelineErrorCodes.Lake.TABLE_UNAVAILABLE
        }

    @Test
    fun `a deprecated managed table the generation serves is not refused - #818b B`() =
        runBlocking<Unit> {
            val registry =
                FakeDatasourceRegistry(
                    mapOf("lake3" to lakeDatasource("lake3")),
                    managedGenerations =
                        mapOf(
                            "lake3" to generation("lake3", managedTable("lake3", "orders", status = "deprecated", deprecated = "use v2")),
                        ),
                )

            // No refusal: the node reaches the in-memory engine, whose own error (no such view here) is not this check's.
            failureOf(runner(sql = "SELECT count(*) FROM lake3.sales.orders", registry = registry), Fixtures.node("read", source = "lake3"))
                .code shouldNotBe PipelineErrorCodes.Lake.TABLE_UNAVAILABLE
            registry.leased.get() shouldBe 1
        }

    private fun generation(
        lake: String,
        vararg tables: ManagedLakeTable,
    ) = ManagedLakeGeneration(lake, tables.toList())

    private fun managedTable(
        lake: String,
        name: String,
        status: String,
        deprecated: String? = null,
    ) = ManagedLakeTable(
        namespace = listOf(lake, "sales"),
        name = name,
        format = "iceberg",
        metadataLocation = "s3://dp-lake/sales/$name/metadata/00001-a.metadata.json",
        status = status,
        deprecationMessage = deprecated,
    )

    // ------------ fail-closed semantics (044 F2/F3): the backstop's null/throw cases are REFUSALS

    @Test
    fun `a datasource soft-deleted out of band after the save refuses the DML - fail-closed (044 F2)`() =
        runBlocking<Unit> {
            // `is_deleted = TRUE` by manual SQL — the exact D10 channel the backstop exists for.
            // The cached view ([FakeDatasourceRegistry]'s `datasources`) still serves the row the
            // save validated against; the LIVE view (`liveEntries`) is empty. "I could not read
            // the row" must never read as "there is no restriction" — the fail-open shape 020
            // shipped, where a warm cache entry plus a warm pool silently executed the write.
            val writable = h2Datasource("gone", listOf("CREATE TABLE t (n INT)"))
            val registry =
                FakeDatasourceRegistry(
                    datasources = mapOf("gone" to writable),
                    liveEntries = emptyMap(),
                )
            val runner = runner(sql = "INSERT INTO t VALUES (1)", registry = registry)

            failureOf(runner, Fixtures.node("dml", type = NodeType.DML, source = "gone")).code shouldBe
                PipelineErrorCodes.Node.DATASOURCE_NOT_FOUND
        }

    @Test
    fun `a write-back target soft-deleted out of band is refused, not written (044 F2)`() =
        runBlocking<Unit> {
            val source = h2Datasource("wsrc2", listOf("CREATE TABLE s (n INT)", "INSERT INTO s VALUES (1)"))
            val target = h2Datasource("goneT", listOf("CREATE TABLE tgt (n INT)"))
            val registry =
                FakeDatasourceRegistry(
                    datasources = mapOf("wsrc2" to source, "goneT" to target),
                    liveEntries = mapOf("wsrc2" to source),
                )
            val runner = runner(sql = "SELECT n FROM s", registry = registry)

            failureOf(
                runner,
                Fixtures.node("wb_gone", source = "wsrc2", output = NodeOutput.Datasource("goneT", "tgt", WriteMode.APPEND)),
            ).code shouldBe PipelineErrorCodes.Node.DATASOURCE_NOT_FOUND

            // And nothing landed while refusing: the target table is still empty.
            DriverManager.getConnection(target.jdbcUrl, target.username, "").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM tgt").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBe 0
                    }
                }
            }
        }

    @Test
    fun `a metadata-db failure during the live readonly read refuses the write - naming the metadata db, not the target (044 F3)`() =
        runBlocking<Unit> {
            // The TARGET datasource is healthy; the METADATA database is down. The refusal must
            // say so — 020's shape surfaced this as `datasource_connection_failed` blaming the
            // healthy target (write-back path: `writeback_failed`), sending the operator to the
            // wrong database.
            val writable = h2Datasource("healthy", listOf("CREATE TABLE t (n INT)"))
            val registry =
                FakeDatasourceRegistry(
                    datasources = mapOf("healthy" to writable),
                    liveReadFailure = IllegalStateException("connection refused"),
                )
            val runner = runner(sql = "INSERT INTO t VALUES (1)", registry = registry)

            val error = failureOf(runner, Fixtures.node("dml", type = NodeType.DML, source = "healthy"))
            error.code shouldBe PipelineErrorCodes.Execution.ABORTED
            error.message shouldContain "metadata"
        }

    @Test
    fun `a write-back naming a readonly datasource fails datasource_readonly`() =
        runBlocking<Unit> {
            val source = h2Datasource("wsrc", listOf("CREATE TABLE s (n INT)", "INSERT INTO s VALUES (1)"))
            val target = h2Datasource("wtgt", listOf("CREATE TABLE tgt (n INT)")).copy(isReadonly = true)
            val registry = FakeDatasourceRegistry(mapOf("wsrc" to source, "wtgt" to target))
            val runner = runner(sql = "SELECT n FROM s", registry = registry)
            val node = Fixtures.node("wb", source = "wsrc", output = NodeOutput.Datasource("wtgt", "tgt", WriteMode.APPEND))

            failureOf(runner, node).code shouldBe PipelineErrorCodes.Node.DATASOURCE_READONLY
        }

    @Test
    fun `a readonly write-back target is refused at CONNECT - before the source query runs (044 F9)`() =
        runBlocking<Unit> {
            // The pre-check mirrors the DML/DDL check's placement: during a flip window the old
            // shape ran the full source SELECT and only then refused in the write-back shell —
            // a wasted long query per attempt. Observable as: no connection is ever leased from
            // the SOURCE pool.
            val source = h2Datasource("wsrc3", listOf("CREATE TABLE s (n INT)", "INSERT INTO s VALUES (1)"))
            val target = h2Datasource("wtgt3", listOf("CREATE TABLE tgt (n INT)")).copy(isReadonly = true)
            val registry = FakeDatasourceRegistry(mapOf("wsrc3" to source, "wtgt3" to target))
            val runner = runner(sql = "SELECT n FROM s", registry = registry)

            val error =
                failureOf(
                    runner,
                    Fixtures.node("wb_early", source = "wsrc3", output = NodeOutput.Datasource("wtgt3", "tgt", WriteMode.APPEND)),
                )

            error.code shouldBe PipelineErrorCodes.Node.DATASOURCE_READONLY
            error.details["datasource"] shouldBe "wtgt3"
            error.details["table"] shouldBe "tgt"
            registry.leased.get() shouldBe 0
        }

    @Test
    fun `an unreachable datasource is datasource_connection_failed`() =
        runBlocking<Unit> {
            val broken =
                Datasource(
                    name = "broken",
                    displayName = "broken",
                    dialect = Dialect.H2,
                    jdbcUrl = "jdbc:h2:mem:never;IFEXISTS=TRUE",
                    username = "sa",
                )
            val runner = runner(sql = "SELECT 1", registry = FakeDatasourceRegistry(mapOf("broken" to broken)))

            failureOf(runner, Fixtures.node("conn", source = "broken")).code shouldBe
                PipelineErrorCodes.Node.DATASOURCE_CONNECTION_FAILED
        }

    @Test
    fun `bad SQL against a datasource is query_execution_failed`() =
        runBlocking<Unit> {
            val source = h2Datasource("q", listOf("CREATE TABLE q (n INT)"))
            val runner = runner(sql = "SELECT nope FROM q", registry = FakeDatasourceRegistry(mapOf("q" to source)))

            failureOf(runner, Fixtures.node("bad", source = "q")).code shouldBe
                PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED
        }

    @Test
    fun `bad tempdb staging SQL is staging_failed`() =
        runBlocking<Unit> {
            val runner = runner(sql = "SELECT n FROM nothing_here")
            val node = Fixtures.node("stage", output = NodeOutput.Tempdb("out"))

            failureOf(runner, node).code shouldBe PipelineErrorCodes.Node.STAGING_FAILED
        }

    @Test
    fun `the per-execution render budget is passed to the engine, never the engine default`() =
        runBlocking<Unit> {
            val (engine, budgets) = Fixtures.templateEngine("SELECT 1 AS n")
            val runner = runnerWith(engine)

            runner.run(ExecutableNode.from(Fixtures.node("c")), context(renderBudget = 4096))

            budgets shouldBe listOf(4096L)
        }

    @Test
    fun `a PIPELINE node runs through the sub-pipeline runner, never through render or source resolution`() =
        runBlocking<Unit> {
            // Design §4.1: the dispatch happens BEFORE render/source — a PIPELINE node carries
            // neither a template nor a source, so reaching either would fail for the wrong reason.
            val engine = mockk<TemplateEngine>()
            val expected = NodeResult.of("child", 7, Instant.now())
            val registry = FakeDatasourceRegistry(emptyMap())
            val runner =
                NodeRunner(
                    engine,
                    registry,
                    JdbcWritebackRunner(registry),
                    InMemoryResultStore(),
                    ExecutorConfig(),
                    subPipelineRunner = SubPipelineRunner { _, _ -> expected },
                )

            val result = runner.run(ExecutableNode.from(Fixtures.node("child", type = NodeType.PIPELINE, source = "")), context())

            result shouldBe expected
            verify(exactly = 0) { engine.render(any(), any(), any()) }
        }

    @Test
    fun `a PIPELINE node without a wired sub-pipeline runner fails with child_execution_failed`() =
        runBlocking<Unit> {
            val runner = runner(sql = "SELECT 1")

            val thrown =
                shouldThrow<DatapipelinesException> {
                    runner.run(ExecutableNode.from(Fixtures.node("child", type = NodeType.PIPELINE, source = "")), context())
                }

            thrown.code shouldBe PipelineErrorCodes.Node.CHILD_EXECUTION_FAILED
            thrown.details["node"] shouldBe "child"
        }

    // -------------------------------------------- bound `:name` parameters (042)

    @Test
    fun `a datasource DQL node binds a named parameter and returns only its row`() =
        runBlocking<Unit> {
            val source =
                h2Datasource(
                    "b1",
                    listOf("CREATE TABLE people (id INT, name VARCHAR)", "INSERT INTO people VALUES (1, 'ada'), (2, 'grace')"),
                )
            val runner = runner(sql = "SELECT id FROM people WHERE name = :who", registry = FakeDatasourceRegistry(mapOf("b1" to source)))

            val result =
                runner.run(
                    ExecutableNode.from(Fixtures.node("q", source = "b1")),
                    context(values = mapOf("who" to "grace")),
                )
            result.rowsOut shouldBe 1
        }

    @Test
    fun `a tempdb DQL cursor binds a named parameter`() =
        runBlocking<Unit> {
            staging.execute("""CREATE TABLE "seed" (n INT)""")
            staging.execute("""INSERT INTO "seed" VALUES (1), (2), (3)""")
            val store = InMemoryResultStore()
            val runner = runner(sql = """SELECT n FROM "seed" WHERE n = :n""", resultStore = store)

            val result = runner.run(ExecutableNode.from(Fixtures.node("caller")), context(values = mapOf("n" to 2)))

            store.describe(result.callerResultRef.shouldNotBeNull()).shouldNotBeNull().firstPage shouldBe listOf(listOf(2))
        }

    @Test
    fun `a tempdb CTAS node binds a named parameter into the assembled statement`() =
        runBlocking<Unit> {
            staging.execute("""CREATE TABLE "seed" (n INT)""")
            staging.execute("""INSERT INTO "seed" VALUES (1), (2), (3)""")
            val runner = runner(sql = """SELECT n FROM "seed" WHERE n = :n""")
            val node = Fixtures.node("derive", output = NodeOutput.Tempdb("derived_b"))

            runner.run(ExecutableNode.from(node), context(values = mapOf("n" to 2))).rowsOut shouldBe 1

            staging.withQuery("""SELECT n FROM "derived_b" """) { rs ->
                rs.next()
                rs.getInt(1)
            } shouldBe 2
        }

    @Test
    fun `a tempdb DML node binds a named parameter`() =
        runBlocking<Unit> {
            staging.execute("""CREATE TABLE "acc" (v INT)""")
            val runner = runner(sql = """INSERT INTO "acc" (v) VALUES (:v)""")

            val result =
                runner.run(
                    ExecutableNode.from(Fixtures.node("ins", type = NodeType.DML)),
                    context(values = mapOf("v" to 5)),
                )
            result.rowsOut shouldBe 1

            staging.withQuery("""SELECT v FROM "acc" """) { rs ->
                rs.next()
                rs.getInt(1)
            } shouldBe 5
        }

    @Test
    fun `a datasource DML node binds a named parameter`() =
        runBlocking<Unit> {
            val source =
                h2Datasource(
                    "b2",
                    listOf(
                        "CREATE TABLE people (id INT, name VARCHAR)",
                        "INSERT INTO people VALUES (1, 'ada'), (2, 'grace')",
                    ),
                )
            val runner =
                runner(
                    sql = "UPDATE people SET name = 'renamed' WHERE id = :id",
                    registry = FakeDatasourceRegistry(mapOf("b2" to source)),
                )

            val result =
                runner.run(
                    ExecutableNode.from(Fixtures.node("upd", type = NodeType.DML, source = "b2")),
                    context(values = mapOf("id" to 1)),
                )
            result.rowsOut shouldBe 1
        }

    @Test
    fun `a datasource DDL node binds a named parameter instead of silently stopping`() =
        runBlocking<Unit> {
            val source =
                h2Datasource(
                    "b3",
                    listOf("CREATE TABLE people (id INT, name VARCHAR)", "INSERT INTO people VALUES (1, 'ada'), (2, 'grace')"),
                )
            val registry = FakeDatasourceRegistry(mapOf("b3" to source))
            val runner = runner(sql = "CREATE TABLE made_b AS SELECT id FROM people WHERE id = :id", registry = registry)

            val result =
                runner.run(
                    ExecutableNode.from(Fixtures.node("ddl", type = NodeType.DDL, source = "b3")),
                    context(values = mapOf("id" to 2)),
                )
            result.rowsOut shouldBe 0

            DriverManager.getConnection(source.jdbcUrl, "sa", "").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT id FROM made_b").use { rs ->
                        rs.next()
                        rs.getInt(1) shouldBe 2
                    }
                }
            }
        }

    @Test
    fun `a named parameter the context does not declare fails loudly before connecting`() =
        runBlocking<Unit> {
            // The registry is EMPTY: reaching it would be datasource_not_found, so the
            // `sql_parameter_missing` verdict proves the gate fired during render/translation,
            // before any connection was leased (042 C2).
            val runner = runner(sql = "SELECT 1 WHERE x = :ghost")

            shouldThrow<NodeFailedSignal> {
                runner.run(ExecutableNode.from(Fixtures.node("q", source = "nowhere")), context())
            }.error.code shouldBe PipelineErrorCodes.Node.SQL_PARAMETER_MISSING
        }

    @Test
    fun `bind-parameter SQL runs on a prepared statement registered with the handle and plain SQL does not`() =
        runBlocking<Unit> {
            val source = h2Datasource("b4", listOf("CREATE TABLE t (n INT)", "INSERT INTO t VALUES (1), (2)"))
            val registry = FakeDatasourceRegistry(mapOf("b4" to source))
            val boundRunner = runner(sql = "SELECT n FROM t WHERE n = :n", registry = registry)
            val plainRunner = runner(sql = "SELECT n FROM t", registry = registry)

            val boundHandle = RecordingCancellationHandle(handle)
            boundRunner.run(
                ExecutableNode.from(Fixtures.node("qb", source = "b4")),
                context(values = mapOf("n" to 1), handle = boundHandle),
            )
            boundHandle.statementTypes.map { it.simpleName } shouldBe listOf("JdbcPreparedStatement")

            val plainHandle = RecordingCancellationHandle(handle)
            plainRunner.run(
                ExecutableNode.from(Fixtures.node("qp", source = "b4")),
                context(handle = plainHandle),
            )
            plainHandle.statementTypes.map { it.simpleName } shouldBe listOf("JdbcStatement")
        }

    /** Records the class of every statement the runner registers — the 042 C3 assertion surface. */
    private class RecordingCancellationHandle(
        private val delegate: CancellationHandle,
    ) : CancellationHandle by delegate {
        val statementTypes = CopyOnWriteArrayList<Class<*>>()

        override suspend fun <T> withStatement(
            nodeId: String,
            stmt: java.sql.Statement,
            body: suspend () -> T,
        ): T {
            statementTypes += stmt.javaClass
            return delegate.withStatement(nodeId, stmt, body)
        }
    }

    // ------------------------------------------------------------------ helpers

    /** A runner over [engine] with no datasources — for the paths that fail before connecting. */
    private fun runnerWith(engine: TemplateEngine): NodeRunner {
        val empty = FakeDatasourceRegistry(emptyMap())
        return NodeRunner(engine, empty, JdbcWritebackRunner(empty), InMemoryResultStore(), ExecutorConfig())
    }

    private fun runner(
        sql: String,
        registry: FakeDatasourceRegistry = FakeDatasourceRegistry(emptyMap()),
        resultStore: ResultStore = InMemoryResultStore(),
        config: ExecutorConfig = ExecutorConfig(),
    ): NodeRunner {
        val (engine, _) = Fixtures.templateEngine(sql)
        return NodeRunner(engine, registry, JdbcWritebackRunner(registry), resultStore, config)
    }

    private fun context(
        renderBudget: Long = ExecutorConfig().renderOutputBudgetChars(),
        directSink: DirectResultSink? = null,
        values: Map<String, Any?> = emptyMap(),
        handle: CancellationHandle = this.handle,
    ): NodeExecutionContext =
        NodeExecutionContext(
            executionId = executionId,
            staging = staging,
            handle = handle,
            values = RunContext.of(values),
            warnings = warnings,
            resultTtlSeconds = 300,
            renderBudgetChars = renderBudget,
            stagingMaxMemoryMb = 1024,
            tempdbDialect = Dialect.H2,
            userId = UUID.randomUUID(),
            rootExecutionId = executionId,
            directSink = directSink,
            workspaceId = UUID.randomUUID(),
        )

    private suspend fun failureOf(
        runner: NodeRunner,
        node: co.datapipelines.pipeline.Node,
    ): MappedError = shouldThrow<NodeFailedSignal> { runner.run(ExecutableNode.from(node), context()) }.error
}
