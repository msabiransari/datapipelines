package co.datapipelines.datasources

import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
}
