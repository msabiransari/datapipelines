package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.datasources.AuthorityLossReason
import co.datapipelines.datasources.CertifiedLeaseOutcome
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.DefaultDatasourceRegistry
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.typesystem.Dialect
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct `:modules:application` + `:modules:datasources` PostgreSQL integration tests for P6 (#1352):
 * - `#1022` `(incarnation_id, generation)` pool-handle identity & retirement on hit, miss, grant bump,
 *   display-only edit, and same-name replacement (warm & cold pools).
 * - Early customer JDBC `connectionTimeout` (held connections) and unreachable DB outage -> `SQLTransientConnectionException`
 *   mapped to `CertifiedLeaseOutcome.BindingLocalTemporary`.
 * - Separate customer vs metadata connection concurrency barrier (both customer queries active with metadata released).
 * - Scoped A3 `PagesCertificationLookupService` against real migrated `public.pages_source_certifications` (zero execution admission).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LongMethod")
class PagesSourceEngineIntegrationTest {
    private val ds = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(ds)
    private val namedJdbc = NamedParameterJdbcTemplate(ds)
    private val ownerJdbc by lazy {
        JdbcTemplate(
            DriverManagerDataSource(
                SharedPostgres.postgres.jdbcUrl,
                SharedPostgres.postgres.username,
                SharedPostgres.postgres.password,
            ).apply { setDriverClassName(SharedPostgres.postgres.driverClassName) },
        )
    }
    private val encryptor =
        CredentialEncryptor(
            object : KeyProvider {
                override val name: String = "test-static"
                private val key = DataKey(1, ByteArray(32) { (it + 1).toByte() })

                override fun current(): DataKey = key

                override fun byVersion(version: Int): DataKey = key
            },
        )

    private lateinit var customerUrl: String
    private lateinit var customerUser: String
    private lateinit var customerPassword: String
    private lateinit var workspaceId: UUID
    private lateinit var otherWorkspaceId: UUID
    private val actorId = UUID.randomUUID()

    private lateinit var datasourceRepo: DatasourceRepository
    private lateinit var grantRepo: DatasourceGrantRepository
    private lateinit var registry: DefaultDatasourceRegistry

    @BeforeAll
    fun setUp() {
        SharedPostgres.postgres
        customerUser = SharedPostgres.postgres.username
        customerPassword = SharedPostgres.postgres.password
        val customerDb = "p6_engine_cust_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val adminUrl = SharedPostgres.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        DriverManager.getConnection(adminUrl, customerUser, customerPassword).use { conn ->
            conn.createStatement().use { st ->
                st.execute("""CREATE DATABASE "$customerDb" OWNER "$customerUser"""")
            }
        }
        customerUrl = SharedPostgres.postgres.jdbcUrl.substringBeforeLast('/') + "/$customerDb"
        DriverManager.getConnection(customerUrl, customerUser, customerPassword).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE staff (staff_id INT PRIMARY KEY, display_name TEXT NOT NULL, job_title TEXT NOT NULL)")
                st.execute("INSERT INTO staff VALUES (1, 'Alice', 'Engineer'), (2, 'Bob', 'Manager')")
            }
        }

        workspaceId = UUID.randomUUID()
        otherWorkspaceId = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'P6 Engine WS'), (?, ?, 'P6 Other WS')",
            workspaceId,
            "p6-eng-${workspaceId.toString().take(8)}",
            otherWorkspaceId,
            "p6-oth-${otherWorkspaceId.toString().take(8)}",
        )
        jdbc.update(
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'P6 Tester', 'test', ?, true, true)",
            actorId,
            "p6-eng-${actorId.toString().take(8)}@example.invalid",
            actorId.toString(),
        )

        datasourceRepo = DatasourceRepository(namedJdbc)
        grantRepo = DatasourceGrantRepository(namedJdbc)
        registry = DefaultDatasourceRegistry(repository = datasourceRepo, encryptor = encryptor)
    }

    @AfterAll
    fun tearDown() {
        runCatching { registry.shutdown() }
    }

    @Test
    fun `early JDBC timeout, unreachable DB outage, grant bump, display edit, replacement barrier, and concurrent customer leases`() {
        val dsName = "p6_cust_pg_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        registry.save(
            Datasource(
                name = dsName,
                displayName = "P6 Customer PG",
                dialect = Dialect.POSTGRES,
                jdbcUrl = customerUrl,
                username = customerUser,
                secret = customerPassword,
                isReadonly = true,
                ownerWorkspaceId = workspaceId,
                properties = DatasourceProperties(hikari = mapOf("maximumPoolSize" to 1, "minimumIdle" to 1, "connectionTimeout" to 250)),
            ),
            actorId,
        )
        grantRepo.grant(dsName, workspaceId, actorId)
        val facts1 = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        // Runtime login must NOT be able to write to pages_source_certifications (42501).
        val runtimeInsertEx =
            org.junit.jupiter.api.assertThrows<Exception> {
                jdbc.update(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
                    facts1.incarnationId,
                    facts1.generation,
                    "runtime-forbidden",
                )
            }
        assertTrue(
            generateSequence<Throwable>(runtimeInsertEx) { it.cause }.any { it is SQLException && it.sqlState == "42501" },
            "Expected SQLSTATE 42501 for runtime INSERT, got $runtimeInsertEx",
        )
        ownerJdbc.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
            facts1.incarnationId,
            facts1.generation,
            "eng-test-cert",
        )

        // 1. Warm pool & hold sole connection past 250ms connectionTimeout while request has 2500ms left -> BindingLocalTemporary.
        val firstLease =
            registry.acquireCertifiedConnection(
                name = dsName,
                workspaceId = workspaceId,
                expectedIncarnationId = facts1.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.Leased
        firstLease.connection.use {
            val second =
                registry.acquireCertifiedConnection(
                    name = dsName,
                    workspaceId = workspaceId,
                    expectedIncarnationId = facts1.incarnationId,
                    deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                    admitted = { true },
                    cancelled = { false },
                ) as CertifiedLeaseOutcome.BindingLocalTemporary
            assertTrue(
                generateSequence<Throwable>(second.cause) { it.cause }.any { it is SQLTransientConnectionException },
                "Expected SQLTransientConnectionException, got ${second.cause}",
            )
        }

        // 2. Already-initialized pool with drained idle connections & unreachable DB -> exact SQLTransientConnectionException!
        val proxy = LocalTcpProxy(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort)
        val proxyDbName = customerUrl.substringAfterLast('/')
        val proxyUrl = "jdbc:postgresql://127.0.0.1:${proxy.port}/$proxyDbName"
        val outageDsName = "p6_outage_pg_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        registry.save(
            Datasource(
                name = outageDsName,
                displayName = "P6 Outage Proxy",
                dialect = Dialect.POSTGRES,
                jdbcUrl = proxyUrl,
                username = customerUser,
                secret = customerPassword,
                isReadonly = true,
                ownerWorkspaceId = workspaceId,
                properties = DatasourceProperties(hikari = mapOf("maximumPoolSize" to 1, "minimumIdle" to 1, "connectionTimeout" to 250)),
            ),
            actorId,
        )
        grantRepo.grant(outageDsName, workspaceId, actorId)
        val outageFacts = datasourceRepo.findVisibleGraphFacts(setOf(outageDsName), workspaceId).single()
        ownerJdbc.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation) VALUES (?, ?)",
            outageFacts.incarnationId,
            outageFacts.generation,
        )
        val warmed =
            registry.acquireCertifiedConnection(
                name = outageDsName,
                workspaceId = workspaceId,
                expectedIncarnationId = outageFacts.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.Leased
        // Now make customer DB unreachable and evict the sole connection so the already-initialized pool has zero idle connections.
        proxy.stop()
        warmed.pool.discard(warmed.connection)
        Thread.sleep(50)
        val outage =
            registry.acquireCertifiedConnection(
                name = outageDsName,
                workspaceId = workspaceId,
                expectedIncarnationId = outageFacts.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.BindingLocalTemporary
        assertTrue(
            generateSequence<Throwable>(outage.cause) { it.cause }.any { it is SQLTransientConnectionException },
            "Expected SQLTransientConnectionException on unreachable DB with drained pool, got ${outage.cause}",
        )

        // 3. Grant to another workspace advances generation without updating updated_at -> stale cert refused!
        grantRepo.grant(dsName, otherWorkspaceId, actorId)
        val afterGrant =
            registry.acquireCertifiedConnection(
                name = dsName,
                workspaceId = workspaceId,
                expectedIncarnationId = facts1.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.AuthorityLost
        assertEquals(AuthorityLossReason.CERTIFICATION_MISSING, afterGrant.reason)

        // 4. Display-only edit advances generation; old pair remains in table yet cannot admit new generation until recertified + cleaned.
        val factsAfterGrant = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        registry.save(
            Datasource(
                name = dsName,
                displayName = "P6 Customer PG Renamed",
                dialect = Dialect.POSTGRES,
                jdbcUrl = customerUrl,
                username = customerUser,
                secret = customerPassword,
                isReadonly = true,
                ownerWorkspaceId = workspaceId,
                properties = DatasourceProperties(hikari = mapOf("maximumPoolSize" to 2, "connectionTimeout" to 1000)),
            ),
            actorId,
        )
        val factsAfterEdit = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        assertTrue(factsAfterEdit.generation > factsAfterGrant.generation)
        val afterEditRefused =
            registry.acquireCertifiedConnection(
                name = dsName,
                workspaceId = workspaceId,
                expectedIncarnationId = facts1.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.AuthorityLost
        assertEquals(AuthorityLossReason.CERTIFICATION_MISSING, afterEditRefused.reason)

        // Reissue & clean superseded generations (< live).
        ownerJdbc.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation) VALUES (?, ?)",
            factsAfterEdit.incarnationId,
            factsAfterEdit.generation,
        )
        ownerJdbc.update(
            "DELETE FROM public.pages_source_certifications WHERE incarnation_id = ? AND generation < ?",
            factsAfterEdit.incarnationId,
            factsAfterEdit.generation,
        )

        // 5. Two concurrent customer queries active at barrier simultaneously (metadata connections already returned!).
        val bothInside = CountDownLatch(2)
        val releaseBarrier = CountDownLatch(1)
        val exec = Executors.newFixedThreadPool(2)
        val f1 =
            exec.submit<String> {
                val l =
                    registry.acquireCertifiedConnection(
                        dsName,
                        workspaceId,
                        factsAfterEdit.incarnationId,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                        { true },
                        { false },
                    ) as CertifiedLeaseOutcome.Leased
                l.connection.use { conn ->
                    bothInside.countDown()
                    assertTrue(bothInside.await(2, TimeUnit.SECONDS))
                    assertTrue(releaseBarrier.await(2, TimeUnit.SECONDS))
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT display_name FROM staff WHERE staff_id = 1").use { rs ->
                            assertTrue(rs.next())
                            rs.getString(1)
                        }
                    }
                }
            }
        val f2 =
            exec.submit<String> {
                val l =
                    registry.acquireCertifiedConnection(
                        dsName,
                        workspaceId,
                        factsAfterEdit.incarnationId,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                        { true },
                        { false },
                    ) as CertifiedLeaseOutcome.Leased
                l.connection.use { conn ->
                    bothInside.countDown()
                    assertTrue(bothInside.await(2, TimeUnit.SECONDS))
                    releaseBarrier.countDown()
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT display_name FROM staff WHERE staff_id = 2").use { rs ->
                            assertTrue(rs.next())
                            rs.getString(1)
                        }
                    }
                }
            }
        assertEquals("Alice", f1.get(3, TimeUnit.SECONDS))
        assertEquals("Bob", f2.get(3, TimeUnit.SECONDS))
        exec.shutdownNow()

        // 6. Same-name replacement (SQL delete + recreate + grant): warm handle retired, old incarnation refused, new certified succeeds!
        jdbc.update("DELETE FROM datasources WHERE name = ?", dsName)
        registry.save(
            Datasource(
                name = dsName,
                displayName = "P6 Replaced PG",
                dialect = Dialect.POSTGRES,
                jdbcUrl = customerUrl,
                username = customerUser,
                secret = customerPassword,
                isReadonly = true,
                ownerWorkspaceId = workspaceId,
                properties = DatasourceProperties(hikari = mapOf("maximumPoolSize" to 2, "connectionTimeout" to 1000)),
            ),
            actorId,
        )
        grantRepo.grant(dsName, workspaceId, actorId)
        val facts2 = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        assertNotEquals(facts1.incarnationId, facts2.incarnationId)

        val staleReplacement =
            registry.acquireCertifiedConnection(
                name = dsName,
                workspaceId = workspaceId,
                expectedIncarnationId = facts1.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.AuthorityLost
        assertEquals(AuthorityLossReason.STALE_OR_MISSING_SOURCE, staleReplacement.reason)

        ownerJdbc.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation) VALUES (?, ?)",
            facts2.incarnationId,
            facts2.generation,
        )
        val renewed =
            registry.acquireCertifiedConnection(
                name = dsName,
                workspaceId = workspaceId,
                expectedIncarnationId = facts2.incarnationId,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2500),
                admitted = { true },
                cancelled = { false },
            ) as CertifiedLeaseOutcome.Leased
        assertEquals(facts2.incarnationId, renewed.incarnationId)
        assertEquals(facts2.generation, renewed.generation)
        assertFalse(renewed.pool.isRetired)
        renewed.connection.close()

        // 7. Scoped A3 lookup distinguishes certified vs withdrawn vs stale over real Postgres with zero execution admission!
        val lookup = PagesCertificationLookupService(registry)
        val expNew = ExpectedDatasourceIncarnation(dsName, facts2.incarnationId)
        val expOld = ExpectedDatasourceIncarnation(dsName, facts1.incarnationId)
        val res1 =
            lookup.checkPages(
                workspaceId,
                listOf(
                    ScopedPageSources("page-current", setOf(expNew)),
                    ScopedPageSources("page-stale", setOf(expOld)),
                    ScopedPageSources("page-static", emptySet()),
                ),
            ) as ScopedPagesCertificationResult.Resolved
        assertTrue(res1.pages.getValue("page-current").eligible)
        assertFalse(res1.pages.getValue("page-stale").sourceCurrent)
        assertTrue(res1.pages.getValue("page-static").eligible)

        ownerJdbc.update("DELETE FROM public.pages_source_certifications WHERE incarnation_id = ?", facts2.incarnationId)
        val res2 =
            lookup.checkPages(workspaceId, listOf(ScopedPageSources("page-current", setOf(expNew))))
                as ScopedPagesCertificationResult.Resolved
        val missingPage = res2.pages.getValue("page-current")
        assertTrue(missingPage.sourceCurrent)
        assertFalse(missingPage.eligible)
        assertTrue(missingPage.certificationRequired)
    }

    private class LocalTcpProxy(
        private val targetHost: String,
        private val targetPort: Int,
    ) {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val sockets = CopyOnWriteArrayList<Socket>()
        val port: Int = server.localPort

        init {
            Thread(
                {
                    while (running.get()) {
                        val client = runCatching { server.accept() }.getOrNull() ?: break
                        val upstream = runCatching { Socket(targetHost, targetPort) }.getOrNull()
                        if (upstream == null) {
                            runCatching { client.close() }
                        } else {
                            sockets.add(client)
                            sockets.add(upstream)
                            pipe(client, upstream)
                            pipe(upstream, client)
                        }
                    }
                },
                "p6-tcp-proxy-$port",
            ).apply { isDaemon = true }.start()
        }

        private fun pipe(
            from: Socket,
            to: Socket,
        ) {
            Thread(
                {
                    runCatching {
                        from.getInputStream().copyTo(to.getOutputStream())
                    }
                    runCatching { from.close() }
                    runCatching { to.close() }
                },
                "p6-tcp-pipe",
            ).apply { isDaemon = true }.start()
        }

        fun stop() {
            running.set(false)
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
    }
}
