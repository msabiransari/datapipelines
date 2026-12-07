package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.sql.SQLException
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * #1135 r5 F3 — the owner's ruling of 2026-12-06: H2 never receives the end user's id. H2 writes its driver trace itself
 * (a database file's `.trace.db`, or standard output), outside any logger an application appender governs, and whether a
 * database traces depends on how it was opened. So the lease refuses every translated statement that carries an
 * [IdentityBind] on H2 BEFORE it leases a connection, prepares or binds — on every H2 form, traced or quiet.
 *
 * Each traced destination is a positive control first: an ordinary statement on the same datasource runs and its value
 * reaches the trace, so the trace is live and read. Then the guard: the identity-bearing statement is refused with
 * SQLState `0A000`, writes no marker to the trace, and the pool is never asked for a connection. The quiet forms (memory,
 * and a persistent database with `TRACE_LEVEL_FILE=0`) ran the identity on the r4 tip; they are refused now too. The
 * network forms (`tcp:`, `ssl:`) need no server: the refusal happens before the pool is built.
 */
class IdentityTraceGuardTest {
    private val scratch = Files.createTempDirectory("dp-h2-trace")
    private val pools = mutableListOf<ConnectionPool>()

    @AfterEach
    fun close() = pools.forEach { runCatching { it.close() } }

    @Test
    fun `a debug file trace receives an ordinary value but never the identity`() {
        val file = scratch.resolve("traced-${UUID.randomUUID().toString().take(8)}")
        val url = "jdbc:h2:file:$file;TRACE_LEVEL_FILE=3"
        val (lease, registry) = leaseOver(url)
        val traceFile = scratch.resolve("${file.fileName}.trace.db")
        run(lease, url, "PLAIN-H2-7e1") shouldBe Result.success("PLAIN-H2-7e1")
        withClue("positive control: the trace file is live and holds the ordinary value") {
            traceFile.readText() shouldContain "PLAIN-H2-7e1"
        }
        val identity = run(lease, url, IdentityBind("IDENTITY-H2-3f9"))
        withClue("the identity never reaches the driver's trace") { readIfPresent(traceFile) shouldNotContain "IDENTITY-H2-3f9" }
        refused(identity)
        verify(exactly = 1) { registry.poolFor(any()) }
    }

    @Test
    fun `the default file trace of a persistent database quotes a failed conversion - the identity never reaches it`() {
        val file = scratch.resolve("default-${UUID.randomUUID().toString().take(8)}")
        val url = "jdbc:h2:file:$file"
        val (lease, _) = leaseOver(url)
        val traceFile = scratch.resolve("${file.fileName}.trace.db")
        withClue("positive control: an ordinary value that fails its conversion is written to the default trace") {
            run(lease, url, "PLAIN-H2-2d6", CONVERTS).isFailure shouldBe true
            readIfPresent(traceFile) shouldContain "PLAIN-H2-2d6"
        }
        val identity = run(lease, url, IdentityBind("IDENTITY-H2-6e5"), CONVERTS)
        withClue("the identity never reaches the driver's trace") { readIfPresent(traceFile) shouldNotContain "IDENTITY-H2-6e5" }
        refused(identity)
    }

    @Test
    fun `a standard-output trace receives an ordinary value but never the identity`() {
        val url = "jdbc:h2:mem:traced_${UUID.randomUUID().toString().replace("-", "")};DB_CLOSE_DELAY=-1;TRACE_LEVEL_SYSTEM_OUT=3"
        val captured = ByteArrayOutputStream()
        val original = System.out
        // H2 holds the stream it found when the database opened: the pool must be built while the capture is installed.
        System.setOut(PrintStream(captured, true))
        val identity =
            try {
                val (lease, _) = leaseOver(url)
                run(lease, url, "PLAIN-H2-5b2") shouldBe Result.success("PLAIN-H2-5b2")
                run(lease, url, IdentityBind("IDENTITY-H2-8c4"))
            } finally {
                System.setOut(original)
            }
        val out = captured.toString()
        withClue("positive control: the standard-output trace is live and holds the ordinary value") { out shouldContain "PLAIN-H2-5b2" }
        withClue("the identity never reaches the driver's standard-output trace") { out shouldNotContain "IDENTITY-H2-8c4" }
        refused(identity)
    }

    /** The two forms that ran the identity on the r4 tip, with the ordinary statement still running on the same pool. */
    @Test
    fun `a quiet persistent database and an in-memory database refuse the identity and still run an ordinary statement`() {
        val quiet = "jdbc:h2:file:${scratch.resolve("quiet-${UUID.randomUUID().toString().take(8)}")};TRACE_LEVEL_FILE=0"
        val memory = "jdbc:h2:mem:plain_${UUID.randomUUID().toString().replace("-", "")};DB_CLOSE_DELAY=-1"
        listOf(quiet, memory).forEach { url ->
            val (lease, registry) = leaseOver(url)
            withClue("positive control on $url: an ordinary statement runs") {
                run(lease, url, "PLAIN-H2-4c0") shouldBe Result.success("PLAIN-H2-4c0")
            }
            withClue("the identity-bearing statement on $url") { refused(run(lease, url, IdentityBind("IDENTITY-H2-9b7"))) }
            withClue("only the ordinary statement asked for a connection on $url") { verify(exactly = 1) { registry.poolFor(any()) } }
        }
    }

    /**
     * Every other registered H2 form — a bare path and the network client forms — is refused before the pool is built:
     * no server is needed, and a registry that would hand out a connection is never asked. A datasource whose URL is H2
     * while its dialect field says otherwise is refused too (a registration the dialect does not describe).
     */
    @Test
    fun `bare-path and network H2 forms, and an H2 URL under another dialect, are refused before any connection is leased`() {
        val urls =
            listOf(
                "jdbc:h2:${scratch.resolve("bare")}",
                "jdbc:h2:tcp://localhost:1/~/identity;TRACE_LEVEL_FILE=0",
                "jdbc:h2:ssl://localhost:1/~/identity",
            )
        urls.forEach { url ->
            val registry = mockk<DatasourceRegistry>()
            withClue(url) { refused(run(ReadOnlyStatementLease(registry), url, IdentityBind("IDENTITY-H2-1aa"))) }
            verify(exactly = 0) { registry.poolFor(any()) }
        }
        val disguised = mockk<DatasourceRegistry>()
        val outcome =
            runCatching {
                ReadOnlyStatementLease(disguised).open(
                    h2("jdbc:h2:mem:x").copy(dialect = Dialect.POSTGRES),
                    "SELECT CAST(? AS VARCHAR) AS v",
                    listOf(IdentityBind("IDENTITY-H2-2bb")),
                    10,
                    5,
                )
            }
        refused(outcome.map { "" })
        verify(exactly = 0) { disguised.poolFor(any()) }
    }

    private fun refused(result: Result<String>) {
        val failure = result.exceptionOrNull()
        withClue("the identity-bearing statement is refused on H2: $failure") {
            failure.shouldBeInstanceOf<SqlProbeExecutionException>()
            (failure.cause as SQLException).sqlState shouldBe REFUSAL_STATE
            failure.driverMessage shouldNotContain "IDENTITY"
        }
    }

    private fun leaseOver(url: String): Pair<ReadOnlyStatementLease, DatasourceRegistry> {
        val pool = ConnectionPoolManager.buildHikariPool(h2(url)).also { pools += it }
        val registry = mockk<DatasourceRegistry>().also { every { it.poolFor(any()) } returns pool }
        return ReadOnlyStatementLease(registry) to registry
    }

    private fun readIfPresent(path: java.nio.file.Path): String = if (path.exists()) path.readText() else ""

    private fun run(
        lease: ReadOnlyStatementLease,
        url: String,
        value: Any,
        sql: String = "SELECT CAST(? AS VARCHAR) AS v",
    ): Result<String> =
        runCatching {
            lease.open(h2(url), sql, listOf(value), 10, 5).use { statement ->
                statement.query { rows ->
                    rows.next()
                    rows.getString(1)
                }
            }
        }

    private fun h2(url: String) =
        Datasource(
            name = "h2-trace",
            displayName = "H2 trace",
            dialect = Dialect.H2,
            jdbcUrl = url,
            username = null,
            credentialKind = CredentialKind.NONE,
            secret = null,
            properties = DatasourceProperties(),
        )

    private companion object {
        /** The SQLState of the lease's own refusal (feature not supported): never a permission or connection family. */
        const val REFUSAL_STATE = "0A000"

        /** A statement whose bound text fails its integer conversion: H2's error text quotes the value. */
        const val CONVERTS = "SELECT CAST(CAST(? AS INTEGER) AS VARCHAR) AS v"
    }
}
