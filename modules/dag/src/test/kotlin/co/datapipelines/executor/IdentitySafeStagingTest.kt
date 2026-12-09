package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * The 2026-12-08 ruling (#1124 r10): an H2 staging table accepts the end user's id like any
 * other value — from a source cursor and from a composed row — and each staged table reads back
 * the exact value. The executor hands nodes the staging engine itself; the refusal wrapper this
 * suite used to pin is gone, and ordinary database errors and resource cleanup remain the
 * engine's own contract (its own suites keep those).
 *
 * The file keeps the wrapper suite's name so the history of the refusal it pinned stays
 * greppable; its subject is now the staging acceptance itself.
 */
class IdentitySafeStagingTest {
    @Test
    fun `H2 staging accepts the identity in both a source cursor and composed rows`() {
        runBlocking {
            val identity = IdentityBind("IDENTITY-H2-STAGING-7e0")
            Fixtures.stagingFactory().create(UUID.randomUUID()).use { staging ->
                val columns = listOf(ColumnSchema("viewer", LogicalType.STRING, nullable = false))

                staging.stageRows("composed", columns, sequenceOf(listOf(identity.value))).rowsStaged shouldBe 1
                staging.withQuery("""SELECT viewer FROM "composed" """) { rs ->
                    rs.next()
                    rs.getString(1)
                } shouldBe identity.value

                // A local in-memory JDBC cursor, not SharedPostgres: the PregateGuardInventoryTest
                // guard (module-structure §5.21) forbids test sources reading another module's
                // Postgres fixture, and this test only needs A cursor with a named VARCHAR
                // column — the engine under test is H2 staging regardless of cursor origin.
                val url = "jdbc:h2:mem:identity_cursor_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
                DriverManager.getConnection(url, "sa", "").use { connection ->
                    connection.prepareStatement("SELECT CAST(? AS VARCHAR) AS viewer").use { statement ->
                        statement.setString(1, identity.value)
                        statement.executeQuery().use { cursor ->
                            staging.stage(cursor, "source_rows", Dialect.POSTGRES)
                        }
                    }
                }
                staging.withQuery("""SELECT viewer FROM "source_rows" """) { rs ->
                    rs.next()
                    rs.getString(1)
                } shouldBe identity.value
            }
        }
    }
}
