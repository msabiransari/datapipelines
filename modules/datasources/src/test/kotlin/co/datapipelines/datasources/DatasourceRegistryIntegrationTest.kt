package co.datapipelines.datasources

import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.PoolRetirementCause
import co.datapipelines.datasources.pooling.PoolRetirementObserver
import co.datapipelines.datasources.pooling.ProjectionRepairReadResult
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider
import co.datapipelines.datasources.pooling.ReapOutcome
import co.datapipelines.logcapture.capturingLogs
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

/**
 * [DefaultDatasourceRegistry] end to end: metadata in a real Postgres, a reachable **H2**
 * user datasource (in-memory, so no second container), and the credential lifecycle §7.4
 * describes — encrypt on save, decrypt once at pool build, lease a real connection, and the
 * §6.2 in-use delete guard.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // one registry contract over one Postgres metadata store and one H2 user datasource
class DatasourceRegistryIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var owner: UUID

    private val encryptor = testEncryptor()

    /**
     * Binds the JDBC template to the module's shared, already-migrated container, over its
     * **pooled** source (round 062). This template carries only the metadata-schema fixtures
     * and reads; the pools this suite is actually about are the ones the registry builds for
     * the datasources UNDER test, which are untouched by this and stay real Hikari pools.
     */
    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.pooledDataSource())
    }

    @BeforeEach
    fun setUp() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE datasources, users CASCADE")
        owner = insertUser()
    }

    /** One any-version reference (061/T79) — the delete guard's unit is the NODE, with its version. */
    private fun reference(
        pipeline: String,
        version: Int = 1,
        nodeId: String = "n1",
    ) = DatasourceReference(
        pipelineName = pipeline,
        pipelineVersion = version,
        versionStatus = "RELEASED",
        nodeId = nodeId,
        workspaceId = java.util.UUID(0, 1),
    )

    private fun registry(
        references: DatasourceReferences = DatasourceReferences.NONE,
        auditSink: DatasourceAuditSink = DatasourceAuditSink.NONE,
        invalidation: PoolInvalidationPublisher = PoolInvalidationPublisher.NONE,
        lakeTables: LakeTableCatalog = LakeTableCatalog.NONE,
        lakeViewRecorder: LakeViewOutcomeRecorder = LakeViewOutcomeRecorder.NONE,
        retirementObserver: PoolRetirementObserver = PoolRetirementObserver.NONE,
    ): DefaultDatasourceRegistry =
        DefaultDatasourceRegistry(
            DatasourceRepository(jdbc),
            encryptor,
            references = references,
            auditSink = auditSink,
            invalidation = invalidation,
            lakeTables = lakeTables,
            lakeViewRecorder = lakeViewRecorder,
            retirementObserver = retirementObserver,
        )

    @Test
    fun `save encrypts the credential and get never returns it`() {
        val registry = registry()
        val stored = registry.save(Fixtures.h2(name = "warehouse", secret = "topsecret"), owner)

        // Neither the returned object nor a subsequent get carries the plaintext.
        stored.secret.shouldBeNull()
        registry
            .get("warehouse")
            .shouldNotBeNull()
            .secret
            .shouldBeNull()
        // The row on disk holds ciphertext, not the plaintext.
        val onDisk =
            jdbc.queryForObject(
                "SELECT encode(credential_encrypted, 'hex') FROM datasources WHERE name = 'warehouse'",
                emptyMap<String, Any>(),
                String::class.java,
            )
        checkNotNull(onDisk).contains("topsecret".toByteArray().joinToString("") { "%02x".format(it) }) shouldBe false
    }

    @Test
    fun `poolFor builds a real pool - decrypting once - and leases a working connection`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "live", secret = "pw"), owner)

        val datasource = registry.get("live").shouldNotBeNull()
        registry.poolFor(datasource).leaseConnection().use { connection ->
            connection.createStatement().use { st ->
                st.executeQuery("SELECT 1").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 1
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource("DUCKDB,true", "DUCKDB,false", "LAKE,true", "LAKE,false")
    fun `a one slot DuckDB family pool cleans up early-close and failed streams`(
        dialect: Dialect,
        autoCommit: Boolean,
        @TempDir scratch: Path,
    ) {
        val url = "jdbc:duckdb:${scratch.resolve("local.duckdb")}"
        val external = scratch.resolve("external.duckdb")
        DriverManager.getConnection(url).use { it.executeFixture("CREATE TABLE marker (id BIGINT PRIMARY KEY)") }
        if (dialect == Dialect.LAKE) {
            DriverManager.getConnection("jdbc:duckdb:$external").use {
                it.executeFixture("CREATE TABLE external_marker AS SELECT 7 AS id")
            }
        }
        val datasource =
            Datasource(
                name = "streaming_test",
                displayName = "Streaming test",
                dialect = dialect,
                jdbcUrl = url,
                credentialKind = CredentialKind.NONE,
                properties =
                    DatasourceProperties(
                        hikari = mapOf("maximumPoolSize" to 1, "minimumIdle" to 1, "autoCommit" to autoCommit),
                        jdbc = mapOf("jdbc_stream_results" to "true"),
                        dialect = if (dialect == Dialect.LAKE) mapOf("attach" to "attached=$external") else emptyMap(),
                    ),
            )
        val roots = DatasourceFileRoots(listOf(scratch))
        val service =
            DefaultDatasourceRegistry(
                DatasourceRepository(jdbc),
                encryptor,
                validator = DatasourceValidator(fileRoots = roots),
                fileRoots = roots,
            )
        try {
            service.validate(datasource).errors shouldBe emptyList()
            val registered = service.save(datasource, owner)
            val pool = service.poolFor(registered)
            exerciseSuccessfulBorrow(pool, autoCommit)
            exerciseFailedBorrow(pool, autoCommit)
            assertNextBorrow(pool, dialect, autoCommit)
        } finally {
            service.shutdown()
        }
    }

    private fun exerciseSuccessfulBorrow(
        pool: ConnectionPool,
        autoCommit: Boolean,
    ) {
        pool.leaseConnection().use { connection ->
            connection.autoCommit shouldBe autoCommit
            connection.firstOf("SELECT range FROM range(4_000_000)") shouldBe 0L
            if (autoCommit) {
                connection.executeFixture("INSERT INTO marker VALUES (1)")
            } else {
                connection.firstOf("INSERT INTO marker SELECT range + 1 FROM range(10_000) RETURNING id")
                connection.commit()
            }
        }
    }

    private fun exerciseFailedBorrow(
        pool: ConnectionPool,
        autoCommit: Boolean,
    ) {
        pool.leaseConnection().use { connection ->
            connection.autoCommit shouldBe autoCommit
            connection.markerSummary() shouldBe expectedSummary(autoCommit)
            if (!autoCommit) connection.executeFixture("INSERT INTO marker VALUES (-1)")
            connection.createStatement().use { statement ->
                val sql =
                    "SELECT CASE WHEN range < 3_000_000 THEN range ELSE error('fixture fetch failed') END FROM range(4_000_000)"
                statement.executeQuery(sql).use { rows ->
                    rows.next() shouldBe true
                    var further = 0
                    val e = shouldThrow<SQLException> { while (rows.next()) further++ }
                    further shouldBeGreaterThan 0
                    e.message shouldContain "fixture fetch failed"
                }
            }
        }
    }

    private fun assertNextBorrow(
        pool: ConnectionPool,
        dialect: Dialect,
        autoCommit: Boolean,
    ) {
        pool.leaseConnection().use { connection ->
            connection.autoCommit shouldBe autoCommit
            connection.markerSummary() shouldBe expectedSummary(autoCommit)
            connection.executeFixture("INSERT INTO marker VALUES (20_000)")
            if (!autoCommit) connection.commit()
            if (dialect == Dialect.LAKE) {
                connection.firstOf("SELECT id FROM attached.external_marker") shouldBe 7L
                shouldThrow<SQLException> { connection.executeFixture("INSERT INTO attached.external_marker VALUES (8)") }
                    .message shouldContain "read-only"
            }
        }
    }

    private fun expectedSummary(autoCommit: Boolean) = if (autoCommit) 1L to 1L else 10_000L to 50_005_000L

    private fun Connection.markerSummary(): Pair<Long, Long> =
        createStatement().use { statement ->
            statement.executeQuery("SELECT count(*), sum(id) FROM marker").use { rows ->
                rows.next() shouldBe true
                rows.getLong(1) to rows.getLong(2)
            }
        }

    /** The first row's first column; the rest of the stream is closed unread. */
    private fun Connection.firstOf(sql: String): Long =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                rows.next() shouldBe true
                rows.getLong(1)
            }
        }

    private fun Connection.executeFixture(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    // ------------------ 158 (#129): the all-refused LAKE registry refuses the pool build

    @Test
    fun `an all-refused lake registry refuses the pool build - catalogued, and recorded per table`() {
        // #129: every registered table emission-refused means no schema, no view and (now) no
        // search path — a built pool would serve nothing. The registry records each refusal on
        // its row and refuses the build with the catalogued, actionable error instead.
        val recorded = mutableListOf<Pair<String, String?>>()
        val registry =
            registry(
                lakeTables =
                    LakeTableCatalog {
                        listOf(
                            LakeRegisteredTable(listOf("a", "b", "c"), "unmappable", "parquet", "s3://b/t.parquet"),
                            LakeRegisteredTable(listOf("nyc"), "badlocation", "parquet", "https://evil.example/x.parquet"),
                        )
                    },
                lakeViewRecorder =
                    LakeViewOutcomeRecorder { _, namespace, table, error ->
                        recorded += (namespace + table).joinToString(".") to error
                    },
            )
        registry.save(
            Datasource(
                name = "lake_all_refused",
                displayName = "Lake",
                dialect = Dialect.LAKE,
                jdbcUrl = "jdbc:duckdb::memory:",
                credentialKind = CredentialKind.NONE,
            ),
            owner,
        )

        val failure =
            shouldThrow<DatapipelinesException> {
                registry.poolFor(registry.get("lake_all_refused").shouldNotBeNull())
            }

        assertAll(
            { failure.code shouldBe DatasourceErrorCodes.LAKE_NO_HEALTHY_TABLES },
            { failure.message.shouldNotBeNull() shouldContain "a.b.c.unmappable" },
            { failure.message.shouldNotBeNull() shouldContain "nyc.badlocation" },
            { failure.message.shouldNotBeNull() shouldContain "3-segment namespace" },
            // Both refusals were recorded on their rows before the refusal was raised.
            { recorded.map { it.first } shouldContainExactlyInAnyOrder listOf("a.b.c.unmappable", "nyc.badlocation") },
            { recorded.all { it.second != null } shouldBe true },
        )
    }

    @Test
    fun `a partially refused lake registry still builds - per-table isolation is exactly that case`() {
        val recorded = mutableListOf<Pair<String, String?>>()
        val trips =
            java.io.File.createTempFile("trips", ".parquet").apply {
                deleteOnExit()
                java.sql.DriverManager.getConnection("jdbc:duckdb:").use { connection ->
                    connection.createStatement().use {
                        it.execute("COPY (SELECT 1 AS id) TO '$absolutePath' (FORMAT PARQUET)")
                    }
                }
            }
        val registry =
            registry(
                lakeTables =
                    LakeTableCatalog {
                        listOf(
                            LakeRegisteredTable(listOf("nyc"), "trips", "parquet", "file://${trips.absolutePath}"),
                            LakeRegisteredTable(listOf("a", "b", "c"), "unmappable", "parquet", "s3://b/t.parquet"),
                        )
                    },
                lakeViewRecorder =
                    LakeViewOutcomeRecorder { _, namespace, table, error ->
                        recorded += (namespace + table).joinToString(".") to error
                    },
            )
        registry.save(
            Datasource(
                name = "lake_partial",
                displayName = "Lake",
                dialect = Dialect.LAKE,
                jdbcUrl = "jdbc:duckdb::memory:",
                credentialKind = CredentialKind.NONE,
            ),
            owner,
        )

        // Two namespaces → no search path; the healthy table answers qualified.
        registry.poolFor(registry.get("lake_partial").shouldNotBeNull()).leaseConnection().use { connection ->
            connection.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM \"nyc\".\"trips\"").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 1
                }
            }
        }
        recorded.map { it.first } shouldContainExactlyInAnyOrder listOf("a.b.c.unmappable")
    }

    // ------------------ readonly flag (workspaces design §6; writable via the D8-gated save since the surfaces slice)

    @Test
    fun `is_readonly is persisted by save in both directions - the surfaces slice's writable flag`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "flagged", secret = "pw", isReadonly = true), owner)

        registry.get("flagged").shouldNotBeNull().isReadonly shouldBe true

        // A save carrying the flag persists it (the flag write crosses the same save path
        // that evicts the pool); the WEB layer's absent-flag-keeps-stored rule is enforced
        // by the controller reading the stored row first — this module persists what it is
        // handed, by design.
        registry.save(Fixtures.h2(name = "flagged", secret = "pw2", isReadonly = false), owner)
        jdbc.queryForObject(
            "SELECT is_readonly FROM datasources WHERE name = 'flagged'",
            emptyMap<String, Any>(),
            Boolean::class.java,
        ) shouldBe false
        registry.save(Fixtures.h2(name = "flagged", secret = "pw3", isReadonly = true), owner)
        jdbc.queryForObject(
            "SELECT is_readonly FROM datasources WHERE name = 'flagged'",
            emptyMap<String, Any>(),
            Boolean::class.java,
        ) shouldBe true
    }

    @Test
    fun `getLive sees a row-level readonly flip immediately - past the metadata cache (D10)`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "flippy", secret = "pw"), owner)
        // Warm the cache with the writable entry — this is exactly what save-time validation
        // read when the pipeline was saved.
        registry.get("flippy").shouldNotBeNull().isReadonly shouldBe false

        // A manual SQL flip never crosses the save boundary, so no invalidation fires; within
        // the 60s TTL the cached get() still serves the pre-flip entry — but the executor's
        // LIVE read must see the flip NOW, or the D10 flip window ships the write.
        jdbc.update("UPDATE datasources SET is_readonly = TRUE WHERE name = 'flippy'", emptyMap<String, Any>())

        registry.getLive("flippy").shouldNotBeNull().isReadonly shouldBe true
    }

    @Test
    fun `isReadonlyLive is the flag-only live read - sees a row-level flip, and null for an out-of-band soft-delete (044 F2 F7)`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "flagged_live", secret = "pw"), owner)
        registry.get("flagged_live") // warm the cache with the writable entry

        jdbc.update("UPDATE datasources SET is_readonly = TRUE WHERE name = 'flagged_live'", emptyMap<String, Any>())

        // The executor backstop's actual read: flag-only, live, three-valued.
        registry.isReadonlyLive("flagged_live") shouldBe true
        // The un-flip direction reads live too — F4's both-directions rule at the primitive level.
        jdbc.update("UPDATE datasources SET is_readonly = FALSE WHERE name = 'flagged_live'", emptyMap<String, Any>())
        registry.isReadonlyLive("flagged_live") shouldBe false

        // The D10 channel's other half: a row-level soft-delete makes the live read NULL while
        // the cached entry survives — the backstop's "absent ⇒ refuse" case is fed by exactly this.
        jdbc.update("UPDATE datasources SET is_deleted = TRUE WHERE name = 'flagged_live'", emptyMap<String, Any>())
        registry.isReadonlyLive("flagged_live") shouldBe null
        registry.get("flagged_live").shouldNotBeNull() // the cached view still serves it
    }

    @Test
    fun `getVisibleLive sees a row-level flip immediately while getVisible serves the cache (044 F4)`() {
        val registry = registry()
        val workspace = insertWorkspace("live_ws")
        registry.save(Fixtures.h2(name = "bound_live", secret = "pw").copy(ownerWorkspaceId = workspace), owner)
        // D-R7: OWNING a datasource is not SEEING it. Visibility is the grant, and the
        // application layer writes it at registration (`DatasourceCreateService`); this suite
        // drives the registry directly, so it writes its own.
        grant("bound_live", workspace)
        // Warm the visibility cache with the writable entry — what a save validated against.
        registry.getVisible("bound_live", workspace).shouldNotBeNull().isReadonly shouldBe false

        jdbc.update("UPDATE datasources SET is_readonly = TRUE WHERE name = 'bound_live'", emptyMap<String, Any>())

        // Save-time validation reads the LIVE visible row, so the next save honors the flip in
        // BOTH directions — the cached getVisible keeps serving the stale flag until TTL, but
        // nothing reads it for validation anymore.
        registry.getVisible("bound_live", workspace).shouldNotBeNull().isReadonly shouldBe false
        registry.getVisibleLive("bound_live", workspace).shouldNotBeNull().isReadonly shouldBe true

        // Same visibility predicate as the cached twin: another workspace's bound row is null.
        registry.getVisibleLive("bound_live", UUID.randomUUID()) shouldBe null
    }

    /**
     * A write that depends on a grant asks as of the call: a grant row withdrawn after the cached read was warmed is
     * absent from the live read at once. What the cached read answers meanwhile is its lifetime, not pinned here.
     */
    @Test
    fun `getVisibleLive answers null as soon as the grant row is withdrawn, after the cached read was warmed`() {
        val registry = registry()
        val workspace = insertWorkspace("withdrawn_ws")
        registry.save(Fixtures.h2(name = "granted_then_withdrawn", secret = "pw").copy(ownerWorkspaceId = workspace), owner)
        // D-R7: visibility is the grant; this suite drives the registry directly, so it writes its own.
        grant("granted_then_withdrawn", workspace)
        registry.getVisible("granted_then_withdrawn", workspace).shouldNotBeNull()
        registry.getVisibleLive("granted_then_withdrawn", workspace).shouldNotBeNull()

        jdbc.update(
            "DELETE FROM datasource_workspaces WHERE datasource_name = :ds AND workspace_id = :ws",
            mapOf("ds" to "granted_then_withdrawn", "ws" to workspace),
        )

        registry.getVisibleLive("granted_then_withdrawn", workspace) shouldBe null
    }

    @Test
    fun `a readonly row builds a read-only pool - real HikariConfig and pool build (layer 2b)`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "ro_pool", secret = "pw"), owner)
        jdbc.update("UPDATE datasources SET is_readonly = TRUE WHERE name = 'ro_pool'", emptyMap<String, Any>())

        // The pool factory reloads exactly this row (past the cache) and re-attaches the
        // decrypted credential (§7.4 — getLive never carries it); the adapter is where the
        // flag becomes Hikari's. Proven on a REAL HikariConfig AND a real HikariDataSource
        // built from it — an assertion on a mocked adapter would prove the mock.
        val live = registry.getLive("ro_pool").shouldNotBeNull()
        live.isReadonly shouldBe true
        val config = DialectAdapters.forDialect(live.dialect).buildHikariConfig(live.copy(secret = "pw"))
        config.isReadOnly shouldBe true
        config.initializationFailTimeout = -1
        HikariDataSource(config).use { pool -> pool.isReadOnly shouldBe true }

        // Deliberately NOT asserting the leased CONNECTION's isReadOnly: verified against the
        // pinned HikariCP 6.3.0 + H2 2.3.232, the pool-level flag is not propagated to
        // `Connection.setReadOnly` on lease — which is exactly why §5.7 claims the pool flag
        // only, as defense in depth, and puts the real boundary on the SELECT-only DB user.
    }

    @Test
    fun `testConnection reports connected with a server version for a reachable datasource`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "probe", secret = "pw"), owner)

        val result = registry.testConnection("probe").shouldNotBeNull()

        result.connected shouldBe true
        result.serverVersion.shouldNotBeNull()
        result.latencyMs.shouldNotBeNull()
    }

    /**
     * §8.1B (061/T84), gate 4: the probe RECORDS its outcome, so a datasource whose credential
     * has stopped working says so on the list screen with no execution having run. That is the
     * hole the 2026-09-02 incident fell through — the list showed `sample-trips` as fine
     * because listing does not connect.
     *
     * The §6.3 cache is invalidated by the write: a badge a minute out of date on the screen
     * an operator opened BECAUSE something is wrong is the wrong kind of stale.
     */
    @Test
    fun `testConnection records its outcome on the row and refreshes the cached read`() {
        val registry = registry()
        val repository = DatasourceRepository(jdbc)
        registry.save(Fixtures.h2(name = "recorded", secret = "pw"), owner)
        // Warm the cache so the assertion below cannot pass on a cold read by accident.
        registry
            .get("recorded")
            .shouldNotBeNull()
            .lastTest
            .shouldBeNull()

        registry.testConnection("recorded").shouldNotBeNull().connected shouldBe true

        checkNotNull(checkNotNull(repository.findByName("recorded")).lastTest).ok shouldBe true
        registry
            .get("recorded")
            .shouldNotBeNull()
            .lastTest
            .shouldNotBeNull()
            .ok shouldBe true
    }

    /**
     * The failing probe is the one that has to reach the screen, and the row must carry
     * exactly what the probe said — the scrubbed message, unedited.
     *
     * Which message that is, is decided by `rootMessage`: the DEEPEST cause with text, because
     * HikariCP wraps a rejected login in its own "Connection is not available, request timed
     * out", which names no database and diagnoses nothing. An unreachable HOST has no deeper
     * sentence to find and keeps the pool's, honestly; the login case — where the driver's
     * `FATAL: password authentication failed` is two causes down — is proven in
     * [BootstrapCredentialResyncIntegrationTest], against a real rejected login.
     */
    @Test
    fun `a failed probe records the failure and the row carries the probe's own message`() {
        val registry = registry()
        registry.save(Fixtures.postgres(name = "unreachable", jdbcUrl = "jdbc:postgresql://192.0.2.1:5432/nope"), owner)

        val result = registry.testConnection("unreachable").shouldNotBeNull()
        result.connected shouldBe false

        val recorded = checkNotNull(checkNotNull(DatasourceRepository(jdbc).findByName("unreachable")).lastTest)
        recorded.ok shouldBe false
        recorded.message shouldBe result.error
    }

    @Test
    fun `testConnection on an unknown name is null, not a synthetic failed result`() {
        // §6.1 (v1.4): null = no such datasource, which the web layer maps to 404. The previous
        // behaviour returned connected = false with errorClass = "NotFound" — not an FQCN, and
        // indistinguishable from a real datasource that is merely unreachable.
        registry().testConnection("no_such_datasource").shouldBeNull()
    }

    @Test
    fun `testConnection on an unreachable host is data, not an exception`() {
        val registry = registry()
        registry.save(
            Fixtures.postgres(name = "dead", jdbcUrl = "jdbc:postgresql://192.0.2.1:5432/nope"),
            owner,
        )

        val result = registry.testConnection("dead").shouldNotBeNull()

        result.connected shouldBe false
        result.error.shouldNotBeNull()
        // §6.1: errorClass is an exception FQCN.
        checkNotNull(result.errorClass).contains('.') shouldBe true
    }

    @Test
    fun `a probe failure never leaks the password or the URL credential segment`() {
        // §6.1: TestResult.error is redaction-scrubbed. Drivers routinely put the whole
        // connection string, credentials included, into their exception text — and this string
        // goes straight into an API response.
        val registry = registry()
        registry.save(
            Fixtures
                .postgres(name = "leaky", jdbcUrl = "jdbc:postgresql://192.0.2.1:5432/nope?ApplicationName=dp")
                .copy(username = "admin", secret = "hunter2-the-secret"),
            owner,
        )

        val result = registry.testConnection("leaky").shouldNotBeNull()

        result.connected shouldBe false
        val text = checkNotNull(result.error)
        text shouldNotContain "hunter2-the-secret"
        text shouldNotContain "admin"
    }

    @Test
    fun `a driverless dialect makes testConnection return data, not throw`() {
        // DS-SEC-6: HikariDataSource construction and PoolInitializationException are
        // RuntimeExceptions, so a probe that caught only SQLException would throw out of a method
        // whose contract (and §8.1's failure-as-data rule) says it never does. Oracle's driver is
        // absent without -Poracle, so its pool cannot even be constructed.
        val registry = registry()
        jdbc.update(
            """
            INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted, created_by)
            VALUES ('nodriver', 'No driver', 'ORACLE', 'jdbc:oracle:thin:@//h:1521/svc', 'app', :pw, :owner)
            """.trimIndent(),
            mapOf("pw" to encryptor.encrypt("pw", "nodriver"), "owner" to owner),
        )

        val result = registry.testConnection("nodriver").shouldNotBeNull()

        result.connected shouldBe false
        checkNotNull(result.errorClass).contains('.') shouldBe true
    }

    @Test
    fun `delete is blocked while a pipeline references the datasource`() {
        val registry = registry(references = { name -> if (name == "used") listOf(reference("pipeline_a")) else emptyList() })
        registry.save(Fixtures.h2(name = "used", secret = "pw"), owner)

        val result = registry.delete("used")

        result.deleted shouldBe false
        result.errorCode shouldBe DatasourceErrorCodes.IN_USE
        result.references.map { it.pipelineName } shouldBe listOf("pipeline_a")
        // Still live.
        registry.exists("used") shouldBe true
    }

    @Test
    fun `delete soft-deletes an unreferenced datasource`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "free", secret = "pw"), owner)

        registry.delete("free").deleted shouldBe true
        registry.exists("free") shouldBe false
    }

    /**
     * D-S1 leans on this: a DATASOURCE learned fact is reachable only where its datasource is visible, and a datasource
     * deleted through the registry is visible nowhere — the warmed visibility entry goes with the delete.
     */
    @Test
    fun `a datasource deleted through the registry is visible to no workspace afterwards`() {
        val registry = registry()
        val workspace = insertWorkspace("deleted_ws")
        registry.save(Fixtures.h2(name = "seen_then_gone", secret = "pw").copy(ownerWorkspaceId = workspace), owner)
        // D-R7: visibility is the grant; this suite drives the registry directly, so it writes its own.
        grant("seen_then_gone", workspace)
        registry.getVisible("seen_then_gone", workspace).shouldNotBeNull()

        registry.delete("seen_then_gone").deleted shouldBe true

        assertAll(
            { registry.getVisible("seen_then_gone", workspace) shouldBe null },
            { registry.getVisibleLive("seen_then_gone", workspace) shouldBe null },
        )
    }

    /**
     * #874 G3 (record §15.1) — which registry writer advances the V59 generation: a create mints 1, an update and a
     * delete advance it by one, a refused delete and a connection test (an observation) leave it.
     */
    @Test
    fun `the registry's writers advance the generation exactly when the definition changes`() {
        val registry = registry(references = { name -> if (name == "used") listOf(reference("pipeline_a")) else emptyList() })
        registry.save(Fixtures.h2(name = "gen"), owner)
        registry.save(Fixtures.h2(name = "used"), owner)
        generationOf("gen") shouldBe 1L

        registry.save(Fixtures.h2("gen", "jdbc:h2:mem:gen", KEEP_STORED_CREDENTIAL).copy(displayName = "Gen v2"), owner)
        generationOf("gen") shouldBe 2L

        registry.testConnection("gen").shouldNotBeNull().connected shouldBe true
        generationOf("gen") shouldBe 2L

        registry.delete("used").deleted shouldBe false
        generationOf("used") shouldBe 1L

        registry.delete("gen").deleted shouldBe true
        generationOf("gen") shouldBe 3L
    }

    private fun generationOf(name: String): Long = checkNotNull(DatasourceRepository(jdbc).findIncarnation(name)) { name }.generation

    @Test
    fun `save on an existing name updates in place and keeps the password when omitted`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "cfg", secret = "keepme"), owner)

        val updated = registry.save(Fixtures.h2(name = "cfg", secret = null).copy(displayName = "Config v2"), owner)

        updated.displayName shouldBe "Config v2"
        // The datasource remains usable after an update that omitted the password. (Retention of
        // the exact stored ciphertext is proven at the DB level in DatasourceRepositoryIntegrationTest.)
        registry.testConnection("cfg").shouldNotBeNull().connected shouldBe true
    }

    @Test
    fun `validate validates the normalized form - it agrees with save on unnormalized input`() {
        // R5 F6: save() validates the NORMALIZED copy (blanks dropped per F2), so a [" "]
        // allowlist saves successfully — but validate() checked the RAW input and called the
        // same entry invalid. A dry-run endpoint built on validate() would diverge from what
        // save actually persists. Both paths now normalize first: agreement by construction.
        val registry = registry()
        val raw = Fixtures.h2(name = "blank_entry", secret = "pw").copy(introspectionIncludeSchemas = listOf(" ", "apex"))

        registry.validate(raw).valid shouldBe true

        registry.save(raw, owner)
        checkNotNull(registry.get("blank_entry")).introspectionIncludeSchemas shouldBe listOf("apex")
    }

    @Test
    fun `a GET-PUT round-trip of a restored dirty-allowlist row succeeds - and stores the clean list`() {
        // R5 F2: a row whose allowlist landed by restore/manual edit used to read back with
        // blank entries (`[""]`), which the save-time validator REJECTS — so re-saving what
        // GET returned, unmodified, 400'd. The ONE normalization rule (trim -> lowercase ->
        // drop blanks -> dedupe) applies at both boundaries, so what GET projects is always
        // exactly what PUT accepts.
        jdbc.update(
            """
            INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted,
                                     introspection_include_schemas_json, created_by)
            VALUES ('roundtrip', 'Round Trip', 'H2', 'jdbc:h2:mem:roundtrip', 'sa', :pw,
                    CAST('[" ", "apex", "APEX"]' AS jsonb), :owner)
            """.trimIndent(),
            mapOf("pw" to encryptor.encrypt("p", "roundtrip"), "owner" to owner),
        )
        val registry = registry()

        val restored = registry.get("roundtrip").shouldNotBeNull()
        restored.introspectionIncludeSchemas shouldBe listOf("apex")

        val resaved = registry.save(restored.copy(secret = "p"), owner)

        resaved.introspectionIncludeSchemas shouldBe listOf("apex")
        checkNotNull(registry.get("roundtrip")).introspectionIncludeSchemas shouldBe listOf("apex")
    }

    @Test
    fun `an out-of-band hikari readOnly is inert - round-trip saves, the pool keeps the entity's flag (050 R3)`() {
        // The second instance of the normalize-at-both-boundaries rule (R5 F2's, above): a row
        // written outside the API may carry a SERVER_MANAGED key in `properties.hikari`. Before
        // 050 it failed an unmodified GET→PUT round-trip with 400 — while STILL flipping the
        // real pool flag at build time. toDatasource strips the key on read, at the one
        // boundary GET, PUT-revalidation and pool build all cross.
        jdbc.update(
            """
            INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted,
                                     properties_json, created_by)
            VALUES ('oob_managed', 'Out of band', 'H2', 'jdbc:h2:mem:oob_managed', 'sa', :pw,
                    CAST('{"hikari": {"readOnly": true, "maximumPoolSize": 5}}' AS jsonb), :owner)
            """.trimIndent(),
            mapOf("pw" to encryptor.encrypt("p", "oob_managed"), "owner" to owner),
        )
        val registry = registry()

        // GET projects the row WITHOUT the server-managed key — and with the legitimate
        // hikari keys the operator actually set.
        val restored = registry.get("oob_managed").shouldNotBeNull()
        restored.properties.hikari shouldBe mapOf("maximumPoolSize" to 5)

        // The unmodified round-trip saves (400 before 050).
        val resaved = registry.save(restored.copy(secret = "p"), owner)
        resaved.properties.hikari shouldBe mapOf("maximumPoolSize" to 5)

        // And the pool the row builds carries the ENTITY's flag (false), never the stored key's
        // (true) — proven on a real HikariConfig, the layer-2b test's discipline.
        val live = registry.getLive("oob_managed").shouldNotBeNull()
        val config = DialectAdapters.forDialect(live.dialect).buildHikariConfig(live.copy(secret = "p"))
        config.isReadOnly shouldBe false
        config.maximumPoolSize shouldBe 5
    }

    @Test
    fun `an update really rebuilds the pool - the next lease reaches the new target`() {
        // §5.2. The previous coverage only asserted that save() ran; nothing proved the live pool
        // was replaced, so a registry that forgot to evict would have stayed green while every
        // execution kept querying the OLD database after a PUT repointed the datasource.
        val registry = registry()
        registry.save(Fixtures.h2(name = "movable", jdbcUrl = "jdbc:h2:mem:before_move", secret = "pw"), owner)

        val before = registry.get("movable").shouldNotBeNull()
        registry.poolFor(before).leaseConnection().use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE marker_before (id INT)") }
        }

        registry.save(Fixtures.h2(name = "movable", jdbcUrl = "jdbc:h2:mem:after_move", secret = "pw"), owner)

        val after = registry.get("movable").shouldNotBeNull()
        after.jdbcUrl shouldBe "jdbc:h2:mem:after_move"
        registry.poolFor(after).leaseConnection().use { connection ->
            // The new pool points at a different in-memory database, so the old marker is absent
            // — a stale pool would still see it.
            connection.metaData.getTables(null, null, "MARKER_BEFORE", null).use { rs -> rs.next() shouldBe false }
            connection.createStatement().use { it.execute("CREATE TABLE marker_after (id INT)") }
        }
    }

    @Test
    fun `the metadata cache serves get and dialectOf, and every write invalidates it`() {
        // §6.3. The load-bearing half is invalidation: a cache that never dropped an entry would
        // keep serving a deleted datasource, and pipeline validation would keep accepting it.
        val registry = registry()
        registry.save(Fixtures.h2(name = "cached", secret = "pw"), owner)

        registry.get("cached").shouldNotBeNull().displayName shouldBe "Test H2"
        registry.dialectOf("cached") shouldBe Dialect.H2

        registry.save(Fixtures.h2(name = "cached", secret = "pw").copy(displayName = "Renamed"), owner)
        registry.get("cached").shouldNotBeNull().displayName shouldBe "Renamed"

        registry.delete("cached").deleted shouldBe true
        registry.get("cached").shouldBeNull()
        registry.dialectOf("cached").shouldBeNull()
    }

    // ---------------------------------------------------------------------------------
    // §5.7 cross-instance pool invalidation (050/R1, ARCH-AUDIT M3) — the publish contract.
    // The two-instance propagation itself is proven by the E2E that boots two application
    // contexts against one Redis; these pin the registry's half of the contract.
    // ---------------------------------------------------------------------------------

    /** Records every name handed to the port, in order. */
    private class RecordingPublisher : PoolInvalidationPublisher {
        val published = mutableListOf<String>()

        override fun publish(datasourceName: String) {
            published += datasourceName
        }
    }

    @Test
    fun `an update publishes the name after the row changed - the channel's only payload`() {
        val publisher = RecordingPublisher()
        val registry = registry(invalidation = publisher)
        registry.save(Fixtures.h2(name = "repointed", jdbcUrl = "jdbc:h2:mem:repoint_a", secret = "pw"), owner)

        registry.save(Fixtures.h2(name = "repointed", jdbcUrl = "jdbc:h2:mem:repoint_b", secret = "pw"), owner)

        // Publish fires on the UPDATE — the save shape that can leave a peer's pool stale.
        // (Create publishes nothing: no pool for the name can exist anywhere until first use,
        // and a delete of the same name already fanned out.)
        publisher.published shouldBe listOf("repointed")
        // And only after the row itself is durable — the update is already visible.
        registry.getLive("repointed").shouldNotBeNull().jdbcUrl shouldBe "jdbc:h2:mem:repoint_b"
    }

    @Test
    fun `delete publishes - and a refused or no-op delete publishes nothing`() {
        val publisher = RecordingPublisher()
        val usedUp =
            registry(
                invalidation = publisher,
                references = { name -> if (name == "guarded") listOf(reference("p1")) else emptyList() },
            )
        usedUp.save(Fixtures.h2(name = "guarded", secret = "pw"), owner)
        usedUp.delete("guarded")
        publisher.published.shouldBeEmpty()

        val registry = registry(invalidation = publisher)
        registry.delete("never_existed")
        publisher.published.shouldBeEmpty()

        registry.save(Fixtures.h2(name = "dropped", secret = "pw"), owner)
        registry.delete("dropped").deleted shouldBe true
        publisher.published shouldBe listOf("dropped")
    }

    @Test
    fun `retirePool is the subscriber's target - retires a live pool, no-ops without one`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "pooled", jdbcUrl = "jdbc:h2:mem:evict_target", secret = "pw"), owner)
        val ds = registry.get("pooled").shouldNotBeNull()
        // Build the pool, then retire it through the interface the Redis subscriber calls.
        registry.poolFor(ds)
        registry.retirePool("pooled") shouldBe true
        registry.retirePool("pooled") shouldBe false
    }

    @Test
    fun `reconcilePools retires a pool whose row was changed by another instance`() {
        // §5.7's missed-message backstop (094). This registry stands in for the peer that was
        // disconnected when the save published: it never hears the ping, so the ONLY thing that
        // can notice is the comparison against the row it built its pool from.
        val peer = registry()
        val writer = registry()
        writer.save(Fixtures.h2(name = "recon", jdbcUrl = "jdbc:h2:mem:recon_a", secret = "pw"), owner)
        peer.poolFor(peer.get("recon").shouldNotBeNull())

        // Nothing changed yet: reconcile is a no-op and the pool survives.
        peer.reconcilePools() shouldBe 0
        peer.poolFor(peer.get("recon").shouldNotBeNull())

        // The other instance edits the row. `updated_at` moves; no message reaches the peer.
        writer.save(Fixtures.h2(name = "recon", jdbcUrl = "jdbc:h2:mem:recon_b", secret = "pw"), owner)

        peer.reconcilePools() shouldBe 1
        // Idempotent: the stale pool is gone, so a second pass finds nothing to do.
        peer.reconcilePools() shouldBe 0
    }

    @Test
    fun `reconcilePools retires a pool whose row was deleted by another instance`() {
        val peer = registry()
        val writer = registry()
        writer.save(Fixtures.h2(name = "gone", jdbcUrl = "jdbc:h2:mem:recon_gone", secret = "pw"), owner)
        peer.poolFor(peer.get("gone").shouldNotBeNull())

        writer.delete("gone").deleted shouldBe true

        peer.reconcilePools() shouldBe 1
    }

    @Test
    fun `a retired pool is closed by the reaper once it has drained`() {
        // The lifecycle end to end against a REAL Hikari pool: retire leaves the connection the
        // caller already holds alive, and the reaper closes the pool after it comes back.
        val registry = registry()
        registry.save(Fixtures.h2(name = "reaped", jdbcUrl = "jdbc:h2:mem:reaped_ds", secret = "pw"), owner)
        val pool = registry.poolFor(registry.get("reaped").shouldNotBeNull())
        val leased = pool.leaseConnection()

        registry.retirePool("reaped") shouldBe true
        // Mid-query: the reaper must not touch it, and the connection must still work.
        registry.reapRetiredPools().closed shouldBe 0
        leased.createStatement().use { it.execute("SELECT 1") }

        leased.close()
        registry.reapRetiredPools() shouldBe ReapOutcome(drained = 1, hardClosed = 0)
    }

    @Test
    fun `a soft-deleted name cannot be re-created through the registry either`() {
        // §9 global uniqueness, through the full save path: `exists` is false after a soft delete,
        // so save() takes the create branch and the database — the only atomic authority — raises
        // duplicate_name from the primary-key violation.
        val registry = registry()
        registry.save(Fixtures.h2(name = "gone", secret = "pw"), owner)
        registry.delete("gone").deleted shouldBe true

        val thrown = shouldThrow<DatapipelinesException> { registry.save(Fixtures.h2(name = "gone", secret = "pw"), owner) }

        thrown.code shouldBe DatasourceErrorCodes.DUPLICATE_NAME
    }

    @Test
    fun `dialectOf resolves a registered datasource and is null otherwise`() {
        val registry = registry()
        registry.save(Fixtures.h2(name = "known", secret = "pw"), owner)

        registry.dialectOf("known") shouldBe Dialect.H2
        registry.dialectOf("missing").shouldBeNull()
    }

    @Test
    fun `save rejects an invalid datasource before writing`() {
        val registry = registry()

        val thrown =
            shouldThrow<DatasourceValidationException> {
                registry.save(Fixtures.h2(name = "Bad Name!"), owner)
            }

        thrown.code shouldBe DatasourceErrorCodes.NAME_INVALID
        registry.exists("Bad Name!") shouldBe false
    }

    @Test
    fun `a pool build emits exactly one datasource_pool_build audit event`() {
        // §7.4: one event per credential DECRYPTION, never per lease. Two leases, one event —
        // that difference is the whole point of the amended model.
        val sink = RecordingAuditSink()
        val registry = registry(auditSink = sink)
        registry.save(Fixtures.h2(name = "audited", secret = "pw"), owner)
        val datasource = registry.get("audited").shouldNotBeNull()

        registry.poolFor(datasource).leaseConnection().use { }
        registry.poolFor(datasource).leaseConnection().use { }

        sink.countOf(DatasourceAuditEvents.POOL_BUILD) shouldBe 1
        val event = sink.events.single { it.event == DatasourceAuditEvents.POOL_BUILD }
        event.datasourceName shouldBe "audited"
        event.actor shouldBe DatasourceAuditEvent.SYSTEM_ACTOR
    }

    @Test
    fun `an update that evicts a live pool emits exactly one datasource_pool_rebuild, with the actor`() {
        val sink = RecordingAuditSink()
        val registry = registry(auditSink = sink)
        registry.save(Fixtures.h2(name = "rebuilt", secret = "pw"), owner)
        registry.poolFor(registry.get("rebuilt").shouldNotBeNull()).leaseConnection().use { }

        registry.save(Fixtures.h2(name = "rebuilt", secret = "pw").copy(displayName = "v2"), owner)

        sink.countOf(DatasourceAuditEvents.POOL_REBUILD) shouldBe 1
        sink.events.single { it.event == DatasourceAuditEvents.POOL_REBUILD }.actor shouldBe owner.toString()
    }

    @Test
    fun `an update with no live pool decrypts nothing and so emits no rebuild event`() {
        val sink = RecordingAuditSink()
        val registry = registry(auditSink = sink)
        registry.save(Fixtures.h2(name = "never_leased", secret = "pw"), owner)

        registry.save(Fixtures.h2(name = "never_leased", secret = "pw").copy(displayName = "v2"), owner)

        sink.eventNames() shouldBe emptyList()
    }

    @Test
    fun `testConnection emits exactly one datasource_connection_test audit event`() {
        val sink = RecordingAuditSink()
        val registry = registry(auditSink = sink)
        registry.save(Fixtures.h2(name = "tested", secret = "pw"), owner)

        registry.testConnection("tested").shouldNotBeNull()

        sink.countOf(DatasourceAuditEvents.CONNECTION_TEST) shouldBe 1
        sink.events.single().datasourceName shouldBe "tested"
    }

    @Test
    fun `an unknown name decrypts nothing, so no connection_test event is written`() {
        val sink = RecordingAuditSink()

        registry(auditSink = sink).testConnection("absent").shouldBeNull()

        sink.eventNames() shouldBe emptyList()
    }

    @Test
    fun `no audit event is written per lease`() {
        // The pre-v1.4 "audit every lease" model produced one row per query, per node, per
        // execution — unbounded volume recording nothing the execution record did not hold, and
        // implying a decrypt that does not happen.
        val sink = RecordingAuditSink()
        val registry = registry(auditSink = sink)
        registry.save(Fixtures.h2(name = "leased", secret = "pw"), owner)
        val datasource = registry.get("leased").shouldNotBeNull()
        val pool = registry.poolFor(datasource)

        repeat(5) { pool.leaseConnection().use { } }

        sink.eventNames() shouldBe listOf(DatasourceAuditEvents.POOL_BUILD)
    }

    @Test
    fun `a mixed-case allowlist saved through the registry lands normalized - never silently inert`() {
        // R4 F3: lowercase normalization used to live ONLY in the REST bind, so any
        // non-controller write path (a future MCP create tool, restore tooling) stored mixed
        // case — and matching lowercases the driver-reported schema but compares stored
        // entries verbatim, so such an allowlist silently exempted nothing. The registry's
        // save is the single boundary every write path crosses: the stored and returned
        // entries are normalized, and the exemption matches the driver-reported spelling.
        val registry = registry()
        registry.save(
            Fixtures.h2(name = "mixed", secret = "pw", introspectionIncludeSchemas = listOf(" APEX_Reporting ", "Sales")),
            owner,
        )

        checkNotNull(registry.get("mixed")).introspectionIncludeSchemas shouldBe listOf("apex_reporting", "sales")
    }

    @Test
    fun `observer receives exact retirement cause across save, delete, reconcile and legacy call`() {
        val observed = mutableListOf<Pair<String, PoolRetirementCause>>()
        val published = mutableListOf<Pair<String, PoolRetirementCause>>()
        val reg = registry(invalidation = recordingPublisher(published), retirementObserver = recordingObserver(observed))
        val dbName = "retire_causes_${UUID.randomUUID().toString().replace("-", "")}"
        val ds = Fixtures.h2(name = "causes_h2", jdbcUrl = "jdbc:h2:mem:$dbName;DB_CLOSE_DELAY=-1", username = "sa", secret = "sa")

        val logs =
            capturingLogs {
                reg.save(ds, owner)
                reg.poolFor(reg.get("causes_h2")!!).leaseConnection().use { }
                reg.save(ds.copy(displayName = "Updated"), owner)

                reg.poolFor(reg.get("causes_h2")!!).leaseConnection().use { }
                val oneArg = DatasourceRegistry::class.java.getMethod("retirePool", String::class.java)
                oneArg.invoke(reg, "causes_h2") shouldBe true

                reg.poolFor(reg.get("causes_h2")!!).leaseConnection().use { }
                jdbc.update(
                    "UPDATE datasources SET updated_at = updated_at + interval '10 seconds' WHERE name = 'causes_h2'",
                    emptyMap<String, Any>(),
                )
                reg.reconcilePools() shouldBe 1

                reg.poolFor(reg.get("causes_h2")!!).leaseConnection().use { }
                reg.delete("causes_h2").deleted shouldBe true
            }

        observed shouldBe
            listOf(
                "causes_h2" to PoolRetirementCause.POOL_PROPERTY_CHANGE,
                "causes_h2" to PoolRetirementCause.UNKNOWN,
                "causes_h2" to PoolRetirementCause.REGISTRY_RECONCILE,
                "causes_h2" to PoolRetirementCause.DATASOURCE_DELETION,
            )
        published shouldBe
            listOf(
                "causes_h2" to PoolRetirementCause.POOL_PROPERTY_CHANGE,
                "causes_h2" to PoolRetirementCause.DATASOURCE_DELETION,
            )
        logs.filter { it.contains("event=lake.generation_retired") }.shouldBeEmpty()
    }

    @Test
    fun `observer receives exact retirement cause for H2 restricted auth failure and bootstrap credential resync`() {
        val observed = mutableListOf<Pair<String, PoolRetirementCause>>()
        val published = mutableListOf<Pair<String, PoolRetirementCause>>()
        val reg = registry(invalidation = recordingPublisher(published), retirementObserver = recordingObserver(observed))
        val authDb = "retire_auth_${UUID.randomUUID().toString().replace("-", "")}"
        val resyncDb = "retire_resync_${UUID.randomUUID().toString().replace("-", "")}"

        val logs =
            capturingLogs {
                val authDs =
                    Fixtures.h2(
                        name = "auth_h2",
                        jdbcUrl = "jdbc:h2:mem:$authDb;DB_CLOSE_DELAY=-1",
                        username = "sa",
                        secret = "sa",
                        properties =
                            DatasourceProperties(
                                hikari = mapOf("maximumPoolSize" to 2, "minimumIdle" to 0, "connectionTimeout" to 500),
                            ),
                    )
                reg.save(authDs, owner)
                val authPool = reg.poolFor(reg.get("auth_h2")!!)
                authPool.leaseConnection().use { held ->
                    DriverManager.getConnection("jdbc:h2:mem:$authDb;DB_CLOSE_DELAY=-1", "sa", "sa").use { admin ->
                        admin.createStatement().use { st ->
                            st.execute("ALTER USER DP_H2_RESTRICTED SET PASSWORD 'rotated-elsewhere'")
                        }
                    }
                    shouldThrow<SQLException> { authPool.leaseConnection() }
                    held.isClosed shouldBe false
                }

                DriverManager.getConnection("jdbc:h2:mem:$resyncDb;DB_CLOSE_DELAY=-1", "sa", "oldpw").use { conn ->
                    val resyncDs =
                        Fixtures.h2(
                            name = "resync_h2",
                            jdbcUrl = "jdbc:h2:mem:$resyncDb;DB_CLOSE_DELAY=-1",
                            username = "sa",
                            secret = "oldpw",
                        )
                    reg.save(resyncDs, owner)
                    reg.poolFor(reg.get("resync_h2")!!).leaseConnection().use { }
                    conn.createStatement().use { it.execute("ALTER USER SA SET PASSWORD 'newpw'") }
                    reg.resyncBootstrapCredential("resync_h2", "newpw") shouldBe CredentialResync.RESYNCED
                }
            }

        observed shouldBe
            listOf(
                "auth_h2" to PoolRetirementCause.RESTRICTED_AUTH_FAILURE,
                "resync_h2" to PoolRetirementCause.CREDENTIAL_RESYNC,
            )
        published shouldBe listOf("resync_h2" to PoolRetirementCause.CREDENTIAL_RESYNC)
        logs.filter { it.contains("event=lake.generation_retired") }.shouldBeEmpty()
    }

    private fun recordingObserver(sink: MutableList<Pair<String, PoolRetirementCause>>): PoolRetirementObserver =
        object : PoolRetirementObserver {
            override fun onRetired(
                datasourceName: String,
                generation: String?,
                cause: PoolRetirementCause,
            ) {
                sink += datasourceName to cause
            }
        }

    private fun recordingPublisher(sink: MutableList<Pair<String, PoolRetirementCause>>): PoolInvalidationPublisher =
        object : PoolInvalidationPublisher {
            override fun publish(datasourceName: String) = Unit

            override fun publish(
                datasourceName: String,
                cause: PoolRetirementCause,
            ) {
                sink += datasourceName to cause
            }
        }

    @Test
    fun `projection repair comparison performs zero snapshot reads for absent or non-managed pools`() {
        val observed = mutableListOf<PoolRetirementCause>()
        val reg =
            registry(
                retirementObserver =
                    object : PoolRetirementObserver {
                        override fun onRetired(
                            datasourceName: String,
                            generation: String?,
                            cause: PoolRetirementCause,
                        ) {
                            observed += cause
                        }
                    },
            )
        var snapshotCalls = 0
        val provider =
            ProjectionRepairSnapshotProvider {
                snapshotCalls++
                ProjectionRepairReadResult.Failed("must-not-be-called")
            }

        // Absent pool -> no-op, zero snapshot reads, zero retirements.
        reg.retirePoolAfterProjectionRepair("absent", provider, PoolRetirementCause.PROJECTION_REPAIR) shouldBe false
        snapshotCalls shouldBe 0
        observed.shouldBeEmpty()

        // Non-managed pool -> zero snapshot reads, ordinary invalidation with cause.
        reg.save(Fixtures.h2(name = "plain_h2", secret = "pw"), owner)
        reg.poolFor(reg.get("plain_h2")!!).leaseConnection().use { }
        reg.retirePoolAfterProjectionRepair("plain_h2", provider, PoolRetirementCause.PROJECTION_REPAIR) shouldBe true
        snapshotCalls shouldBe 0
        observed shouldBe listOf(PoolRetirementCause.PROJECTION_REPAIR)
    }

    private fun insertUser(): UUID =
        checkNotNull(
            jdbc.queryForObject(
                """
                INSERT INTO users (email, display_name, provider, provider_subject)
                VALUES ('owner@example.com', 'Owner', 'google', 'sub-1')
                RETURNING id
                """.trimIndent(),
                emptyMap<String, Any>(),
                UUID::class.java,
            ),
        )

    /** The `datasource_workspaces` row that makes [datasource] visible to [workspaceId] (D-R7). */
    private fun grant(
        datasource: String,
        workspaceId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by)" +
                " VALUES (:ds, :ws, :by) ON CONFLICT DO NOTHING",
            mapOf("ds" to datasource, "ws" to workspaceId, "by" to owner),
        )
    }

    private fun insertWorkspace(name: String): UUID =
        checkNotNull(
            jdbc.queryForObject(
                """
                INSERT INTO workspaces (name, display_name, is_personal, created_by)
                VALUES ('$name', '$name', FALSE, :owner)
                RETURNING id
                """.trimIndent(),
                mapOf("owner" to owner),
                UUID::class.java,
            ),
        )
}

/** A save with no credential keeps the stored one (the update shape of [Fixtures.h2]). */
private val KEEP_STORED_CREDENTIAL: String? = null
