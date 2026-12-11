package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties

/**
 * What a location in a lake's `dialect.attach` may be (datasources.md §4.1, #1229): a path or a URL,
 * never a word the engine reads as a storage type. The rule is asked at save and again when the pool is
 * built, because those statements run in the pool's own setup, where the author-SQL guard never looks.
 *
 * The engine rule the check mirrors is pinned here on the raw driver, with a type name nothing provides.
 */
class LakeAttachLocationTest {
    @TempDir
    lateinit var scratch: Path

    private val lake = DialectAdapters.forDialect(Dialect.LAKE)

    @ParameterizedTest
    @ValueSource(
        strings = [
            "rds:x", "RDS:x", "arn:aws:rds:us-east-1:123456789012:db:x", "redshift:x", "athena:x",
            "sqlite:x.db", "file:x.db", "zz_q:x.db", "12:x.db", "zz_q:/x.db", "zz_q:",
        ],
    )
    fun `a location that names a storage type is refused at save and when the pool is built`(location: String) {
        val row = lakeRow("ok=/abs/a.db, bad=$location")
        // At save: one error, on the key, that does not repeat the location.
        val error = DatasourceValidator().validate(row, isCreate = true).errors.single()
        error.field shouldBe "properties.dialect.attach"
        error.code shouldBe DatasourceErrorCodes.PROPERTIES_INVALID
        error.message shouldContain "a file path or an s3://"
        error.message shouldNotContain location
        // A row stored before the rule: no statement is generated, and the pool does not open.
        listOf<() -> Any>({ lake.connectionInit(row) }, { ConnectionPoolManager.buildHikariPool(row) }).forEach { open ->
            val refusal = shouldThrow<DatapipelinesException> { open() }
            refusal.code shouldBe DatasourceErrorCodes.PROPERTIES_INVALID
            refusal.message.orEmpty() shouldContain "properties.dialect.attach"
            refusal.message.orEmpty() shouldNotContain location
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/abs/a.db", "rel/a.db", "c:a.db", "/d/a:b.db", "file:///abs/a.db", "s3://bucket/a.duckdb",
            "https://host/a.duckdb", "duckdb:/abs/a.db", "iceberg:/abs/dir", "DuckDB:/abs/a.db",
        ],
    )
    fun `a path or a URL is admitted at save and becomes one ATTACH`(location: String) {
        val row = lakeRow("a1=$location")
        DatasourceValidator().validate(row, isCreate = true).errors.shouldBeEmpty()
        lake.connectionInit(row) shouldContain "ATTACH '$location' AS \"a1\" (READ_ONLY)"
    }

    @Test
    fun `the engine reads two or more word characters and a colon as a storage type, and nothing else`() {
        rawEngine().use { raw ->
            listOf("zz_q:b.db", "zz_q:/b.db", "ZZ_Q:b.db").forEach { location ->
                withClue(location) { shouldThrow<SQLException> { raw.attach(location) }.message.orEmpty() shouldContain EXTENSION_FILE }
            }
            // One letter and a colon is a path: read-only, the engine looks for a FILE of that name and finds none.
            shouldThrow<SQLException> { raw.attach("c:x.db", "(READ_ONLY)") }.message.orEmpty().let { missing ->
                missing shouldContain "c:x.db"
                missing shouldContain "database does not exist"
            }
            // A colon after a slash is a path too: the file is created and attached.
            scratch.resolve("d").toFile().mkdirs()
            raw.attach("$scratch/d/a:b.db")
            scratch.resolve("d/a:b.db").toFile().isFile shouldBe true
        }
    }

    @ParameterizedTest
    @EnumSource(Dialect::class, names = ["DUCKDB", "LAKE"])
    fun `a jdbc_url whose database path names a storage type does not open a pool`(dialect: Dialect) {
        // No add-on is loaded when the driver opens the database, so the type resolves to nothing.
        val row =
            Datasource(
                name = "door",
                displayName = "Door",
                dialect = dialect,
                jdbcUrl = "jdbc:duckdb:zz_q:b.db",
                credentialKind = CredentialKind.NONE,
            )
        val failure =
            shouldThrow<Exception> { ConnectionPoolManager.buildHikariPool(row).use { pool -> pool.leaseConnection().close() } }
        // Either way the engine took the word for an add-on: an embedded DUCKDB loads none, a lake finds no file.
        generateSequence<Throwable>(failure) { it.cause }.joinToString { it.message.orEmpty() } shouldContain
            if (dialect == Dialect.DUCKDB) "Loading external extensions is disabled through configuration" else EXTENSION_FILE
    }

    private fun lakeRow(attach: String) =
        Datasource(
            name = "lake_ds",
            displayName = "Lake",
            dialect = Dialect.LAKE,
            jdbcUrl = "jdbc:duckdb::memory:",
            credentialKind = CredentialKind.NONE,
            properties = DatasourceProperties(dialect = mapOf("attach" to attach)),
        )

    /** The lake's own open properties; its extension directory is empty, so a named type finds no file. */
    private fun rawEngine(): Connection =
        DriverManager.getConnection(
            "jdbc:duckdb:",
            Properties().apply {
                lake.defaultProperties.forEach { (key, value) -> setProperty(key, value) }
                setProperty("extension_directory", scratch.resolve("extensions").toString())
            },
        )

    private fun Connection.attach(
        location: String,
        options: String = "",
    ) {
        createStatement().use { it.execute("ATTACH '$location' AS dp_location $options") }
    }

    private companion object {
        const val EXTENSION_FILE = "zz_q.duckdb_extension"
    }
}
