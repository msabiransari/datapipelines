package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityStatementScope
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.DriverManager
import java.sql.PreparedStatement
import kotlin.io.path.readText

/**
 * [SqlBindTranslator] — the wrapper's own contract, on top of the pinned jar behaviour
 * ([NamedParameterTranslationTest] pins spring-jdbc's parser; [ParameterBindingIntegrationTest]
 * drives the full node path end-to-end). What only this suite pins: the [SqlBindTranslator.BoundSql]
 * shape, the `sql_parameter_missing` refusal mapping, and the deliberate null binding —
 * the three places the wrapper's own code could drift while every other test stays green.
 */
class SqlBindTranslatorTest {
    @Test
    fun `sql without parameters passes through untouched`() {
        val bound = SqlBindTranslator.translate("SELECT 1", emptyMap())

        bound.sql shouldBe "SELECT 1"
        bound.originalSql shouldBe "SELECT 1"
        bound.hasBindParameters shouldBe false
    }

    @Test
    fun `named references become ordered positional placeholders and values`() {
        val bound =
            SqlBindTranslator.translate(
                "SELECT * FROM t WHERE a = :a AND b = :b",
                mapOf("a" to 1, "b" to "x"),
            )

        bound.sql shouldBe "SELECT * FROM t WHERE a = ? AND b = ?"
        bound.bindValues shouldBe listOf(1, "x")
        bound.hasBindParameters shouldBe true
        bound.originalSql shouldContain ":a"
    }

    @Test
    fun `a declared key with a null value binds null - the author's semantics, not a refusal`() {
        val bound =
            SqlBindTranslator.translate(
                "SELECT * FROM t WHERE x IS NOT DISTINCT FROM :opt",
                mapOf("opt" to null),
            )

        bound.bindValues shouldBe listOf(null)
        bound.hasBindParameters shouldBe true
    }

    @Test
    fun `a name the context does not declare is the loud refusal - never a silent null`() {
        val error =
            io.kotest.assertions.throwables.shouldThrow<DatapipelinesException> {
                SqlBindTranslator.translate("SELECT * FROM t WHERE a = :ghost", emptyMap())
            }

        error.code shouldBe co.datapipelines.pipeline.PipelineErrorCodes.Node.SQL_PARAMETER_MISSING
        error.message shouldContain "declare"
        error.message shouldContain ":name"
    }

    @Test
    fun `a reference inside a string literal is not a parameter`() {
        val bound =
            SqlBindTranslator.translate(
                """SELECT ':not_a_param' AS literal, :real FROM t""",
                mapOf("real" to 5),
            )

        bound.bindValues shouldBe listOf(5)
        // The literal survives verbatim — only the real reference was substituted.
        bound.sql shouldContain ":not_a_param"
        bound.sql shouldNotContain ":real"
    }

    @Test
    fun `bind puts the values on the statement positionally through the house path`() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        every { statement.setObject(any(), any()) } returns Unit

        SqlBindTranslator.bind(statement, listOf("first", 2))

        // StatementCreatorUtils routes a String through setString and the Int through
        // setObject — the house binding path, whatever statement method it picks.
        verify { statement.setString(1, "first") }
        verify { statement.setObject(2, 2) }
    }

    @Test
    fun `bind on an empty value list touches nothing`() {
        val statement = mockk<PreparedStatement>(relaxed = true)

        SqlBindTranslator.bind(statement, emptyList())

        verify(exactly = 0) { statement.setObject(any(), any()) }
    }

    @Test
    fun `a direct bind sets the identity value through the house path even inside the identity scope`() {
        val statement = mockk<PreparedStatement>(relaxed = true)
        // The statement carries an H2-flavored connection — the shape the r9 refusal inspected.
        // After the 2026-12-08 ruling the bind reads no driver metadata; the stub only models
        // the scenario, and the bind must succeed inside the identity scope anyway.
        val connection = mockk<Connection>()
        val metadata = mockk<DatabaseMetaData>()
        every { statement.connection } returns connection
        every { connection.metaData } returns metadata
        every { metadata.url } returns "jdbc:h2:mem:identity"
        val identity = IdentityBind("IDENTITY-DIRECT-H2-483")

        IdentityStatementScope.enterJdbc(identity).use {
            SqlBindTranslator.bind(statement, listOf("ordinary", identity.value))
        }

        // StatementCreatorUtils routes both values through setString positionally — the identity
        // value like any other, whatever the driver's own trace does with it.
        verify { statement.setString(1, "ordinary") }
        verify { statement.setString(2, identity.value) }
    }

    @Test
    fun `H2 driver trace records the identity bind and the query returns the exact bound id`(
        @TempDir dir: Path,
    ) {
        val identity = IdentityBind("IDENTITY-H2-TRACE-295")
        val ordinary = "ORDINARY-H2-TRACE-3b8"
        DriverManager.getConnection("jdbc:h2:file:${dir.resolve("trace")};TRACE_LEVEL_FILE=3", "sa", "").use { connection ->
            connection.prepareStatement("SELECT CAST(? AS VARCHAR)").use { statement ->
                IdentityStatementScope.enterJdbc(identity).use {
                    SqlBindTranslator.bind(statement, listOf(identity.value))
                    readSingleVarchar(statement, identity.value)
                }
                SqlBindTranslator.bind(statement, listOf(ordinary))
                readSingleVarchar(statement, ordinary)
            }
        }
        // TRACE_LEVEL_FILE=3 is the driver's own log — the tracing the ruling accepts, not the
        // platform's. Both binds ran and both landed in it; the exact id came back from the query.
        val trace = dir.resolve("trace.trace.db").readText()
        trace shouldContain identity.value
        trace shouldContain ordinary
    }

    /** Runs the prepared statement and reads back its one row's one VARCHAR column. */
    private fun readSingleVarchar(
        statement: PreparedStatement,
        expected: String,
    ) {
        statement.executeQuery().use {
            it.next() shouldBe true
            it.getString(1) shouldBe expected
        }
    }

    @Test
    fun `parameterNames lists the references in order, duplicates kept, literals ignored`() {
        SqlBindTranslator.parameterNames("INSERT INTO t (a, b, c) VALUES (:id, ':lit', :customer) -- :x\n, :id") shouldBe
            listOf("id", "customer", "id")
    }

    @Test
    fun `translateForRowScope binds row-only names as null and keeps declared values (#1034)`() {
        val bound = SqlBindTranslator.translateForRowScope("INSERT INTO t VALUES (:id, :customer, :run)", mapOf("run" to 7))

        bound.sql shouldNotContain ":"
        bound.bindValues shouldBe listOf(null, null, 7)
    }
}
