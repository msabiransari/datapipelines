package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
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
import co.datapipelines.events.EventEmitter
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.UnrecordedPipelineRunner
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRejection
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.templates.TemplateDraft
import co.datapipelines.templates.TemplateDryRendererImpl
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.mockk.mockk
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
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
import kotlin.reflect.jvm.kotlinFunction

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
@Suppress("LargeClass", "LongMethod")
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
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actorId,
            email = "p6-eng-${actorId.toString().take(8)}@example.invalid",
            displayName = "P6 Tester",
            provider = "test",
            providerSubject = actorId.toString(),
            isActive = true,
            isAdmin = true,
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

    @Test
    fun `real PagesSourceReader, PagesGraphAdmission, PageReleaseService lifecycle, visibility, and lookup`() {
        val dsName = "p6_e2e_pg_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        registry.save(
            Datasource(
                name = dsName,
                displayName = "P6 Reader PG",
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
        val dsFacts = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        ownerJdbc.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
            dsFacts.incarnationId,
            dsFacts.generation,
            "eng-reader-cert",
        )

        val templateRepo = TemplateRepository(namedJdbc)
        val pipelineRepo = PipelineRepository(namedJdbc)
        val engines = WorkspaceTemplateEngines(templateRepo, cacheSize = 32, renderTimeoutMs = 2000L, maxOutputChars = 65536L)
        val dryRenderer = TemplateDryRendererImpl(engines)
        val tplId = "p6/eng-staff-${UUID.randomUUID().toString().replace("-", "").take(6)}"
        templateRepo.create(
            workspaceId = workspaceId,
            draft =
                TemplateDraft(
                    id = tplId,
                    displayName = "Staff",
                    description = "Staff query",
                    dialect = Dialect.POSTGRES,
                    body = "SELECT staff_id, display_name, job_title FROM staff ORDER BY staff_id OFFSET :start_row LIMIT :fetch_rows",
                ),
            createdBy = actorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
        val pipeName = "p6/eng-staff-${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val pipeBodyJson =
            """
            {
              "schema_version": 1,
              "name": "$pipeName",
              "display_name": "Staff Paged",
              "description": "Staff paged query",
              "settings": {},
              "parameters": {
                "start_row": {"type": "INTEGER", "required": true},
                "fetch_rows": {"type": "INTEGER", "required": true}
              },
              "nodes": [
                {
                  "id": "q",
                  "type": "DQL",
                  "description": "Read staff",
                  "source": "$dsName",
                  "template": {"id": "$tplId", "version": 1},
                  "depends_on": [],
                  "output": {"target": "caller"}
                }
              ]
            }
            """.trimIndent()
        val pipeRec =
            pipelineRepo.create(
                workspaceId = workspaceId,
                pipeline = NewPipeline(UUID.randomUUID(), pipeName, "Staff Paged", "Staff paged", actorId),
                bodyJson = pipeBodyJson,
                createdBy = actorId,
                lifecycle = CreateLifecycle.RELEASED,
                via = WriteSurface.SESSION,
            )
        val reqPipeName = "p6/eng-req-${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val reqPipeBodyJson =
            """
            {
              "schema_version": 1,
              "name": "$reqPipeName",
              "display_name": "Staff Req",
              "description": "Staff paged query with required dept",
              "settings": {},
              "parameters": {
                "start_row": {"type": "INTEGER", "required": true},
                "fetch_rows": {"type": "INTEGER", "required": true},
                "dept": {"type": "STRING", "required": true}
              },
              "nodes": [
                {
                  "id": "q",
                  "type": "DQL",
                  "description": "Read staff",
                  "source": "$dsName",
                  "template": {"id": "$tplId", "version": 1},
                  "depends_on": [],
                  "output": {"target": "caller"}
                }
              ]
            }
            """.trimIndent()
        pipelineRepo.create(
            workspaceId = workspaceId,
            pipeline = NewPipeline(UUID.randomUUID(), reqPipeName, "Staff Req", "Staff req", actorId),
            bodyJson = reqPipeBodyJson,
            createdBy = actorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )

        val resolver = PipelineResolver { _, _, _ -> null }
        val graphAdmission =
            PagesGraphAdmission(
                pipelines = pipelineRepo,
                templates = templateRepo,
                datasources = datasourceRepo,
                dryRenderer = dryRenderer,
                readOnlyRule = ReadOnlyPipelineRule(resolver, maxCompositionDepth = 5),
                maxCompositionDepth = 5,
            )
        val config = ExecutorConfig(maxParallelNodes = 2, executionTimeoutSeconds = 30)
        val dispatcher = ExecutorDispatcher.forConfig(config, maxThreads = 2)
        val stagingCls = Class.forName("co.datapipelines.staging.Staging")
        val noopStaging =
            java.lang.reflect.Proxy.newProxyInstance(stagingCls.classLoader, arrayOf(stagingCls)) { _, m, _ ->
                when (m.name) {
                    "close" -> Unit
                    "toString" -> "NoopStaging"
                    else -> null
                }
            }
        val stagingFactoryCls = Class.forName("co.datapipelines.staging.StagingFactory")
        val stagingFactory =
            java.lang.reflect.Proxy.newProxyInstance(stagingFactoryCls.classLoader, arrayOf(stagingFactoryCls)) { _, m, _ ->
                if (m.name == "create") noopStaging else null
            }
        val slots = ExecutionSlots(maxPerUser = 4, maxPerInstance = 4)
        val resultStore = mockk<ResultStore>(relaxed = true)
        val writeback = mockk<WritebackRunner>(relaxed = true)
        val cancelReg = mockk<CancellationRegistry>(relaxed = true)
        val cancelFlags = mockk<CancellationFlags>(relaxed = true)
        val urls = ResultUrlFactory { "/r/$it" }
        val factoryFn =
            Class
                .forName("co.datapipelines.executor.PipelineExecutorKt")
                .methods
                .first { it.name == "pipelineExecutor" && !it.name.contains("default") }
                .kotlinFunction!!
        lateinit var subRunner: UnrecordedPipelineRunner

        fun execFor(ws: UUID): PipelineExecutor =
            factoryFn.callBy(
                mapOf(
                    factoryFn.parameters.first { it.name == "templateEngine" } to engines.engineFor(ws),
                    factoryFn.parameters.first { it.name == "datasourceRegistry" } to registry,
                    factoryFn.parameters.first { it.name == "stagingFactory" } to stagingFactory,
                    factoryFn.parameters.first { it.name == "writebackRunner" } to writeback,
                    factoryFn.parameters.first { it.name == "resultStore" } to resultStore,
                    factoryFn.parameters.first { it.name == "eventEmitter" } to EventEmitter.NONE,
                    factoryFn.parameters.first { it.name == "cancellationRegistry" } to cancelReg,
                    factoryFn.parameters.first { it.name == "cancellationFlags" } to cancelFlags,
                    factoryFn.parameters.first { it.name == "executionSlots" } to slots,
                    factoryFn.parameters.first { it.name == "dispatcher" } to dispatcher,
                    factoryFn.parameters.first { it.name == "config" } to config,
                    factoryFn.parameters.first { it.name == "resultUrls" } to urls,
                    factoryFn.parameters.first { it.name == "progress" } to ExecutionProgress.NONE,
                    factoryFn.parameters.first { it.name == "unrecordedSubPipelineRunner" } to subRunner,
                ),
            ) as PipelineExecutor
        subRunner = UnrecordedPipelineRunner(pipelineRepo, maxCompositionDepth = 5, executorFactory = ::execFor)
        // Smoke-check factory wiring immediately before running reader/probe:
        assertNotEquals(null, execFor(workspaceId))

        val admissionsCount =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val admission =
            PagesExecutionAdmission { scope ->
                admissionsCount.incrementAndGet()
                PagesAdmissionAcquireResult.Admitted(
                    object : PagesExecutionAdmissionHandle {
                        override val admissionId: String = "eng-adm-${UUID.randomUUID()}"
                        override val deadlineNanos: Long = scope.deadlineNanos

                        override fun isCurrent(): Boolean = true

                        override fun close() = Unit
                    },
                )
            }
        val reader =
            PagesSourceReader(
                graphAdmission = graphAdmission,
                executorFactory = ::execFor,
                subPipelineRunner = subRunner,
                admission = admission,
                datasourceRegistry = registry,
            )
        val coordinator = PagesReadCoordinator(reader, admission, graphAdmission = graphAdmission)
        val pres = PagesPresentations.productionDefault("USD")
        val approved = mapOf(dsName to dsFacts.incarnationId)

        try {
            // 1. Describe resolves SQL caller & paging evidence with 0 admissions!
            val pipeHash = pipelineRepo.findVersionDetail(workspaceId, pipeRec.id, 1)!!.bodyHash
            val described =
                reader.describe(
                    DescribeRequest(
                        workspaceId.toString(),
                        ReadPurpose.DESIGN_VALIDATION,
                        null,
                        DesignPin("pipeline", pipeName, 1, true, pipeHash),
                        emptyList(),
                    ),
                ) as DescribeOutcome.Described
            assertEquals(CallerKind.SQL, described.callerKind)
            assertEquals(setOf("start_row", "fetch_rows"), described.evidence)
            assertEquals(0, admissionsCount.get())

            // Smoke-check direct reader.read() before release probe:
            val directSmoke =
                reader.read(
                    co.datapipelines.pages.ReadRequest(
                        workspaceId = workspaceId.toString(),
                        purpose = ReadPurpose.SITE_READ,
                        pins = listOf(DesignPin("pipeline", pipeName, 1, true, pipeHash)),
                        binds = mapOf("start_row" to PagesValue.Integral(0L), "fetch_rows" to PagesValue.Integral(2L)),
                        projection = mapOf("name" to "display_name", "title" to "job_title"),
                        order = listOf("staff_id"),
                        offset = 0L,
                        rowBound = 2,
                        sourceByteBudget = 1024L * 1024L,
                        projectedByteBudget = 1024L * 1024L,
                        deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                        approvedSources = listOf("$dsName=${dsFacts.incarnationId}"),
                        cancellation = co.datapipelines.pages.ReadCancellation.NEVER,
                    ),
                )
            assertTrue(directSmoke is co.datapipelines.pages.ReadOutcome.Rows, "Direct read failed: $directSmoke")
            (directSmoke as co.datapipelines.pages.ReadOutcome.Rows).rows.close()

            // 2. Wire real DesignCommands + PageReleaseService on SharedPostgres!
            val tx = TransactionTemplate(DataSourceTransactionManager(ds))
            val writer = DesignWriter(MetadataWriterGuard.NONE, tx, jdbc, DesignFleetFence(jdbc, 4))
            val capsBytes = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
            val compat = DesignCompatibility(PagesCapabilities.verifyBuild(capsBytes))
            val comp = DesignCompilation(Pages.compiler(), pipelineRepo, reader, DesignLimits(), pres, coordinator)
            val cmds = DesignCommands(writer, comp, compat, true, RefusingProtectedSelectionPort())
            val releaseSvc = PageReleaseService(cmds)

            // Save & release shape StaffSummary@1
            val shapeId = UUID.randomUUID()
            val shapeAddr = DesignAddress(workspaceId, DesignKind.SHAPE, shapeId)
            val shapeBody =
                """
                {
                  "name":"StaffSummary",
                  "fields":[
                    {"id":"name","label":"Name","type":"STRING","nullable":false},
                    {"id":"title","label":"Title","type":"STRING","nullable":false}
                  ],
                  "projections":{"public":["name","title"],"editor":["name","title"]}
                }
                """.trimIndent().toByteArray()
            val shapeCompiled = cmds.validate(shapeAddr, shapeBody) as CompileResult.Compiled
            val savedShape = cmds.save(DesignEdit(shapeAddr, actorId, null), shapeBody)
            val shapeRel =
                ShapeReleaseService(cmds).release(
                    workspaceId,
                    shapeId,
                    ExpectedDesign(1, shapeCompiled.design.digest, savedShape.revision),
                    actorId,
                )
            assertEquals(1, shapeRel.currentVersion)

            // 2a. Upfront binding-2 missing required input -> 409 naming binding_2 with 0 admissions!
            val badPageId = UUID.randomUUID()
            val badPageAddr = DesignAddress(workspaceId, DesignKind.PAGE, badPageId)
            val badPageBody =
                """
                {
                  "name":"BadTwo","site":"community","route":"/eng-bad-two","title":"BadTwo",
                  "metadata":{"description":"d","index":true},"layout":"single-column@1",
                  "theme":{"preset":"light","accent":"ocean"},"access_policy":"public-directory",
                  "slots":{"main":[
                    {"id":"t1","component":"table@1","binding":"b1","props":{"caption":"1","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}},
                    {"id":"t2","component":"table@1","binding":"b2","props":{"caption":"2","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}
                  ]},
                  "parameters":{"dept_q":{"from":"query","type":"STRING","label":"Dept","nullable":true,"choices":["Eng","Mgr"]}},
                  "bindings":{
                    "b1":{"pipeline":"$pipeName@1","shape":"StaffSummary@1/public","cardinality":"many","required":true,"inputs":{},"fields":{"name":"display_name","title":"job_title"},"paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}},
                    "b2":{"pipeline":"$reqPipeName@1","shape":"StaffSummary@1/public","cardinality":"many","required":true,"inputs":{"dept":{"parameter":"dept_q"}},"fields":{"name":"display_name","title":"job_title"},"paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}}
                  }
                }
                """.trimIndent().toByteArray()
            val badVal = cmds.validate(badPageAddr, badPageBody)
            assertTrue(badVal is CompileResult.Compiled, "Expected Compiled, got $badVal")
            val badDigest = (badVal as CompileResult.Compiled).design.digest
            val badSaved = cmds.save(DesignEdit(badPageAddr, actorId, null), badPageBody)
            admissionsCount.set(0)
            val upfrontEx =
                assertThrows(DatapipelinesException::class.java) {
                    releaseSvc.release(
                        workspaceId = workspaceId,
                        pageId = badPageId,
                        expected = ExpectedDesign(1, badDigest, badSaved.revision),
                        actor = actorId,
                        approvedSources = approved,
                    )
                }
            assertEquals(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, upfrontEx.code)
            assertEquals("b2", upfrontEx.details["binding_id"])
            assertEquals(0, admissionsCount.get())

            // 2b. Valid page: beforeTransitionCommit withdrawal -> 409 naming binding_id; then clean single-lifetime release!
            val okPageId = UUID.randomUUID()
            val okPageAddr = DesignAddress(workspaceId, DesignKind.PAGE, okPageId)
            val okPageBody =
                """
                {
                  "name":"OkDir","site":"community","route":"/eng-ok-dir","title":"OkDir",
                  "metadata":{"description":"d","index":true},"layout":"single-column@1",
                  "theme":{"preset":"light","accent":"ocean"},"access_policy":"public-directory",
                  "slots":{"main":[{"id":"t1","component":"table@1","binding":"people","props":{"caption":"Staff","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]},
                  "parameters":{},
                  "bindings":{"people":{"pipeline":"$pipeName@1","shape":"StaffSummary@1/public","cardinality":"many","required":true,"inputs":{},"fields":{"name":"display_name","title":"job_title"},"paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["staff_id"]}}}
                }
                """.trimIndent().toByteArray()
            val okDigest = (cmds.validate(okPageAddr, okPageBody) as CompileResult.Compiled).design.digest
            val okSaved = cmds.save(DesignEdit(okPageAddr, actorId, null), okPageBody)
            val beforeCommitted = AtomicBoolean(false)
            try {
                val wdEx =
                    assertThrows(DatapipelinesException::class.java) {
                        releaseSvc.release(
                            workspaceId = workspaceId,
                            pageId = okPageId,
                            expected = ExpectedDesign(1, okDigest, okSaved.revision),
                            actor = actorId,
                            approvedSources = approved,
                            beforeTransitionCommit = {
                                beforeCommitted.set(true)
                                ownerJdbc.update(
                                    "DELETE FROM public.pages_source_certifications WHERE incarnation_id = ?",
                                    dsFacts.incarnationId,
                                )
                            },
                        )
                    }
                assertTrue(
                    beforeCommitted.get(),
                    "beforeTransitionCommit did not run; probe threw ${wdEx.code} ${wdEx.message} ${wdEx.details}",
                )
                assertEquals(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, wdEx.code)
                assertEquals("people", wdEx.details["binding_id"])
            } finally {
                ownerJdbc.update(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) " +
                        "VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                    dsFacts.incarnationId,
                    dsFacts.generation,
                    "eng-reader-cert-reissued",
                )
            }

            admissionsCount.set(0)
            val sliceDeadlines = CopyOnWriteArrayList<Long>()
            val released =
                releaseSvc.release(
                    workspaceId = workspaceId,
                    pageId = okPageId,
                    expected = ExpectedDesign(1, okDigest, okSaved.revision),
                    actor = actorId,
                    approvedSources = approved,
                    onSliceDispatched = { _, _, _, dl -> sliceDeadlines.add(dl) },
                )
            assertEquals(1, released.currentVersion)
            assertEquals(1, admissionsCount.get())
            assertEquals(2, sliceDeadlines.size)
            assertEquals(1, sliceDeadlines.distinct().size)

            // 3. Real live read through PagesReadCoordinator -> Alice & hasNextPage=true, then revoked visibility -> AuthorityLost!
            val compiledPage =
                tx.execute {
                    ds.connection.use { conn ->
                        comp.compile(
                            conn,
                            DesignAddress(workspaceId, DesignKind.PAGE, okPageId),
                            co.datapipelines.pages.DesignOperation.RELEASE,
                            co.datapipelines.pages.BodyOrigin.STORED,
                            okPageBody,
                        )
                    }
                } as CompileResult.Compiled
            val liveOk =
                coordinator.read(
                    PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, compiledPage, pres, approved),
                ) as PagesCoordinatorReadResult.Success
            val rowsOut = liveOk.bindings.getValue("people") as PagesBindingReadOutcome.Rows
            assertEquals(listOf(PagesValue.Text("Alice")), rowsOut.rows.map { it["name"] })
            assertTrue(rowsOut.hasNextPage)

            // Revoke workspace grant -> authoring describe UNRESOLVED_PIN, live read AuthorityLost (404 opaque)!
            try {
                jdbc.update("DELETE FROM datasource_workspaces WHERE datasource_name = ? AND workspace_id = ?", dsName, workspaceId)
                val authDesc =
                    reader.describe(
                        DescribeRequest(
                            workspaceId.toString(),
                            ReadPurpose.DESIGN_VALIDATION,
                            null,
                            DesignPin("pipeline", pipeName, 1, true, pipeHash),
                            emptyList(),
                        ),
                    ) as DescribeOutcome.Rejected
                assertEquals(DescribeRejection.UNRESOLVED_PIN, authDesc.reason)

                val lostRes =
                    coordinator.read(
                        PagesLiveReadRequest(workspaceId, "community", ReadPurpose.SITE_READ, compiledPage, pres, approved),
                    ) as PagesCoordinatorReadResult.Refused
                assertEquals(404, lostRes.status)
                assertTrue(lostRes.opaque)
                val lostFail = lostRes.wholeReadFailure as PagesWholeReadFailure.AuthorityLost
                assertEquals(AuthorityLossReason.STALE_OR_MISSING_SOURCE, lostFail.reason)
            } finally {
                grantRepo.grant(dsName, workspaceId, actorId)
            }

            // 4. Deadline-bounded scoped certification lookup on held metadata checkout (< 600ms -> Unavailable)!
            val tinyMeta =
                HikariDataSource(
                    HikariConfig().apply {
                        jdbcUrl = SharedPostgres.postgres.jdbcUrl
                        username = SharedPostgres.postgres.username
                        password = SharedPostgres.postgres.password
                        maximumPoolSize = 1
                        minimumIdle = 1
                        connectionTimeout = 5000L
                    },
                )
            try {
                val tinyReg = DefaultDatasourceRegistry(DatasourceRepository(NamedParameterJdbcTemplate(tinyMeta)), encryptor)
                val tinyLookup = PagesCertificationLookupService(tinyReg)
                tinyMeta.connection.use {
                    val t0 = System.nanoTime()
                    val res =
                        tinyLookup.checkPagesByMap(
                            workspaceId,
                            mapOf("p" to mapOf(dsName to dsFacts.incarnationId)),
                            deadlineNanos = t0 + TimeUnit.MILLISECONDS.toNanos(120),
                        )
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                    assertEquals(ScopedPagesCertificationResult.Unavailable, res)
                    assertTrue(elapsedMs < 600L, "Expected sub-second expiry, got ${elapsedMs}ms")
                }
                tinyReg.shutdown()
            } finally {
                tinyMeta.close()
            }
        } finally {
            dispatcher.close()
            engines.close()
        }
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
