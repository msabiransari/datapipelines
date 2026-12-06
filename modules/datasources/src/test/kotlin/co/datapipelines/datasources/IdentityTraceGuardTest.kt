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
 * #1135 r4 F3 — the in-process H2 driver's own trace. A registered H2 URL may carry `TRACE_LEVEL_FILE` or
 * `TRACE_LEVEL_SYSTEM_OUT`: the pool's admin bootstrap applies them to the DATABASE when it opens it, and the restricted
 * session URL the pool then opens with omits them ([co.datapipelines.datasources.pooling.H2InProcessPool]). H2 writes
 * the trace to its file or to standard output directly, outside any logger an application appender governs: at level 3
 * every JDBC call with its bound values, and at level 1 — the file default of a persistent database — every error's
 * text, which quotes a value a conversion failed on.
 *
 * Each traced destination is a positive control first (an ordinary value reaches the trace, so the trace is live and
 * read), then the guard: a statement carrying an [IdentityBind] writes no identity marker to it and is refused. An
 * untraced database — in memory, or persistent with `TRACE_LEVEL_FILE=0` — runs the same identity-bearing statement and
 * returns the real value.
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
        val lease = leaseOver(url)
        val traceFile = scratch.resolve("${file.fileName}.trace.db")
        run(lease, url, "PLAIN-H2-7e1") shouldBe Result.success("PLAIN-H2-7e1")
        withClue("positive control: the trace file is live and holds the ordinary value") {
            traceFile.readText() shouldContain "PLAIN-H2-7e1"
        }
        val identity = run(lease, url, IdentityBind("IDENTITY-H2-3f9"))
        withClue("the identity never reaches the driver's trace") { readIfPresent(traceFile) shouldNotContain "IDENTITY-H2-3f9" }
        refused(identity)
    }

    @Test
    fun `the default file trace of a persistent database quotes a failed conversion - the identity never reaches it`() {
        val file = scratch.resolve("default-${UUID.randomUUID().toString().take(8)}")
        val url = "jdbc:h2:file:$file"
        val lease = leaseOver(url)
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
    fun `a persistent database whose file trace is off runs the identity-bearing statement and returns its real value`() {
        val file = scratch.resolve("quiet-${UUID.randomUUID().toString().take(8)}")
        val url = "jdbc:h2:file:$file;TRACE_LEVEL_FILE=0"
        run(leaseOver(url), url, IdentityBind("IDENTITY-H2-9b7")) shouldBe Result.success("IDENTITY-H2-9b7")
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
                val lease = leaseOver(url)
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

    @Test
    fun `an untraced database runs the identity-bearing statement and returns its real value`() {
        val url = "jdbc:h2:mem:plain_${UUID.randomUUID().toString().replace("-", "")};DB_CLOSE_DELAY=-1"
        run(leaseOver(url), url, IdentityBind("IDENTITY-H2-0a1")) shouldBe Result.success("IDENTITY-H2-0a1")
    }

    private fun refused(result: Result<String>) {
        val failure = result.exceptionOrNull()
        withClue("the identity-bearing statement is refused on a traced database: $failure") {
            failure.shouldBeInstanceOf<SqlProbeExecutionException>()
            (failure.cause as SQLException).sqlState shouldBe TRACED_REFUSAL_STATE
        }
    }

    private fun leaseOver(url: String): ReadOnlyStatementLease {
        val pool = ConnectionPoolManager.buildHikariPool(h2(url)).also { pools += it }
        val registry = mockk<DatasourceRegistry>().also { every { it.poolFor(any()) } returns pool }
        return ReadOnlyStatementLease(registry)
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
        const val TRACED_REFUSAL_STATE = "0A000"

        /** A statement whose bound text fails its integer conversion: H2's error text quotes the value. */
        const val CONVERTS = "SELECT CAST(CAST(? AS INTEGER) AS VARCHAR) AS v"
    }
}
