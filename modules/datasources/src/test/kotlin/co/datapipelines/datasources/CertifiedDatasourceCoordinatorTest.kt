package co.datapipelines.datasources

import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariDataSource
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import ch.qos.logback.classic.Logger as LogbackLogger
import java.sql.Array as SqlArray

class CertifiedDatasourceCoordinatorTest {
    private val wsId = UUID.randomUUID()
    private val inc1 = UUID.randomUUID()
    private val inc2 = UUID.randomUUID()

    private fun sampleRow(name: String = "ro_pg"): DatasourceRow =
        DatasourceRow(
            name = name,
            displayName = "RO PG",
            description = null,
            dialect = Dialect.POSTGRES,
            jdbcUrl = "jdbc:postgresql://localhost:5432/db",
            username = "ro",
            credentialKind = CredentialKind.PASSWORD,
            credentialEncrypted = null,
            properties = DatasourceProperties(),
            queryTimeoutSeconds = null,
            introspectionIncludeSchemas = emptyList(),
            isReadonly = true,
            isDeleted = false,
            ownerWorkspaceId = wsId,
            workspaceName = "ws",
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
            createdBy = UUID.randomUUID(),
        )

    private fun fakePool(
        inc: UUID,
        gen: Long,
        retired: Boolean = false,
        onLease: () -> Connection = { mockk(relaxed = true) },
    ): ConnectionPool =
        object : ConnectionPool {
            override val name: String = "ro_pg"
            override val builtIncarnationId: UUID = inc
            override val builtGeneration: Long = gen
            override val isRetired: Boolean = retired

            override fun leaseConnection(): Connection = onLease()

            override fun close() = Unit
        }

    @Test
    fun `DatasourceCertificationQueries executes single-statement incarnation and batch lookups`() {
        val jdbc = mockk<NamedParameterJdbcTemplate>()
        val ops = mockk<JdbcOperations>()
        val conn = mockk<Connection>(relaxed = true)
        val ps = mockk<PreparedStatement>(relaxed = true)
        val rs = mockk<ResultSet>(relaxed = true)
        val sqlArr = mockk<SqlArray>(relaxed = true)
        val row = sampleRow()
        val mapper = RowMapper<DatasourceRow> { _, _ -> row }
        every { jdbc.jdbcOperations } returns ops
        every { conn.prepareStatement(any()) } returns ps
        every { conn.createArrayOf("text", any()) } returns sqlArr
        every { ps.executeQuery() } returns rs
        every { ops.execute(any<ConnectionCallback<Any?>>()) } answers {
            firstArg<ConnectionCallback<Any?>>().doInConnection(conn)
        }

        val queries = DatasourceCertificationQueries(jdbc, mapper, "d.name")

        every { rs.next() } returns false
        queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, timeoutSeconds = 2) shouldBe null

        every { rs.next() } returns true
        every { rs.getObject("incarnation_id", UUID::class.java) } returns inc1
        every { rs.getLong("generation") } returns 5L
        every { rs.getBoolean("is_certified") } returns true
        val found = checkNotNull(queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, timeoutSeconds = 2))
        found.row shouldBe row
        found.incarnationId shouldBe inc1
        found.generation shouldBe 5L
        found.certified shouldBe true

        queries.findLiveCertificationsVisible(wsId, emptyList(), timeoutSeconds = 2) shouldBe emptyList()

        every { rs.next() } returnsMany listOf(true, false)
        every { rs.getString("name") } returns "ro_pg"
        val batch = queries.findLiveCertificationsVisible(wsId, listOf("ro_pg", "ro_pg"), timeoutSeconds = 2)
        batch.size shouldBe 1
        batch.single().name shouldBe "ro_pg"
        batch.single().incarnationId shouldBe inc1
        batch.single().generation shouldBe 5L
        batch.single().certified shouldBe true
    }

    @Test
    fun `resolveCertifiedPool covers admitted, missing, stale, unreadable and superseded rebuild`() {
        val queries = mockk<DatasourceCertificationQueries>()
        val poolManager = ConnectionPoolManager()
        val tracker = CertificationEventTracker()
        val rebuilds = mutableListOf<String>()
        val coordinator =
            CertifiedDatasourceLeaseCoordinator(
                queries = queries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = { rebuilds += it },
            )

        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, 2) } throws RuntimeException("denied")
        coordinator.resolveCertifiedPool("ro_pg", wsId, inc1, 2) shouldBe CertifiedPoolOutcome.AuthorityUnavailable

        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, 2) } returns null
        coordinator.resolveCertifiedPool("ro_pg", wsId, inc1, 2) shouldBe
            CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE)

        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, 2) } returns
            QualifiedDatasourceRow(sampleRow(), inc1, 1L, certified = false)
        coordinator.resolveCertifiedPool("ro_pg", wsId, inc1, 2) shouldBe
            CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.CERTIFICATION_MISSING)

        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, 2) } returns
            QualifiedDatasourceRow(sampleRow(), inc1, 1L, certified = true)
        val admitted1 = coordinator.resolveCertifiedPool("ro_pg", wsId, inc1, 2).shouldBeInstanceOf<CertifiedPoolOutcome.Admitted>()
        admitted1.generation shouldBe 1L
        rebuilds shouldBe emptyList()

        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, 2) } returns
            QualifiedDatasourceRow(sampleRow(), inc1, 2L, certified = true)
        val admitted2 = coordinator.resolveCertifiedPool("ro_pg", wsId, inc1, 2).shouldBeInstanceOf<CertifiedPoolOutcome.Admitted>()
        admitted2.generation shouldBe 2L
        rebuilds shouldBe listOf("ro_pg")
        poolManager.close()
    }

    @Test
    fun `acquireCertifiedConnection covers success, pre-lease refusals, cold-build failures and retired-pool retries`() {
        val queries = mockk<DatasourceCertificationQueries>()
        val poolManager = ConnectionPoolManager()
        val tracker = CertificationEventTracker()
        val leaseAttempts = AtomicInteger(0)
        val buildThrows = AtomicBoolean(false)
        val retirePool = AtomicBoolean(false)
        val coordinator =
            CertifiedDatasourceLeaseCoordinator(
                queries = queries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { q ->
                    if (buildThrows.get()) error("pool init failed")
                    fakePool(q.incarnationId, q.generation, retired = retirePool.get()) {
                        val n = leaseAttempts.incrementAndGet()
                        if (n == 1) throw SQLException("HikariDataSource has been closed")
                        mockk(relaxed = true)
                    }
                },
                onPoolRebuild = {},
            )
        val futureDeadline = { System.nanoTime() + TimeUnit.SECONDS.toNanos(5) }

        coordinator.acquireCertifiedConnection("ro_pg", wsId, inc1, futureDeadline(), { true }, { true }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.Cancelled
        coordinator.acquireCertifiedConnection("ro_pg", wsId, inc1, System.nanoTime() - 1L, { true }, { false }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.DeadlineExpired
        coordinator.acquireCertifiedConnection("ro_pg", wsId, inc1, futureDeadline(), { false }, { false }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.AdmissionLost

        // Cold build exception maps to BindingLocalTemporary
        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, any()) } returns
            QualifiedDatasourceRow(sampleRow(), inc1, 1L, certified = true)
        buildThrows.set(true)
        coordinator
            .acquireCertifiedConnection("ro_pg", wsId, inc1, futureDeadline(), { true }, { false }, System::nanoTime)
            .shouldBeInstanceOf<CertifiedLeaseOutcome.BindingLocalTemporary>()

        // Before-cold-build admission loss maps to AdmissionLost
        buildThrows.set(false)
        val admissionCalls = AtomicInteger(0)
        coordinator.acquireCertifiedConnection(
            "ro_pg",
            wsId,
            inc1,
            futureDeadline(),
            admitted = { admissionCalls.getAndIncrement() == 0 },
            cancelled = { false },
            nanoClock = System::nanoTime,
        ) shouldBe CertifiedLeaseOutcome.AdmissionLost

        // Closed-pool SQLException retries once and succeeds on attempt 2
        val leased =
            coordinator
                .acquireCertifiedConnection("ro_pg", wsId, inc1, futureDeadline(), { true }, { false }, System::nanoTime)
                .shouldBeInstanceOf<CertifiedLeaseOutcome.Leased>()
        leased.generation shouldBe 1L
        leaseAttempts.get() shouldBe 2

        // Permanently retired pool exhausts retry loop -> DeadlineExpired
        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, any()) } returns
            QualifiedDatasourceRow(sampleRow(), inc1, 2L, certified = true)
        retirePool.set(true)
        coordinator.acquireCertifiedConnection("ro_pg", wsId, inc1, futureDeadline(), { true }, { false }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.DeadlineExpired
        poolManager.close()
    }

    @Test
    fun `acquireCertifiedConnection propagates authority lost and authority unavailable`() {
        val queries = mockk<DatasourceCertificationQueries>()
        val poolManager = ConnectionPoolManager()
        val coordinator =
            CertifiedDatasourceLeaseCoordinator(
                queries = queries,
                poolManager = poolManager,
                certificationEvents = CertificationEventTracker(),
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, any()) } returns null
        coordinator.acquireCertifiedConnection("ro_pg", wsId, inc1, deadline, { true }, { false }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE)
        every { queries.findCertifiedVisibleByIncarnation("ro_pg", wsId, inc1, any()) } throws IllegalStateException("down")
        coordinator.acquireCertifiedConnection("ro_pg", wsId, inc1, deadline, { true }, { false }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.AuthorityUnavailable
        poolManager.close()
    }

    @Test
    fun `checkCertifiedSources classifies certified, missing, stale, empty and unreadable batch outcomes`() {
        val queries = mockk<DatasourceCertificationQueries>()
        val poolManager = ConnectionPoolManager()
        val tracker = CertificationEventTracker()
        val coordinator =
            CertifiedDatasourceLeaseCoordinator(
                queries = queries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )

        coordinator.checkCertifiedSources(wsId, emptyList(), 2) shouldBe ScopedCertificationBatchResult.Resolved(emptyMap())

        val sOk = ExpectedDatasourceIncarnation("ds_ok", inc1)
        val sMiss = ExpectedDatasourceIncarnation("ds_miss", inc2)
        val sStale = ExpectedDatasourceIncarnation("ds_stale", UUID.randomUUID())
        every { queries.findLiveCertificationsVisible(wsId, any(), 2) } returns
            listOf(
                LiveCertificationRow("ds_ok", inc1, 1L, certified = true),
                LiveCertificationRow("ds_miss", inc2, 3L, certified = false),
                LiveCertificationRow("ds_stale", UUID.randomUUID(), 1L, certified = true),
            )
        val resolved =
            coordinator
                .checkCertifiedSources(wsId, listOf(sOk, sMiss, sStale), 2)
                .shouldBeInstanceOf<ScopedCertificationBatchResult.Resolved>()
        resolved.statuses shouldBe
            mapOf(
                sOk to ScopedCertificationStatus.CERTIFIED,
                sMiss to ScopedCertificationStatus.CERTIFICATION_MISSING,
                sStale to ScopedCertificationStatus.SOURCE_STALE,
            )

        every { queries.findLiveCertificationsVisible(wsId, any(), 2) } throws RuntimeException("register denied")
        coordinator.checkCertifiedSources(wsId, listOf(sOk), 2) shouldBe ScopedCertificationBatchResult.RegisterUnavailable

        // Exercise sanitizeLogicalName, CertificationEventTracker unreadable/readable deduplication, and closed-pool detection:
        sanitizeLogicalName("good-name_1.2/3\n\tbad!") shouldBe "good-name_1.2/3__bad_"
        sanitizeLogicalName("") shouldBe "_"
        tracker.recordUnreadable("ds_ok")
        tracker.recordUnreadable("ds_ok")
        tracker.recordReadable()
        tracker.recordUnreadable("ds_ok")
        CertifiedConnectionAcquisition.isClosedPoolError(SQLException("Pool has been closed")) shouldBe true
        CertifiedConnectionAcquisition.isClosedPoolError(RuntimeException("other")) shouldBe false
        poolManager.close()
    }

    @Test
    fun `DefaultDatasourceRegistry delegates certified operations and handles empty batch without DB call`() {
        val repo = mockk<DatasourceRepository>(relaxed = true)
        val queries = mockk<DatasourceCertificationQueries>()
        every { queries.findCertifiedVisibleByIncarnation("missing", wsId, inc1, 2) } returns null
        every { repo.certificationQueries } returns queries
        val encryptor = mockk<CredentialEncryptor>(relaxed = true)
        val registry = DefaultDatasourceRegistry(repository = repo, encryptor = encryptor)
        registry.checkCertifiedSources(wsId, emptyList(), 2) shouldBe ScopedCertificationBatchResult.Resolved(emptyMap())
        registry.resolveCertifiedPool("missing", wsId, inc1, 2) shouldBe
            CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE)
        registry.acquireCertifiedConnection("missing", wsId, inc1, System.nanoTime() - 1L, { true }, { false }, System::nanoTime) shouldBe
            CertifiedLeaseOutcome.DeadlineExpired
    }

    @Test
    @Suppress("LongMethod")
    fun `checkCertifiedSourcesWithDeadline bounds held metadata checkout and statement without mutating tracker when unobserved`() {
        val checkoutEntered = CountDownLatch(1)
        val allowCheckoutReturn = CountDownLatch(1)
        val lateConnCloses = AtomicInteger(0)
        val lateConn =
            java.lang.reflect.Proxy.newProxyInstance(
                Connection::class.java.classLoader,
                arrayOf(Connection::class.java),
            ) { _, method, _ ->
                if (method.name == "close") lateConnCloses.incrementAndGet()
                null
            } as Connection
        val blockedDs =
            mockk<javax.sql.DataSource> {
                every { connection } answers {
                    checkoutEntered.countDown()
                    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < end) {
                        try {
                            if (allowCheckoutReturn.await(end - System.nanoTime(), TimeUnit.NANOSECONDS)) break
                        } catch (_: InterruptedException) {
                            // Simulates slow pool wait before late connection delivery.
                        }
                    }
                    lateConn
                }
            }
        val jt = JdbcTemplate(blockedDs)
        val named = NamedParameterJdbcTemplate(jt)
        val queries = DatasourceCertificationQueries(named, RowMapper { _, _ -> sampleRow() }, "d.name")
        val tracker = CertificationEventTracker()
        val poolManager = ConnectionPoolManager()
        val coordinator =
            CertifiedDatasourceLeaseCoordinator(
                queries = queries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )
        // Seed missing state for inc1 to prove held-checkout expiry preserves tracker state untouched!
        tracker.recordMissing("ro_pg", inc1, 1L)
        val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
        val start = System.nanoTime()
        val res =
            coordinator.checkCertifiedSourcesWithDeadline(
                workspaceId = wsId,
                sources = listOf(s1),
                deadlineNanos = start + TimeUnit.MILLISECONDS.toNanos(120),
                nanoClock = System::nanoTime,
            )
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        res shouldBe ScopedCertificationBatchResult.RegisterUnavailable
        elapsedMs shouldBeLessThan 600L
        tracker.trackedMissingGenerations(inc1) shouldBe setOf(1L)
        allowCheckoutReturn.countDown()
        val waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (lateConnCloses.get() == 0 && System.nanoTime() < waitEnd) {
            Thread.sleep(5)
        }
        lateConnCloses.get() shouldBe 1

        // Pre-expired deadline returns RegisterUnavailable immediately with 0 DB calls.
        coordinator.checkCertifiedSourcesWithDeadline(wsId, listOf(s1), System.nanoTime() - 1L, System::nanoTime) shouldBe
            ScopedCertificationBatchResult.RegisterUnavailable

        // Held metadata statement calls ps.cancel() and returns on time!
        val stmtCancelled = AtomicBoolean(false)
        val stmtBlocked = CountDownLatch(1)
        val stmtRelease = CountDownLatch(1)
        val mockPs = mockk<PreparedStatement>(relaxed = true)
        every { mockPs.cancel() } answers {
            stmtCancelled.set(true)
            stmtRelease.countDown()
        }
        every { mockPs.executeQuery() } answers {
            stmtBlocked.countDown()
            stmtRelease.await(5, TimeUnit.SECONDS)
            throw SQLException("canceling statement due to user request")
        }
        val mockConn = mockk<Connection>(relaxed = true)
        every { mockConn.metaData } returns null
        every { mockConn.prepareStatement(any()) } returns mockPs
        every { mockConn.createArrayOf("text", any()) } returns mockk(relaxed = true)
        val stmtDs = mockk<javax.sql.DataSource> { every { connection } returns mockConn }
        val stmtQueries =
            DatasourceCertificationQueries(
                NamedParameterJdbcTemplate(JdbcTemplate(stmtDs)),
                RowMapper {
                    _,
                    _,
                    ->
                    sampleRow()
                },
                "d.name",
            )
        val stmtCoord =
            CertifiedDatasourceLeaseCoordinator(
                queries = stmtQueries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )
        val stStart = System.nanoTime()
        val stRes =
            stmtCoord.checkCertifiedSourcesWithDeadline(
                workspaceId = wsId,
                sources = listOf(s1),
                deadlineNanos = stStart + TimeUnit.MILLISECONDS.toNanos(120),
                nanoClock = System::nanoTime,
            )
        stRes shouldBe ScopedCertificationBatchResult.RegisterUnavailable
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stStart) shouldBeLessThan 600L
        // Cancellation is dispatched asynchronously after the caller budget expires.
        stmtRelease.await(2, TimeUnit.SECONDS) shouldBe true
        stmtCancelled.get() shouldBe true
        poolManager.close()
    }

    @Test
    @Suppress("NestedBlockDepth")
    fun `SqliteDialectAdapter mirrors open_mode=1, URL open_mode, explicit_readonly, and POSIX 0444 files with HikariCP`(
        @TempDir tempDir: Path,
    ) {
        val dbFile = tempDir.resolve("sample-open-mode.sqlite")
        val baseUrl = "jdbc:sqlite:${dbFile.toAbsolutePath()}"
        DriverManager.getConnection(baseUrl).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE items (id INT PRIMARY KEY, label TEXT NOT NULL)")
                st.execute("INSERT INTO items VALUES (1, 'sqlite-open-mode-marker')")
            }
        }
        val adapter = SqliteDialectAdapter()

        fun queryMarker(ds: Datasource): Pair<Boolean, String> {
            val cfg = adapter.buildHikariConfig(ds)
            val marker =
                HikariDataSource(cfg).use { hds ->
                    hds.connection.use { c ->
                        c.createStatement().use { st ->
                            st.executeQuery("SELECT label FROM items WHERE id = 1").use { rs ->
                                rs.next() shouldBe true
                                rs.getString(1)
                            }
                        }
                    }
                }
            return cfg.isReadOnly to marker
        }

        // 1. docs/datasources.md §8A.4 sample-style properties.jdbc.open_mode = "1"
        val sampleDs =
            Datasource(
                name = "sqlite_sample",
                displayName = "SQLite Sample",
                dialect = Dialect.SQLITE,
                jdbcUrl = baseUrl,
                credentialKind = CredentialKind.NONE,
                isReadonly = true,
                properties = DatasourceProperties(jdbc = mapOf("open_mode" to "1")),
            )
        val (ro1, m1) = queryMarker(sampleDs)
        ro1 shouldBe true
        m1 shouldBe "sqlite-open-mode-marker"

        // 2. URL query ?open_mode=1
        val urlModeDs = sampleDs.copy(name = "sqlite_url", jdbcUrl = "$baseUrl?open_mode=1", properties = DatasourceProperties())
        val (ro2, m2) = queryMarker(urlModeDs)
        ro2 shouldBe true
        m2 shouldBe "sqlite-open-mode-marker"

        // 3. explicit_readonly=true without open_mode=1 opens with isReadOnly=false in sqlite-jdbc 3.49.1.0 -> poolReadOnly = false
        val explicitRoDs =
            sampleDs.copy(name = "sqlite_explicit", properties = DatasourceProperties(jdbc = mapOf("explicit_readonly" to "true")))
        val (ro3, m3) = queryMarker(explicitRoDs)
        ro3 shouldBe false
        m3 shouldBe "sqlite-open-mode-marker"

        // 3b. open_mode=65 (SQLITE_OPEN_READONLY | SQLITE_OPEN_URI) -> poolReadOnly = true
        val uriRoDs = sampleDs.copy(name = "sqlite_uri_ro", properties = DatasourceProperties(jdbc = mapOf("open_mode" to "65")))
        val (ro3b, m3b) = queryMarker(uriRoDs)
        ro3b shouldBe true
        m3b shouldBe "sqlite-open-mode-marker"

        // 4. Writable open_mode=2 -> poolReadOnly = false
        val rwModeCfg = adapter.buildHikariConfig(sampleDs.copy(properties = DatasourceProperties(jdbc = mapOf("open_mode" to "2"))))
        rwModeCfg.isReadOnly shouldBe false

        // 5. POSIX 0444 read-only file opened without open_mode=1 -> poolReadOnly = false, reads cleanly under PRAGMA query_only
        Files.setPosixFilePermissions(dbFile, PosixFilePermissions.fromString("r--r--r--"))
        try {
            val posixDs = sampleDs.copy(name = "sqlite_posix", properties = DatasourceProperties())
            val (ro5, m5) = queryMarker(posixDs)
            ro5 shouldBe false
            m5 shouldBe "sqlite-open-mode-marker"
        } finally {
            Files.setPosixFilePermissions(dbFile, PosixFilePermissions.fromString("rw-r--r--"))
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `checkCertifiedSourcesWithDeadline covers PG statement_timeout, callback fallback, interrupt, and defaults`() {
        val tracker = CertificationEventTracker()
        val poolManager = ConnectionPoolManager()

        // 1. PostgreSQL metadata connection path: SET LOCAL statement_timeout, autoCommit save/restore, readLiveCertificationRows
        val pgRs = mockk<java.sql.ResultSet>(relaxed = true)
        every { pgRs.next() } returnsMany listOf(true, false)
        every { pgRs.getString("name") } returns "ro_pg"
        every { pgRs.getObject("incarnation_id", UUID::class.java) } returns inc1
        every { pgRs.getLong("generation") } returns 1L
        every { pgRs.getBoolean("is_certified") } returns true
        val pgPs = mockk<PreparedStatement>(relaxed = true)
        every { pgPs.executeQuery() } returns pgRs
        val pgSt = mockk<java.sql.Statement>(relaxed = true)
        val pgMeta = mockk<java.sql.DatabaseMetaData> { every { databaseProductName } returns "PostgreSQL" }
        val pgConn = mockk<Connection>(relaxed = true)
        every { pgConn.metaData } returns pgMeta
        every { pgConn.autoCommit } returns true
        every { pgConn.createStatement() } returns pgSt
        every { pgConn.prepareStatement(any()) } returns pgPs
        every { pgConn.createArrayOf("text", any()) } returns mockk(relaxed = true)
        val pgDs = mockk<javax.sql.DataSource> { every { connection } returns pgConn }
        val pgQueries =
            DatasourceCertificationQueries(
                NamedParameterJdbcTemplate(JdbcTemplate(pgDs)),
                RowMapper { _, _ -> sampleRow() },
                "d.name",
            )
        val pgCoord =
            CertifiedDatasourceLeaseCoordinator(
                queries = pgQueries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )
        val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
        val pgRes =
            pgCoord.checkCertifiedSourcesWithDeadline(
                workspaceId = wsId,
                sources = listOf(s1),
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                nanoClock = System::nanoTime,
            ) as ScopedCertificationBatchResult.Resolved
        pgRes.statuses[s1] shouldBe ScopedCertificationStatus.CERTIFIED

        // 2. Non-JdbcTemplate JdbcOperations ConnectionCallback fallback path
        val cbOps = mockk<org.springframework.jdbc.core.JdbcOperations>()
        every { cbOps.execute(any<org.springframework.jdbc.core.ConnectionCallback<List<LiveCertificationRow>?>>()) } answers {
            val cb = firstArg<org.springframework.jdbc.core.ConnectionCallback<List<LiveCertificationRow>?>>()
            every { pgRs.next() } returnsMany listOf(true, false)
            cb.doInConnection(pgConn)
        }
        val cbQueries =
            DatasourceCertificationQueries(
                NamedParameterJdbcTemplate(cbOps),
                RowMapper { _, _ -> sampleRow() },
                "d.name",
            )
        val cbCoord =
            CertifiedDatasourceLeaseCoordinator(
                queries = cbQueries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )
        val cbRes =
            cbCoord.checkCertifiedSourcesWithDeadline(
                workspaceId = wsId,
                sources = listOf(s1),
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                nanoClock = System::nanoTime,
            ) as ScopedCertificationBatchResult.Resolved
        cbRes.statuses[s1] shouldBe ScopedCertificationStatus.CERTIFIED

        // 3. Interrupted caller in awaitBoundedBatch returns RegisterUnavailable cleanly
        val blockLatch = CountDownLatch(1)
        val intDs =
            mockk<javax.sql.DataSource> {
                every { connection } answers {
                    blockLatch.await(2, TimeUnit.SECONDS)
                    pgConn
                }
            }
        val intQueries =
            DatasourceCertificationQueries(
                NamedParameterJdbcTemplate(JdbcTemplate(intDs)),
                RowMapper { _, _ -> sampleRow() },
                "d.name",
            )
        val intCoord =
            CertifiedDatasourceLeaseCoordinator(
                queries = intQueries,
                poolManager = poolManager,
                certificationEvents = tracker,
                buildPool = { fakePool(it.incarnationId, it.generation) },
                onPoolRebuild = {},
            )
        Thread.currentThread().interrupt()
        val intRes =
            try {
                intCoord.checkCertifiedSourcesWithDeadline(
                    workspaceId = wsId,
                    sources = listOf(s1),
                    deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                    nanoClock = System::nanoTime,
                )
            } finally {
                Thread.interrupted()
                blockLatch.countDown()
            }
        intRes shouldBe ScopedCertificationBatchResult.RegisterUnavailable

        // 4. DatasourceRegistry default checkCertifiedSources overloads (empty, expired, positive deadline)
        val minimalRegistry = mockk<DatasourceRegistry>(relaxed = true)
        every { minimalRegistry.checkCertifiedSources(any(), any(), any<Int>()) } answers { callOriginal() }
        every { minimalRegistry.checkCertifiedSources(any(), any(), isNull()) } answers { callOriginal() }
        every { minimalRegistry.checkCertifiedSources(any(), any(), any<Long>(), any()) } answers { callOriginal() }
        minimalRegistry.checkCertifiedSources(wsId, emptyList(), null) shouldBe
            ScopedCertificationBatchResult.Resolved(emptyMap())
        minimalRegistry.checkCertifiedSources(wsId, emptyList(), System.nanoTime() + 1_000_000L) shouldBe
            ScopedCertificationBatchResult.Resolved(emptyMap())
        minimalRegistry.checkCertifiedSources(wsId, listOf(s1), System.nanoTime() - 1L) shouldBe
            ScopedCertificationBatchResult.RegisterUnavailable
        minimalRegistry.checkCertifiedSources(wsId, listOf(s1), System.nanoTime() + 500_000_000L) shouldBe
            ScopedCertificationBatchResult.RegisterUnavailable

        poolManager.close()
    }

    @Test
    fun `checkCertifiedSourcesWithDeadline runs blocking Statement cancel off-caller on deadline and interrupt`() {
        verifyOffCallerCancelBarrier(wsId, inc1, sampleRow()) { q -> fakePool(q.incarnationId, q.generation) }
    }

    @Test
    fun `checkCertifiedSourcesWithDeadline guards preparation expiry and failures before executeQuery`() {
        verifyPrepExpiryFailureAndRecovery(wsId, inc1, sampleRow()) { q -> fakePool(q.incarnationId, q.generation) }
    }
}

private fun awaitLatchIgnoringInterrupt(
    latch: CountDownLatch,
    seconds: Long = 5L,
) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
    while (System.nanoTime() < end) {
        try {
            if (latch.await(end - System.nanoTime(), TimeUnit.NANOSECONDS)) return
        } catch (_: InterruptedException) {
            // Models a blocking JDBC driver call that only unblocks on cancel or completion.
        }
    }
}

private fun awaitAtomicCount(
    counter: AtomicInteger,
    expected: Int,
) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    while (counter.get() < expected && System.nanoTime() < end) {
        Thread.sleep(5)
    }
    counter.get() shouldBe expected
}

private fun newDeadlineCoordinator(
    ds: javax.sql.DataSource,
    tracker: CertificationEventTracker,
    poolManager: ConnectionPoolManager,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
): CertifiedDatasourceLeaseCoordinator =
    CertifiedDatasourceLeaseCoordinator(
        queries =
            DatasourceCertificationQueries(
                NamedParameterJdbcTemplate(JdbcTemplate(ds)),
                RowMapper { _, _ -> row },
                "d.name",
            ),
        poolManager = poolManager,
        certificationEvents = tracker,
        buildPool = buildPool,
        onPoolRebuild = {},
    )

private fun verifyOffCallerCancelBarrier(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
) {
    val logger = LoggerFactory.getLogger(CertificationEventTracker::class.java) as LogbackLogger
    val appender = SnapshotListAppender()
    logger.addAppender(appender)
    val poolManager = ConnectionPoolManager()
    val safetyPool =
        java.util.concurrent.Executors
            .newSingleThreadScheduledExecutor()
    try {
        for (triggerByInterrupt in listOf(false, true)) {
            runSingleOffCallerCancelCase(wsId, inc1, row, buildPool, poolManager, safetyPool, appender, triggerByInterrupt)
        }
    } finally {
        safetyPool.shutdownNow()
        logger.detachAppender(appender)
        poolManager.close()
    }
}

@Suppress("LongParameterList", "LongMethod")
private fun runSingleOffCallerCancelCase(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
    poolManager: ConnectionPoolManager,
    safetyPool: java.util.concurrent.ScheduledExecutorService,
    appender: SnapshotListAppender,
    triggerByInterrupt: Boolean,
) {
    val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
    val tracker = CertificationEventTracker()
    val execEntered = CountDownLatch(1)
    val execRelease = CountDownLatch(1)
    val cancelEntered = CountDownLatch(1)
    val releaseCancel = CountDownLatch(1)
    val cancelCount = AtomicInteger(0)
    val psCloseCount = AtomicInteger(0)
    val arrayFreeCount = AtomicInteger(0)
    val connCloseCount = AtomicInteger(0)
    val heldArray = mockk<SqlArray>(relaxed = true)
    every { heldArray.free() } answers { arrayFreeCount.incrementAndGet() }
    val heldPs = mockk<PreparedStatement>(relaxed = true)
    every { heldPs.executeQuery() } answers {
        execEntered.countDown()
        awaitLatchIgnoringInterrupt(execRelease)
        throw SQLException("canceling statement due to user request")
    }
    every { heldPs.cancel() } answers {
        cancelCount.incrementAndGet()
        cancelEntered.countDown()
        releaseCancel.await(5, TimeUnit.SECONDS)
        execRelease.countDown()
    }
    every { heldPs.close() } answers { psCloseCount.incrementAndGet() }
    val heldConn = mockk<Connection>(relaxed = true)
    every { heldConn.metaData } returns null
    every { heldConn.prepareStatement(any()) } returns heldPs
    every { heldConn.createArrayOf("text", any()) } returns heldArray
    every { heldConn.close() } answers { connCloseCount.incrementAndGet() }
    val heldCoord = newDeadlineCoordinator(mockk { every { connection } returns heldConn }, tracker, poolManager, row, buildPool)

    val callerThread = Thread.currentThread()
    val interrupter =
        if (triggerByInterrupt) {
            safetyPool.schedule(
                { if (execEntered.await(2, TimeUnit.SECONDS)) callerThread.interrupt() },
                10L,
                TimeUnit.MILLISECONDS,
            )
        } else {
            null
        }
    val safetyRelease = safetyPool.schedule({ releaseCancel.countDown() }, 750L, TimeUnit.MILLISECONDS)
    val unrBefore = appender.messages().count { it.contains("event=datasource.certification_unreadable") }
    val t0 = System.nanoTime()
    val budgetMs = if (triggerByInterrupt) 2_000L else 120L
    val res =
        try {
            heldCoord.checkCertifiedSourcesWithDeadline(
                workspaceId = wsId,
                sources = listOf(s1),
                deadlineNanos = t0 + TimeUnit.MILLISECONDS.toNanos(budgetMs),
                nanoClock = System::nanoTime,
            )
        } finally {
            if (triggerByInterrupt) Thread.interrupted() shouldBe true
        }
    res shouldBe ScopedCertificationBatchResult.RegisterUnavailable
    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) shouldBeLessThan 450L
    cancelEntered.await(2, TimeUnit.SECONDS) shouldBe true
    (releaseCancel.count == 1L) shouldBe true
    safetyRelease.cancel(false)
    interrupter?.cancel(false)
    releaseCancel.countDown()
    awaitAtomicCount(connCloseCount, 1)
    psCloseCount.get() shouldBe 1
    arrayFreeCount.get() shouldBe 1
    cancelCount.get() shouldBe 1
    appender.messages().count { it.contains("event=datasource.certification_unreadable") } shouldBe (unrBefore + 1)
}

private fun verifyPrepExpiryFailureAndRecovery(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
) {
    val logger = LoggerFactory.getLogger(CertificationEventTracker::class.java) as LogbackLogger
    val appender = SnapshotListAppender()
    logger.addAppender(appender)
    val poolManager = ConnectionPoolManager()
    val tracker = CertificationEventTracker()
    tracker.recordMissing("ro_pg", inc1, 1L)
    val unrCount = { appender.messages().count { it.contains("event=datasource.certification_unreadable") } }
    try {
        val unrBefore = unrCount()
        verifyHeldPrepareStatementExpiry(wsId, inc1, row, buildPool, poolManager, tracker, unrBefore, unrCount)
        verifyHeldArrayCreationExpiry(wsId, inc1, row, buildPool, poolManager, tracker, unrBefore, unrCount)
        verifyPrepAndArrayFailures(wsId, inc1, row, buildPool, poolManager, tracker, unrBefore, unrCount)
        verifyExecuteQueryFailureAndRearm(wsId, inc1, row, buildPool, poolManager, tracker, unrBefore, unrCount)
    } finally {
        logger.detachAppender(appender)
        poolManager.close()
    }
}

@Suppress("LongParameterList")
private fun verifyHeldPrepareStatementExpiry(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
    poolManager: ConnectionPoolManager,
    tracker: CertificationEventTracker,
    unrBefore: Int,
    unrCount: () -> Int,
) {
    val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
    val prepEntered = CountDownLatch(1)
    val releasePrep = CountDownLatch(1)
    val prepExecCount = AtomicInteger(0)
    val prepPsClose = AtomicInteger(0)
    val prepConnClose = AtomicInteger(0)
    val prepPs = mockk<PreparedStatement>(relaxed = true)
    every { prepPs.executeQuery() } answers {
        prepExecCount.incrementAndGet()
        mockk(relaxed = true)
    }
    every { prepPs.close() } answers { prepPsClose.incrementAndGet() }
    val prepConn = mockk<Connection>(relaxed = true)
    every { prepConn.metaData } returns null
    every { prepConn.prepareStatement(any()) } answers {
        prepEntered.countDown()
        awaitLatchIgnoringInterrupt(releasePrep)
        prepPs
    }
    every { prepConn.createArrayOf("text", any()) } returns mockk(relaxed = true)
    every { prepConn.close() } answers { prepConnClose.incrementAndGet() }
    val coord = newDeadlineCoordinator(mockk { every { connection } returns prepConn }, tracker, poolManager, row, buildPool)
    val t1 = System.nanoTime()
    coord.checkCertifiedSourcesWithDeadline(wsId, listOf(s1), t1 + TimeUnit.MILLISECONDS.toNanos(120), System::nanoTime) shouldBe
        ScopedCertificationBatchResult.RegisterUnavailable
    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1) shouldBeLessThan 450L
    prepEntered.await(2, TimeUnit.SECONDS) shouldBe true
    releasePrep.countDown()
    awaitAtomicCount(prepConnClose, 1)
    prepExecCount.get() shouldBe 0
    prepPsClose.get() shouldBe 1
    unrCount() shouldBe unrBefore
    tracker.trackedMissingGenerations(inc1) shouldBe setOf(1L)
}

@Suppress("LongParameterList")
private fun verifyHeldArrayCreationExpiry(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
    poolManager: ConnectionPoolManager,
    tracker: CertificationEventTracker,
    unrBefore: Int,
    unrCount: () -> Int,
) {
    val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
    val arrEntered = CountDownLatch(1)
    val releaseArr = CountDownLatch(1)
    val arrExecCount = AtomicInteger(0)
    val arrPsClose = AtomicInteger(0)
    val arrFreeCount = AtomicInteger(0)
    val arrConnClose = AtomicInteger(0)
    val heldArr = mockk<SqlArray>(relaxed = true)
    every { heldArr.free() } answers { arrFreeCount.incrementAndGet() }
    val arrPs = mockk<PreparedStatement>(relaxed = true)
    every { arrPs.executeQuery() } answers {
        arrExecCount.incrementAndGet()
        mockk(relaxed = true)
    }
    every { arrPs.close() } answers { arrPsClose.incrementAndGet() }
    val arrConn = mockk<Connection>(relaxed = true)
    every { arrConn.metaData } returns null
    every { arrConn.prepareStatement(any()) } returns arrPs
    every { arrConn.createArrayOf("text", any()) } answers {
        arrEntered.countDown()
        awaitLatchIgnoringInterrupt(releaseArr)
        heldArr
    }
    every { arrConn.close() } answers { arrConnClose.incrementAndGet() }
    val coord = newDeadlineCoordinator(mockk { every { connection } returns arrConn }, tracker, poolManager, row, buildPool)
    val t2 = System.nanoTime()
    coord.checkCertifiedSourcesWithDeadline(wsId, listOf(s1), t2 + TimeUnit.MILLISECONDS.toNanos(120), System::nanoTime) shouldBe
        ScopedCertificationBatchResult.RegisterUnavailable
    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t2) shouldBeLessThan 450L
    arrEntered.await(2, TimeUnit.SECONDS) shouldBe true
    releaseArr.countDown()
    awaitAtomicCount(arrConnClose, 1)
    arrExecCount.get() shouldBe 0
    arrFreeCount.get() shouldBe 1
    arrPsClose.get() shouldBe 1
    unrCount() shouldBe unrBefore
    tracker.trackedMissingGenerations(inc1) shouldBe setOf(1L)
}

@Suppress("LongParameterList")
private fun verifyPrepAndArrayFailures(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
    poolManager: ConnectionPoolManager,
    tracker: CertificationEventTracker,
    unrBefore: Int,
    unrCount: () -> Int,
) {
    val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
    val deadline = { System.nanoTime() + TimeUnit.SECONDS.toNanos(2) }
    val failPrepConnClose = AtomicInteger(0)
    val failPrepConn = mockk<Connection>(relaxed = true)
    every { failPrepConn.metaData } returns null
    every { failPrepConn.prepareStatement(any()) } throws SQLException("prepareStatement failed")
    every { failPrepConn.close() } answers { failPrepConnClose.incrementAndGet() }
    newDeadlineCoordinator(mockk { every { connection } returns failPrepConn }, tracker, poolManager, row, buildPool)
        .checkCertifiedSourcesWithDeadline(wsId, listOf(s1), deadline(), System::nanoTime) shouldBe
        ScopedCertificationBatchResult.RegisterUnavailable
    failPrepConnClose.get() shouldBe 1
    unrCount() shouldBe unrBefore
    tracker.trackedMissingGenerations(inc1) shouldBe setOf(1L)

    val failArrExec = AtomicInteger(0)
    val failArrPsClose = AtomicInteger(0)
    val failArrConnClose = AtomicInteger(0)
    val failArrPs = mockk<PreparedStatement>(relaxed = true)
    every { failArrPs.executeQuery() } answers {
        failArrExec.incrementAndGet()
        mockk(relaxed = true)
    }
    every { failArrPs.close() } answers { failArrPsClose.incrementAndGet() }
    val failArrConn = mockk<Connection>(relaxed = true)
    every { failArrConn.metaData } returns null
    every { failArrConn.prepareStatement(any()) } returns failArrPs
    every { failArrConn.createArrayOf("text", any()) } throws SQLException("createArrayOf failed")
    every { failArrConn.close() } answers { failArrConnClose.incrementAndGet() }
    newDeadlineCoordinator(mockk { every { connection } returns failArrConn }, tracker, poolManager, row, buildPool)
        .checkCertifiedSourcesWithDeadline(wsId, listOf(s1), deadline(), System::nanoTime) shouldBe
        ScopedCertificationBatchResult.RegisterUnavailable
    failArrExec.get() shouldBe 0
    failArrPsClose.get() shouldBe 1
    failArrConnClose.get() shouldBe 1
    unrCount() shouldBe unrBefore
    tracker.trackedMissingGenerations(inc1) shouldBe setOf(1L)
}

@Suppress("LongParameterList")
private fun verifyExecuteQueryFailureAndRearm(
    wsId: UUID,
    inc1: UUID,
    row: DatasourceRow,
    buildPool: (QualifiedDatasourceRow) -> ConnectionPool,
    poolManager: ConnectionPoolManager,
    tracker: CertificationEventTracker,
    unrBefore: Int,
    unrCount: () -> Int,
) {
    val s1 = ExpectedDatasourceIncarnation("ro_pg", inc1)
    val deadline = { System.nanoTime() + TimeUnit.SECONDS.toNanos(2) }
    val execShouldFail = AtomicBoolean(true)
    val recRs = mockk<ResultSet>(relaxed = true)
    every { recRs.getString("name") } returns "ro_pg"
    every { recRs.getObject("incarnation_id", UUID::class.java) } returns inc1
    every { recRs.getLong("generation") } returns 1L
    every { recRs.getBoolean("is_certified") } returns true
    val recPs = mockk<PreparedStatement>(relaxed = true)
    every { recPs.executeQuery() } answers {
        if (execShouldFail.get()) throw SQLException("permission denied for table pages_source_certifications", "42501")
        every { recRs.next() } returnsMany listOf(true, false)
        recRs
    }
    val recConn = mockk<Connection>(relaxed = true)
    every { recConn.metaData } returns null
    every { recConn.prepareStatement(any()) } returns recPs
    every { recConn.createArrayOf("text", any()) } returns mockk(relaxed = true)
    val recCoord = newDeadlineCoordinator(mockk { every { connection } returns recConn }, tracker, poolManager, row, buildPool)

    recCoord.checkCertifiedSourcesWithDeadline(wsId, listOf(s1), deadline(), System::nanoTime) shouldBe
        ScopedCertificationBatchResult.RegisterUnavailable
    unrCount() shouldBe (unrBefore + 1)
    tracker.trackedMissingGenerations(inc1) shouldBe setOf(1L)

    execShouldFail.set(false)
    val recovered =
        recCoord
            .checkCertifiedSourcesWithDeadline(wsId, listOf(s1), deadline(), System::nanoTime)
            .shouldBeInstanceOf<ScopedCertificationBatchResult.Resolved>()
    recovered.statuses[s1] shouldBe ScopedCertificationStatus.CERTIFIED

    execShouldFail.set(true)
    recCoord.checkCertifiedSourcesWithDeadline(wsId, listOf(s1), deadline(), System::nanoTime) shouldBe
        ScopedCertificationBatchResult.RegisterUnavailable
    unrCount() shouldBe (unrBefore + 2)
}
