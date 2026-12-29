package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.datasources.crypto.CredentialDecryptionException
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.pages.ContentCreateReceipt
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContentStoreUnavailableException
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * Verifies P4 Section H.2.1 (`T2`–`T5`), A1 runtime credential envelopes, content-store SQL confinement,
 * six-part create receipts, and `SiteContentStoreService` attach/rotate/detach/session settlement on real PostgreSQL 16.
 */
class PagesContentStorePoolsPostgresTest {
    @TempDir
    lateinit var tempDir: Path

    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()
    private val fleet: PagesCapabilities =
        requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE))
            .use { PagesCapabilities.decode(it.readBytes()) }

    @AfterEach
    fun cleanup() {
        val admin = SharedPostgres.ownerJdbc
        createdSchemas.asReversed().forEach { schema ->
            runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$schema" CASCADE""") }
        }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
        createdSchemas.clear()
        createdRoles.clear()
    }

    @Test
    fun `T2 static per-instance connection-limit admits two bindings, rotates under load, and refuses third`() {
        val installation = UUID.randomUUID()
        val store1 = provisionStore(installation, "t2a")
        val store2 = provisionStore(installation, "t2b")
        val store3 = provisionStore(installation, "t2c")
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 500)
        pools.use {
            it.attach(store1.tuple, 1L, fleet, store1.reader, store1.writer)
            it.attach(store2.tuple, 1L, fleet, store2.reader, store2.writer)
            it.reservedCapacity() shouldBe 12
            it.activeCount() shouldBe 2

            // Sibling site on already-attached store1 adds 0 capacity.
            it.attach(store1.tuple, 1L, fleet, store1.reader, store1.writer)
            it.reservedCapacity() shouldBe 12

            // 3rd binding (18 > 12) refuses statically before opening any probe or pool.
            val probesOpened = AtomicInteger(0)
            shouldThrow<ContentStoreUnavailableException> {
                it.attach(store3.tuple, 1L, fleet, store3.reader, store3.writer) { _, _, _, _, _ ->
                    probesOpened.incrementAndGet()
                    error("probe must not execute")
                }
            }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            probesOpened.get() shouldBe 0
            it.isAttached(store3.tuple.bindingId) shouldBe false
            it.reservedCapacity() shouldBe 12

            // Rotate store1 under active load: hold one reader session, rotate drains old pools, revokes old password, new serves.
            verifyRotateUnderLoad(it, store1)
        }
    }

    private fun verifyRotateUnderLoad(
        pools: PagesContentStorePools,
        store1: ProvisionedStore,
    ) {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val activeRead =
            worker.submit {
                pools.withConnection(store1.tuple.bindingId, StoreRole.READER) { db ->
                    held.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    db.prepareStatement("SELECT 1").use { st -> st.executeQuery().use { rs -> rs.next() } }
                }
            }
        held.await(5, TimeUnit.SECONDS) shouldBe true

        val newReaderPass = "rot_reader_${UUID.randomUUID().toString().take(8)}"
        val newWriterPass = "rot_writer_${UUID.randomUUID().toString().take(8)}"
        SharedPostgres.ownerJdbc.execute("""ALTER ROLE "${store1.reader.username}" PASSWORD '$newReaderPass'""")
        SharedPostgres.ownerJdbc.execute("""ALTER ROLE "${store1.writer.username}" PASSWORD '$newWriterPass'""")
        val rotReader = StoreLogin(store1.reader.username, newReaderPass.toCharArray())
        val rotWriter = StoreLogin(store1.writer.username, newWriterPass.toCharArray())

        val rotateTask =
            Executors.newSingleThreadExecutor().submit {
                pools.rotate(store1.tuple, 2L, fleet, rotReader, rotWriter)
            }
        Thread.sleep(100)
        release.countDown()
        activeRead.get(5, TimeUnit.SECONDS)
        rotateTask.get(10, TimeUnit.SECONDS)
        worker.shutdownNow()

        shouldThrow<SQLException> {
            store1.reader.useSecret { u, p -> DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, u, p).close() }
        }
        pools.reservedCapacity() shouldBe 12
        pools.withConnection(store1.tuple.bindingId, StoreRole.READER) { db ->
            db.prepareStatement("SELECT 1").use { st -> st.executeQuery().use { rs -> rs.next() shouldBe true } }
        }
        rotReader.close()
        rotWriter.close()
    }

    @Test
    fun `T2 concurrent attach race at limit 12 admits one and failed probe frees its 6`() {
        val installation = UUID.randomUUID()
        val store1 = provisionStore(installation, "t2r1")
        val store2 = provisionStore(installation, "t2r2")
        val store3 = provisionStore(installation, "t2r3")
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 500)
        pools.use {
            it.attach(store1.tuple, 1L, fleet, store1.reader, store1.writer)
            val probeEntered = CountDownLatch(1)
            val proceedProbe = CountDownLatch(1)
            val poolExec = Executors.newFixedThreadPool(2)
            val first =
                poolExec.submit {
                    it.attach(store2.tuple, 1L, fleet, store2.reader, store2.writer) { t, g, f, r, w ->
                        probeEntered.countDown()
                        proceedProbe.await(5, TimeUnit.SECONDS)
                        ContentStoreProbe.verify(t, g, f, r, w)
                    }
                }
            probeEntered.await(5, TimeUnit.SECONDS) shouldBe true
            // While store2 is probing inside its provisional 6, store3 refuses with 0 probes.
            val thirdProbes = AtomicInteger(0)
            shouldThrow<ContentStoreUnavailableException> {
                it.attach(store3.tuple, 1L, fleet, store3.reader, store3.writer) { _, _, _, _, _ ->
                    thirdProbes.incrementAndGet()
                    error("must not probe")
                }
            }
            thirdProbes.get() shouldBe 0
            proceedProbe.countDown()
            first.get(10, TimeUnit.SECONDS)
            it.activeCount() shouldBe 2

            // Failed probe releases its provisional 6 for retry.
            it.dispose(store2.tuple.bindingId)
            shouldThrow<ContentStoreUnavailableException> {
                it.attach(store3.tuple, 1L, fleet, store3.reader, store3.writer) { _, _, _, _, _ ->
                    throw ContentStoreUnavailableException("injected probe fail")
                }
            }
            it.reservedCapacity() shouldBe 6
            it.attach(store3.tuple, 1L, fleet, store3.reader, store3.writer)
            it.reservedCapacity() shouldBe 12
            poolExec.shutdownNow()
        }
    }

    @Test
    fun `T3 lazy zero-idle pools open zero sessions before borrow and evict returned sessions`() {
        val installation = UUID.randomUUID()
        val store = provisionStore(installation, "t3")

        // Verify production default idleTimeout == 300_000 ms and maxima 2/4.
        PagesContentStorePools(connectionLimit = 24).use { prod ->
            prod.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            val rCfg = checkNotNull(prod.poolSettings(store.tuple.bindingId, StoreRole.READER))
            val wCfg = checkNotNull(prod.poolSettings(store.tuple.bindingId, StoreRole.WRITER))
            rCfg.minimumIdle shouldBe 0
            rCfg.maximumPoolSize shouldBe 4
            rCfg.idleTimeoutMs shouldBe 300_000L
            wCfg.minimumIdle shouldBe 0
            wCfg.maximumPoolSize shouldBe 2
            wCfg.idleTimeoutMs shouldBe 300_000L
            backendSessions(store.reader.username) shouldBe 0
            backendSessions(store.writer.username) shouldBe 0
        }

        // Valid Hikari test idleTimeout (10_000 ms) evicts a returned session back to 0 backend sessions.
        PagesContentStorePools(connectionLimit = 12, idleTimeoutMs = 10_000L).use { pools ->
            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            backendSessions(store.reader.username) shouldBe 0
            pools.withConnection(store.tuple.bindingId, StoreRole.READER) { db ->
                backendSessions(store.reader.username) shouldBe 1
                db.prepareStatement("SELECT 1").use { it.executeQuery().use { rs -> rs.next() shouldBe true } }
            }
            // Wait up to 45 s for Hikari's 30 s housekeeper + 10 s idleTimeout eviction, or verify disposal eviction too.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
            while (backendSessions(store.reader.username) > 0 && System.nanoTime() < deadline) {
                Thread.sleep(250)
            }
            backendSessions(store.reader.username) shouldBe 0

            // Borrow writer, then dispose -> immediate 0 backend sessions.
            pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
                backendSessions(store.writer.username) shouldBe 1
                db.prepareStatement("SELECT 1").use { it.executeQuery().use { rs -> rs.next() shouldBe true } }
            }
            pools.dispose(store.tuple.bindingId)
            val dispDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (backendSessions(store.writer.username) > 0 && System.nanoTime() < dispDeadline) {
                Thread.sleep(50)
            }
            backendSessions(store.writer.username) shouldBe 0
        }
    }

    @Test
    fun `T4 pool exhaustion returns 429 page_busy within deadline and caps live sessions at 4 reader and 2 writer`() {
        val installation = UUID.randomUUID()
        val store = provisionStore(installation, "t4")
        PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 500).use { pools ->
            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            verifyExhaustion(pools, store.tuple.bindingId, StoreRole.READER, store.reader.username, max = 4)
            verifyExhaustion(pools, store.tuple.bindingId, StoreRole.WRITER, store.writer.username, max = 2)
        }
    }

    /**
     * 1350-r3.8: the checkout seam returns its JDBC connection only after the caller's deadline elapsed, ignoring the
     * worker's interrupt (a driver call that has already completed cannot be cancelled). The late connection belongs to
     * the worker, which must close it and leave the borrow count at zero.
     */
    @Test
    fun `T4 a connection obtained right after the deadline is closed and never counted as a borrow`() {
        val store = provisionStore(UUID.randomUUID(), "t4late")
        val late = LateCheckout()
        PagesContentStorePools(connectionLimit = 6, defaultDeadlineMs = 500, checkout = late::open).use { pools ->
            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            val bindingId = store.tuple.bindingId
            repeat(PagesContentStorePools.WRITER_MAX_POOL_SIZE + 1) {
                late.hold()
                shouldThrow<ContentStoreUnavailableException> {
                    pools.withConnection(bindingId, StoreRole.WRITER, deadlineMs = 150) { _ -> error("must not run late") }
                }
                val opened = late.releaseAfterDeadline()
                awaitTrue { opened.isClosed }
                pools.activeBorrows(bindingId, StoreRole.WRITER) shouldBe 0
            }
            late.passThrough()

            // More late checkouts than the pool holds: a single leaked one per attempt would exhaust it by now.
            verifyExhaustion(pools, bindingId, StoreRole.WRITER, store.writer.username, max = 2)
            pools.activeBorrows(bindingId, StoreRole.WRITER) shouldBe 0

            // Interrupted caller: the same single-owner rule on the cancellation path.
            late.hold()
            val interrupted = AtomicInteger(0)
            val caller =
                Thread {
                    runCatching { pools.withConnection(bindingId, StoreRole.READER, deadlineMs = 3000) { _ -> } }
                        .onFailure { if (it is ContentStoreUnavailableException) interrupted.incrementAndGet() }
                }.apply { start() }
            late.awaitOpened()
            caller.interrupt()
            caller.join(5000)
            interrupted.get() shouldBe 1
            val opened = late.releaseAfterDeadline()
            awaitTrue { opened.isClosed }
            pools.activeBorrows(bindingId, StoreRole.READER) shouldBe 0
        }
        awaitTrue { backendSessions(store.writer.username) == 0 && backendSessions(store.reader.username) == 0 }
    }

    /** 1350-r3.8: a generation disposed while its checkout is in flight closes the connection and drains to zero. */
    @Test
    fun `T5 a checkout completing after its generation was disposed is closed and uncounted`() {
        val store = provisionStore(UUID.randomUUID(), "t5disp")
        val late = LateCheckout()
        PagesContentStorePools(connectionLimit = 6, defaultDeadlineMs = 3000, checkout = late::open).use { pools ->
            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            late.hold()
            val exec = Executors.newSingleThreadExecutor()
            val caller =
                exec.submit<String> {
                    runCatching { pools.withConnection(store.tuple.bindingId, StoreRole.READER) { _ -> "served" } }
                        .getOrElse { it::class.java.simpleName }
                }
            late.awaitOpened()
            pools.dispose(store.tuple.bindingId)
            val opened = late.releaseAfterDeadline()
            caller.get(5, TimeUnit.SECONDS) shouldBe ContentStoreUnavailableException::class.java.simpleName
            awaitTrue { opened.isClosed }
            pools.reservedCapacity() shouldBe 0
            exec.shutdownNow()
        }
    }

    /** 1350-r3.8: while `rotate` drains a binding, a second attach of it is refused before any probe or reservation. */
    @Test
    fun `T2 attach of a binding that is still draining is refused and leaves the reservation unchanged`() {
        val store = provisionStore(UUID.randomUUID(), "t2drain")
        PagesContentStorePools(connectionLimit = 24, defaultDeadlineMs = 500).use { pools ->
            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val exec = Executors.newFixedThreadPool(2)
            val reader =
                exec.submit {
                    pools.withConnection(store.tuple.bindingId, StoreRole.READER) { _ ->
                        held.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                }
            held.await(5, TimeUnit.SECONDS) shouldBe true
            val rotation = exec.submit { pools.rotate(store.tuple, 2L, fleet, store.reader, store.writer) }
            awaitTrue { pools.drainingCount() == 1 }
            val before = pools.reservedCapacity()
            before shouldBe 6
            val probes = AtomicInteger(0)
            shouldThrow<ContentStoreUnavailableException> {
                pools.attach(store.tuple, 1L, fleet, store.reader, store.writer) { t, g, f, r, w ->
                    probes.incrementAndGet()
                    ContentStoreProbe.verify(t, g, f, r, w)
                }
            }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            probes.get() shouldBe 0
            pools.reservedCapacity() shouldBe before
            pools.activeCount() shouldBe 0
            release.countDown()
            reader.get(5, TimeUnit.SECONDS)
            rotation.get(10, TimeUnit.SECONDS)
            pools.reservedCapacity() shouldBe 6
            pools.activeCount() shouldBe 1
            pools.withConnection(store.tuple.bindingId, StoreRole.READER) { db -> db.isValid(1) } shouldBe true
            exec.shutdownNow()
        }
    }

    /** Checkout seam: opens the real connection, then parks uninterruptibly until the test lets it return. */
    private class LateCheckout {
        private class Gate {
            val opened = LinkedBlockingQueue<Connection>()
            val proceed = CountDownLatch(1)
        }

        @Volatile
        private var gate: Gate? = null

        fun hold() {
            gate = Gate()
        }

        fun passThrough() {
            gate = null
        }

        fun open(source: DataSource): Connection {
            val current = gate
            val connection = source.connection
            if (current == null) return connection
            current.opened.add(connection)
            while (true) {
                try {
                    current.proceed.await()
                    return connection
                } catch (_: InterruptedException) {
                    // A completed driver call ignores a late cancel; keep the flag clear as that call would.
                }
            }
        }

        fun awaitOpened() {
            val current = checkNotNull(gate)
            awaitTrue { current.opened.isNotEmpty() }
        }

        fun releaseAfterDeadline(): Connection {
            val current = checkNotNull(gate)
            val connection = checkNotNull(current.opened.poll(5, TimeUnit.SECONDS)) { "checkout never opened a connection" }
            current.proceed.countDown()
            return connection
        }
    }

    @Test
    fun `T5 unreachable target and disposed generation return 503 page_unavailable never 429`() {
        val installation = UUID.randomUUID()
        val store = provisionStore(installation, "t5")
        val unusedPort = ServerSocket(0).use { it.localPort }
        val unreachableTuple =
            store.tuple.copy(
                target =
                    PhysicalTarget(
                        WitnessLocation.Postgres(
                            "127.0.0.1",
                            unusedPort,
                            store.tuple.target.server.database,
                            store.tuple.target.server.schema,
                        ),
                        store.tuple.target.systemIdentifier,
                    ),
            )
        PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 500).use { pools ->
            // Attach bypassing probe to construct pool pointed at unreachable endpoint (0 active borrows).
            val dummyProbe = ContentStoreProbe.verify(store.tuple, 1L, fleet, store.reader, store.writer)
            pools.attach(unreachableTuple, 1L, fleet, store.reader, store.writer) { _, _, _, _, _ -> dummyProbe }
            val ex =
                shouldThrow<ContentStoreUnavailableException> {
                    pools.withConnection(unreachableTuple.bindingId, StoreRole.READER, deadlineMs = 500) { _ -> }
                }
            ex.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

            // Disposed generation also returns 503 page.unavailable, recovering when reattached to healthy target.
            pools.dispose(unreachableTuple.bindingId)
            shouldThrow<ContentStoreUnavailableException> {
                pools.withConnection(unreachableTuple.bindingId, StoreRole.READER, deadlineMs = 500) { _ -> }
            }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            pools.withConnection(store.tuple.bindingId, StoreRole.READER) { db ->
                db.prepareStatement("SELECT 1").use { it.executeQuery().use { rs -> rs.next() shouldBe true } }
            }
        }
    }

    @Test
    fun `A1 credential envelopes bind workspace binding generation and role in AAD and refuse mount traversal`() {
        val keyBytes = ByteArray(32) { (it + 7).toByte() }
        val encryptor =
            CredentialEncryptor(
                object : KeyProvider {
                    override val name: String = "test"
                    private val k = DataKey(1, keyBytes)

                    override fun current(): DataKey = k

                    override fun byVersion(version: Int): DataKey? = if (version == 1) k else null
                },
            )
        val mount = Files.createDirectory(tempDir.resolve("runtime-secrets")).toRealPath()
        val secretFile = mount.resolve("reader_ref")
        Files.write(secretFile, WitnessCoordinates.encode(mapOf("username" to "r_user", "password" to "r_pass")))
        val adapter = ContentStoreCredentialAdapter(encryptor, mount)

        val ws = UUID.randomUUID()
        val bid = UUID.randomUUID()
        val resolved = adapter.resolve(StoreRole.READER, "reader_ref")
        resolved.use { login ->
            val env = adapter.encrypt(ws, bid, 1L, StoreRole.READER, login)
            adapter.decrypt(ws, bid, 1L, StoreRole.READER, env).use { out ->
                out.useSecret { u, p ->
                    u shouldBe "r_user"
                    p shouldBe "r_pass"
                }
            }
            // Swap each of the 4 AAD components -> GCM tag failure.
            shouldThrow<CredentialDecryptionException> { adapter.decrypt(UUID.randomUUID(), bid, 1L, StoreRole.READER, env) }
            shouldThrow<CredentialDecryptionException> { adapter.decrypt(ws, UUID.randomUUID(), 1L, StoreRole.READER, env) }
            shouldThrow<CredentialDecryptionException> { adapter.decrypt(ws, bid, 2L, StoreRole.READER, env) }
            shouldThrow<CredentialDecryptionException> { adapter.decrypt(ws, bid, 1L, StoreRole.WRITER, env) }
        }
        shouldThrow<IllegalArgumentException> { adapter.resolve(StoreRole.READER, "../outside") }
    }

    @Test
    fun `A1 content SQL enforces reader view confinement, writer DDL denial, identity routine grants, and 6-part create receipts`() {
        val installation = UUID.randomUUID()
        val store = provisionStore(installation, "a1sql")
        val schema = store.tuple.target.server.schema
        verifyReaderSqlConfinement(store, schema)
        verifyOutsiderIdentityDenied(schema)
        verifyWriterDdlAndCreateReceipts(store, schema)
    }

    private fun verifyReaderSqlConfinement(
        store: ProvisionedStore,
        schema: String,
    ) {
        store.reader.useSecret { u, p ->
            DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, u, p).use { db ->
                val pubView = ContentStoreContract.qualified(schema, ContentStoreContract.PUBLISHED_VIEW)
                db.prepareStatement("SELECT count(*) FROM $pubView").use {
                    it.executeQuery().use { rs -> rs.next() shouldBe true }
                }
                val markerView = ContentStoreContract.qualified(schema, ContentStoreContract.MARKER_VIEW)
                db.prepareStatement("SELECT workspace_id FROM $markerView").use {
                    it.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getObject(1, UUID::class.java) shouldBe store.tuple.workspaceId
                    }
                }
                val idFn = ContentStoreContract.qualified(schema, ContentStoreContract.IDENTITY_FUNCTION)
                db.prepareStatement("SELECT $idFn()").use {
                    it.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getString(1) shouldBe store.tuple.target.systemIdentifier
                    }
                }
                for (table in ContentStoreContract.tables) {
                    val err =
                        shouldThrow<SQLException> {
                            db.prepareStatement("SELECT 1 FROM ${ContentStoreContract.qualified(schema, table)}").use { it.executeQuery() }
                        }
                    err.sqlState shouldBe "42501"
                }
            }
        }
    }

    private fun verifyOutsiderIdentityDenied(schema: String) {
        val outsider = "dp_p4_outsider_${UUID.randomUUID().toString().take(8)}"
        createdRoles.add(outsider)
        SharedPostgres.ownerJdbc.execute("""CREATE ROLE "$outsider" LOGIN PASSWORD 'outpass'""")
        SharedPostgres.ownerJdbc.execute("""GRANT USAGE ON SCHEMA "$schema" TO "$outsider"""")
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, outsider, "outpass").use { db ->
            val err =
                shouldThrow<SQLException> {
                    db.prepareStatement("SELECT ${ContentStoreContract.qualified(schema, ContentStoreContract.IDENTITY_FUNCTION)}()").use {
                        it.executeQuery()
                    }
                }
            err.sqlState shouldBe "42501"
        }
    }

    private fun verifyWriterDdlAndCreateReceipts(
        store: ProvisionedStore,
        schema: String,
    ) {
        store.writer.useSecret { u, p ->
            DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, u, p).use { db ->
                shouldThrow<SQLException> {
                    db.prepareStatement("""CREATE TABLE "$schema".forbid (id int)""").use { it.execute() }
                }.sqlState shouldBe "42501"

                val siteId = UUID.randomUUID()
                val journal = ContentStoreJournal(db, schema)
                val channels = listOf("session", "consent:c1:1", "consent:c1:2", "service:s1:1")
                val records =
                    channels.map { ch ->
                        val recId = UUID.randomUUID()
                        seedRecord(db, schema, recId, siteId)
                        val cr =
                            ContentCreateReceipt(store.tuple.bindingId, siteId, "faq", "actor-1", ch, "idem-1", "a".repeat(64), recId, 1L)
                        journal.insertCreateReceipt(cr)
                        cr
                    }
                records.forEach { expected ->
                    journal.findCreateReceipt(
                        expected.bindingId,
                        expected.siteId,
                        expected.recordType,
                        expected.stableActor,
                        expected.channelActorRevision,
                        expected.idempotencyKey,
                    ) shouldBe expected
                }
                val dupRec = UUID.randomUUID()
                seedRecord(db, schema, dupRec, siteId)
                shouldThrow<SQLException> {
                    journal.insertCreateReceipt(records.first().copy(recordId = dupRec))
                }.sqlState shouldBe "23505"
                val nullSql =
                    """
                    INSERT INTO ${ContentStoreContract.qualified(schema, "content_create_requests")}
                    (binding_id, site_id, record_type, stable_actor, channel_actor_revision, idempotency_key,
                     command_digest, record_id, original_revision)
                    VALUES (?, ?, 'faq', 'actor-1', NULL, 'idem-2', '${"b".repeat(64)}', ?, 1)
                    """.trimIndent()
                shouldThrow<SQLException> {
                    db.prepareStatement(nullSql).use { st ->
                        st.setObject(1, store.tuple.bindingId)
                        st.setObject(2, siteId)
                        st.setObject(3, dupRec)
                        st.executeUpdate()
                    }
                }.sqlState shouldBe "23502"
            }
        }
    }

    @Test
    fun `d5 unsupported physical content_store_state version refuses attach and rotation with page_incompatible and frees static 6`() {
        val installation = UUID.randomUUID()
        val store = provisionStore(installation, "d5ver")
        val schema = store.tuple.target.server.schema
        // Mutate schema_version check and value to 2 (unsupported by released content-store=[1,1]).
        SharedPostgres.ownerJdbc.execute(
            """ALTER TABLE "$schema".content_store_state DROP CONSTRAINT content_store_state_schema_version_check""",
        )
        SharedPostgres.ownerJdbc.execute("""UPDATE "$schema".content_store_state SET schema_version = 2""")

        PagesContentStorePools(connectionLimit = 6, defaultDeadlineMs = 500).use { pools ->
            val err =
                shouldThrow<DatapipelinesException> {
                    pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
                }
            err.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
            err.message.orEmpty() shouldContain "dp-pages-store migrate --binding ${store.tuple.bindingId}"
            pools.reservedCapacity() shouldBe 0
            pools.activeCount() shouldBe 0
            backendSessions(store.reader.username) shouldBe 0
            backendSessions(store.writer.username) shouldBe 0

            // Restore version to 1 -> attach succeeds.
            SharedPostgres.ownerJdbc.execute("""UPDATE "$schema".content_store_state SET schema_version = 1""")
            pools.attach(store.tuple, 1L, fleet, store.reader, store.writer)
            pools.reservedCapacity() shouldBe 6

            // Bump to 2 before rotation -> rotation refuses with page_incompatible and releases reservation.
            SharedPostgres.ownerJdbc.execute("""UPDATE "$schema".content_store_state SET schema_version = 2""")
            shouldThrow<DatapipelinesException> {
                pools.rotate(store.tuple, 2L, fleet, store.reader, store.writer)
            }.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
            pools.reservedCapacity() shouldBe 0
        }
    }

    private fun verifyExhaustion(
        pools: PagesContentStorePools,
        bindingId: UUID,
        role: StoreRole,
        roleUser: String,
        max: Int,
    ) {
        val held = CountDownLatch(max)
        val release = CountDownLatch(1)
        val exec = Executors.newFixedThreadPool(max + 1)
        val holders =
            (1..max).map {
                exec.submit {
                    pools.withConnection(bindingId, role, deadlineMs = 2000) { db ->
                        held.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        db.prepareStatement("SELECT 1").use { it.executeQuery().use { rs -> rs.next() } }
                    }
                }
            }
        held.await(5, TimeUnit.SECONDS) shouldBe true
        backendSessions(roleUser) shouldBeLessThanOrEqual max

        // (max + 1)th concurrent caller fails within 500 ms with 429 page.busy (Retry-After: 1).
        val busy =
            shouldThrow<ContentStoreBusyException> {
                pools.withConnection(bindingId, role, deadlineMs = 500) { _ -> }
            }
        busy.code shouldBe PagesErrorCodes.PAGE_BUSY
        busy.retryAfterSeconds shouldBe 1L
        backendSessions(roleUser) shouldBeLessThanOrEqual max

        // Pre-deadline release lets waiting caller succeed.
        val waiter =
            exec.submit<Boolean> {
                pools.withConnection(bindingId, role, deadlineMs = 1500) { db ->
                    db.prepareStatement("SELECT 1").use { it.executeQuery().use { rs -> rs.next() } }
                }
            }
        Thread.sleep(100)
        release.countDown()
        holders.forEach { it.get(5, TimeUnit.SECONDS) }
        waiter.get(5, TimeUnit.SECONDS) shouldBe true
        exec.shutdownNow()
    }

    private fun seedRecord(
        db: java.sql.Connection,
        schema: String,
        recordId: UUID,
        siteId: UUID,
    ) {
        db.autoCommit = false
        try {
            db
                .prepareStatement(
                    """
                    INSERT INTO ${ContentStoreContract.qualified(schema, "content_records")}
                    (id, site_id, record_type, edit_revision, working_revision, archived, created_at, created_by, updated_at, updated_by)
                    VALUES (?, ?, 'faq', 1, 1, false, now(), 'actor-1', now(), 'actor-1')
                    """.trimIndent(),
                ).use { st ->
                    st.setObject(1, recordId)
                    st.setObject(2, siteId)
                    st.executeUpdate()
                }
            db
                .prepareStatement(
                    """
                    INSERT INTO ${ContentStoreContract.qualified(schema, "content_record_revisions")}
                    (record_id, revision, shape_id, shape_version, working_slug, payload_json, author, created_at)
                    VALUES (?, 1, ?, 1, 'hello', '{}'::jsonb, 'actor-1', now())
                    """.trimIndent(),
                ).use { st ->
                    st.setObject(1, recordId)
                    st.setObject(2, UUID.randomUUID())
                    st.executeUpdate()
                }
            db.commit()
        } catch (ex: Throwable) {
            runCatching { db.rollback() }
            throw ex
        } finally {
            db.autoCommit = true
        }
    }

    private fun PagesContentStorePools.activeBorrows(
        bindingId: UUID,
        role: StoreRole,
    ): Int = checkNotNull(poolSettings(bindingId, role)).activeBorrows

    private fun backendSessions(roleName: String): Int =
        checkNotNull(
            SharedPostgres.ownerJdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE usename = ? AND pid <> pg_backend_pid()",
                Int::class.java,
                roleName,
            ),
        )

    private data class ProvisionedStore(
        val tuple: BindingTuple,
        val reader: StoreLogin,
        val writer: StoreLogin,
    )

    private fun provisionStore(
        installation: UUID,
        tag: String,
    ): ProvisionedStore {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val migPass = "mig_$suffix"
        val rdrPass = "rdr_$suffix"
        val wtrPass = "wtr_$suffix"
        val workspaceId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        createdSchemas.add(schema)
        createdRoles.addAll(listOf(reader, writer, migrator))

        val admin = SharedPostgres.ownerJdbc
        val dbName = SharedPostgres.postgres.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD '$migPass'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD '$rdrPass'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD '$wtrPass'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")

        val rawSql = TestRepoFiles.read("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray(Charsets.UTF_8)))
        val rendered =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", checksum)
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, migrator, migPass).use { conn ->
            conn.createStatement().use { it.execute(rendered) }
        }

        val sysId =
            checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val server = WitnessLocation.Postgres(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort, dbName, schema)
        val tuple = BindingTuple(installation, workspaceId, bindingId, PhysicalTarget(server, sysId))
        return ProvisionedStore(tuple, StoreLogin(reader, rdrPass.toCharArray()), StoreLogin(writer, wtrPass.toCharArray()))
    }

    private companion object {
        fun awaitTrue(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
            condition() shouldBe true
        }
    }
}
