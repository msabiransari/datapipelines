package co.datapipelines.integration

import co.datapipelines.integration.E2eSession.asSession
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Focused §A lifecycle witnesses on a live shared context (#1259):
 * 1. Pool-generation replacement across [E2eClean.beforeSeeding] while an earlier lease drains,
 *    followed by bounded closure (`<= 5 s`) of the retired `HikariConnectionPool` after release.
 * 2. Same-caller [E2eClean.cleanEpoch] invalidation in [WorkspaceIsolationIntegrationTest.ensureSeeded].
 */
class SharedContextLifecycleWitnessTest : SharedTwoProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    @Test
    fun `pool generation replaces synchronously across E2eClean reset while draining lease closes within bound`() {
        val dsName = "pool-gen-witness-${UUID.randomUUID().toString().take(8)}"
        val h2Url = "jdbc:h2:mem:${dsName.replace('-', '_')};DB_CLOSE_DELAY=-1"
        val adminId = UUID.randomUUID().toString()
        val adminEmail = "pool-witness-$dsName@e2e.test"
        seedSuperAdmin(adminId, adminEmail)

        val session = E2eSession.jwt(SharedApp.jwtSecret, adminId, adminEmail)
        createH2Datasource(session, dsName, h2Url)
        val savedRow = readDatasourceRow(dsName)

        val registryType = Class.forName("co.datapipelines.datasources.DatasourceRegistry")
        val datasourceType = Class.forName("co.datapipelines.datasources.Datasource")
        val poolType = Class.forName("co.datapipelines.datasources.pooling.ConnectionPool")
        val hikariPoolType = Class.forName("co.datapipelines.datasources.pooling.HikariConnectionPool")
        val registry = context.getBean(registryType)
        val getLive = registryType.getMethod("getLive", String::class.java)
        val poolFor = registryType.getMethod("poolFor", datasourceType)
        val reapRetiredPools = registryType.getMethod("reapRetiredPools")
        val leaseConnection = poolType.getMethod("leaseConnection")
        val isClosed = hikariPoolType.getMethod("isClosed")

        val ds1 = requireNotNull(getLive.invoke(registry, dsName)) { "saved datasource $dsName missing" }
        val pool1 = poolFor.invoke(registry, ds1)
        val conn1 = leaseConnection.invoke(pool1) as Connection
        try {
            // Truncate tables via E2eClean — its active shared-context hook runs reconcilePools() + reapRetiredPools().
            E2eClean.beforeSeeding()
            // Recreate the datasource via SQL (not DatasourceRegistry.save, which would independently retire the pool).
            seedSuperAdmin(adminId, adminEmail)
            reinsertDatasourceRow(savedRow, adminId)

            val ds2 = requireNotNull(getLive.invoke(registry, dsName)) { "recreated datasource $dsName missing" }
            val pool2 = poolFor.invoke(registry, ds2)
            val conn2 = leaseConnection.invoke(pool2) as Connection
            try {
                // Synchronous admission switch while conn1 is still leased.
                pool2 shouldNotBeSameInstanceAs pool1
            } finally {
                conn2.close()
            }
        } finally {
            conn1.close()
        }

        // Release complete: nudge reapRetiredPools and await HikariConnectionPool.isClosed within 5 s
        // without depending on reapRetiredPools's per-pass count (races with DatasourcePoolReaperScheduler).
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(POOL_CLOSE_BOUND_SECONDS)
        var closed = false
        while (System.nanoTime() < deadline) {
            reapRetiredPools.invoke(registry)
            if (isClosed.invoke(pool1) as Boolean) {
                closed = true
                break
            }
            Thread.sleep(POLL_SLEEP_MS)
        }
        closed shouldBe true
    }

    @Test
    fun `same-caller ensureSeeded re-seeds after E2eClean advances cleanEpoch`() {
        WorkspaceIsolationIntegrationTest.ensureSeeded(SameCallerWitness::class.java)
        countWorkspaces("acme", "globex") shouldBe 2

        val epochBefore = E2eClean.cleanEpoch
        E2eClean.beforeSeeding()
        (E2eClean.cleanEpoch > epochBefore) shouldBe true
        countWorkspaces("acme", "globex") shouldBe 0

        WorkspaceIsolationIntegrationTest.ensureSeeded(SameCallerWitness::class.java)
        countWorkspaces("acme", "globex") shouldBe 2
    }

    private object SameCallerWitness

    private data class SavedDatasourceRow(
        val name: String,
        val displayName: String,
        val dialect: String,
        val jdbcUrl: String,
        val username: String?,
        val credentialEncrypted: ByteArray?,
    )

    private fun seedSuperAdmin(
        userId: String,
        email: String,
    ) {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    SharedE2e.withHumanDirectory(
                        """
                        INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)
                        VALUES ('$userId', '$email', 'Witness Admin', 'google', 'sub-$userId', TRUE, TRUE)
                        ON CONFLICT (id) DO NOTHING
                        """.trimIndent(),
                    ),
                )
                st.execute(
                    """
                    INSERT INTO workspace_members (workspace_id, user_id, role)
                    VALUES ('defa0000-0000-0000-0000-000000000001', '$userId', 'workspace_admin')
                    ON CONFLICT DO NOTHING
                    """.trimIndent(),
                )
            }
        }
    }

    private fun createH2Datasource(
        session: String,
        name: String,
        jdbcUrl: String,
    ) {
        given()
            .port(port)
            .asSession(session)
            .contentType(ContentType.JSON)
            .body(
                """
                {
                  "name": "$name",
                  "display_name": "Pool Witness $name",
                  "dialect": "H2",
                  "jdbc_url": "$jdbcUrl",
                  "username": "sa",
                  "password": "sa"
                }
                """.trimIndent(),
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .statusCode(201)
    }

    private fun readDatasourceRow(name: String): SavedDatasourceRow {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn
                .prepareStatement(
                    "SELECT name, display_name, dialect, jdbc_url, username, credential_encrypted " +
                        "FROM datasources WHERE name = ?",
                ).use { ps ->
                    ps.setString(1, name)
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "datasource row $name not found" }
                        return SavedDatasourceRow(
                            name = rs.getString(1),
                            displayName = rs.getString(2),
                            dialect = rs.getString(3),
                            jdbcUrl = rs.getString(4),
                            username = rs.getString(5),
                            credentialEncrypted = rs.getBytes(6),
                        )
                    }
                }
        }
    }

    private fun reinsertDatasourceRow(
        row: SavedDatasourceRow,
        createdBy: String,
    ) {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted, created_by) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?::uuid)",
                ).use { ps ->
                    ps.setString(1, row.name)
                    ps.setString(2, row.displayName)
                    ps.setString(3, row.dialect)
                    ps.setString(4, row.jdbcUrl)
                    ps.setString(5, row.username)
                    ps.setBytes(6, row.credentialEncrypted)
                    ps.setString(7, createdBy)
                    ps.executeUpdate()
                }
        }
    }

    private fun countWorkspaces(vararg names: String): Int {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
            conn.createStatement().use { st ->
                val list = names.joinToString(", ") { "'$it'" }
                st.executeQuery("SELECT count(*) FROM workspaces WHERE name IN ($list)").use { rs ->
                    rs.next()
                    return rs.getInt(1)
                }
            }
        }
    }

    private companion object {
        const val POOL_CLOSE_BOUND_SECONDS = 5L
        const val POLL_SLEEP_MS = 25L
    }
}
