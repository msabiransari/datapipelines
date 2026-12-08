package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

class IdentitySafeStagingTest {
    @Test
    fun `H2 staging refuses the identity in both a source cursor and composed rows`() {
        runBlocking {
            val identity = IdentityBind("IDENTITY-H2-STAGING-7e0")
            val engine = Fixtures.stagingFactory().create(UUID.randomUUID())
            engine.use {
                val staging = IdentitySafeStaging(engine, identity)
                val columns = listOf(ColumnSchema("viewer", LogicalType.STRING, nullable = false))

                val rows =
                    shouldThrow<SQLException> {
                        staging.stageRows("composed", columns, sequenceOf(listOf(identity.value)))
                    }
                rows.sqlState shouldBe "0A000"

                // A local in-memory JDBC cursor, not SharedPostgres: the PregateGuardInventoryTest
                // guard (module-structure §5.21) forbids test sources reading another module's
                // Postgres fixture, and this test only needs A cursor with a named VARCHAR
                // column — the engine under test is H2 staging regardless of cursor origin.
                val url = "jdbc:h2:mem:identity_cursor_${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
                DriverManager.getConnection(url, "sa", "").use { connection ->
                    connection.prepareStatement("SELECT CAST(? AS VARCHAR) AS viewer").use { statement ->
                        statement.setString(1, identity.value)
                        statement.executeQuery().use { cursor ->
                            val refusal = shouldThrow<SQLException> { staging.stage(cursor, "source_rows", Dialect.POSTGRES) }
                            refusal.sqlState shouldBe "0A000"
                        }
                    }
                }

                engine.stats().tableCount shouldBe 0
                staging.stageRows("composed", columns, sequenceOf(listOf("ordinary"))).rowsStaged shouldBe 1
            }
        }
    }
}
