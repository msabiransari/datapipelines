package co.datapipelines.pages

import co.datapipelines.pages.witness.DirectoryCustodyClosure
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryExtRpcDispatch
import co.datapipelines.pages.witness.DirectoryRuntime
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.ReconciliationStepBounds
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessRefusedException
import co.datapipelines.pages.witness.WitnessUnavailableException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.StandardProtocolFamily.UNIX
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Direct `:modules:pages` unit & PostgreSQL tests covering `ContentStoreModels`, `ContentStoreJournal`,
 * `DirectoryCustodyExtension`, `DirectoryCustodyStore`, `DirectoryCustodyCodecs`, `DirectoryCustodyClosure`,
 * `DirectoryRuntimeCustodyPort`, `WitnessCustodyPort`, and `PostgresCustodyExtension`.
 */
class ContentStoreAndCustodyUnitTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `ContentStoreModels contracts, secret zeroing, and exception codes behave consistently`() {
        val login = StoreLogin("dp_reader", "secret-pass".toCharArray())
        login.useSecret { u, p ->
            u shouldBe "dp_reader"
            p shouldBe "secret-pass"
        }
        login.close()
        login.useSecret { _, p -> p.all { it == '\u0000' } shouldBe true }

        ContentStoreContract.qualified("cs_1", "content_records") shouldBe """"cs_1"."content_records""""
        StoreRole.READER.wire shouldBe "reader"
        StoreRole.WRITER.wire shouldBe "writer"
        ContentStoreBusyException().code shouldBe PagesErrorCodes.PAGE_BUSY
        ContentStoreUnavailableException("down").code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

        val ws = UUID.randomUUID()
        val bid = UUID.randomUUID()
        val sid = UUID.randomUUID()
        val req = ContentStoreAttachRequest(ws, sid, 1L, bid, "h", 5432, "db", "cs", "r", "w")
        req.bindingId shouldBe bid
        val b = ContentStoreBinding(ws, bid, "1001", "cs", 1, byteArrayOf(1), byteArrayOf(2), 1L, 1L, Instant.EPOCH)
        b.schemaLevel shouldBe 1
        val op = ContentOperationReceipt(UUID.randomUUID(), 1L, 1L, OperationOutcome.COMMITTED, "a", "c", "d", "k", null, null, null, 1L)
        op.outcome shouldBe OperationOutcome.COMMITTED
        val cr = ContentCreateReceipt(bid, sid, "faq", "act", "session", "k1", "a".repeat(64), UUID.randomUUID(), 1L)
        cr.recordType shouldBe "faq"
        val marker = ContentMarker(ContinuityScope(UUID.randomUUID(), ws), StoreParticipant(bid, 1L), 1L, 1L)
        ContentStoreProbeResult("1001", 1, "a".repeat(64), marker, "r", "w").schemaVersion shouldBe 1
    }

    @Test
    fun `ContentStoreJournal exercises observe, lock, first attach, write, recover, retained check, and create receipts`() {
        val inst = UUID.randomUUID()
        val ws = UUID.randomUUID()
        val bid = UUID.randomUUID()
        val schema = provisionContentStoreSchema(ws, bid)
        val scope = ContinuityScope(inst, ws)
        val part = StoreParticipant(bid, 1L)
        val siteId = UUID.randomUUID()

        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            val journal = ContentStoreJournal(db, schema)
            val m0 = journal.observeMarker(scope, part).shouldNotBeNull()
            m0.committedSequence shouldBe 0L
            m0.epoch shouldBe 0L
            journal.hasRetainedRecords(siteId) shouldBe false

            val op1 = UUID.randomUUID()
            db.autoCommit = false
            val r1 = journal.advanceFirstAttach(scope, part, 1L, 1L, op1)
            db.commit()
            r1.outcome shouldBe OperationOutcome.COMMITTED
            // Idempotent replay of first attach returns existing receipt.
            db.autoCommit = false
            journal.advanceFirstAttach(scope, part, 1L, 1L, op1) shouldBe r1
            db.commit()

            verifyJournalWriteAndRecover(db, journal, scope, part, schema, siteId)
            verifyJournalCreateReceipts(db, journal, bid, siteId, schema)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyJournalWriteAndRecover(
        db: java.sql.Connection,
        journal: ContentStoreJournal,
        scope: ContinuityScope,
        part: StoreParticipant,
        schema: String,
        siteId: UUID,
    ) {
        val m1 = MetadataMarker(scope, 1L, 1L, part)
        val c1 = ContentMarker(scope, part, 1L, 1L)
        val m2 = MetadataMarker(scope, 2L, 2L, part)
        val c2 = ContentMarker(scope, part, 2L, 2L)
        val op2 = UUID.randomUUID()
        val head1 = UUID.randomUUID()
        val head2 = UUID.randomUUID()
        val pre2 = ContinuityPin(head1, ParticipantMarkers(m1, c1))
        val res2 = WorkspaceReservation(op2, pre2, head2, ParticipantMarkers(m2, c2))
        val recId = UUID.randomUUID()

        db.autoCommit = false
        val w2 =
            journal.write(res2, auditActor = "author") { conn ->
                insertTestContentRecord(conn, schema, recId, siteId)
                recId to 1L
            }
        db.commit()
        w2.recordId shouldBe recId
        journal.readOperation(op2) shouldBe w2
        journal.hasRetainedRecords(siteId) shouldBe true
        // Idempotent replay of committed write.
        db.autoCommit = false
        journal.write(res2) { null to null } shouldBe w2
        db.commit()

        // Recovery tombstone on next sequence, plus idempotent replay on recover & write.
        val m3 = MetadataMarker(scope, 3L, 3L, part)
        val c3 = ContentMarker(scope, part, 3L, 3L)
        val op3 = UUID.randomUUID()
        val pre3 = ContinuityPin(head2, ParticipantMarkers(m2, c2))
        val res3 = WorkspaceReservation(op3, pre3, UUID.randomUUID(), ParticipantMarkers(m3, c3))
        db.autoCommit = false
        val t3 = journal.recover(res3)
        db.commit()
        t3.outcome shouldBe OperationOutcome.CANCELLED
        db.autoCommit = false
        journal.recover(res3) shouldBe t3
        journal.write(res3) { null to null } shouldBe t3
        db.commit()
    }

    private fun verifyJournalCreateReceipts(
        db: java.sql.Connection,
        journal: ContentStoreJournal,
        bindingId: UUID,
        siteId: UUID,
        schema: String,
    ) {
        val recId = UUID.randomUUID()
        db.autoCommit = false
        insertTestContentRecord(db, schema, recId, siteId)
        val cr = ContentCreateReceipt(bindingId, siteId, "faq", "a1", "session", "idem-1", "a".repeat(64), recId, 1L)
        journal.insertCreateReceipt(cr)
        db.commit()
        journal.findCreateReceipt(bindingId, siteId, "faq", "a1", "session", "idem-1") shouldBe cr
        journal.findCreateReceipt(bindingId, siteId, "faq", "a1", "session", "absent").shouldBeNull()
    }

    @Test
    fun `Directory custody extension, off-host closures, and ordinary sock RPC client cover full lifecycle`() {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val root = Files.createTempDirectory(Path.of("/tmp"), "pgs-dir-")
        try {
            Files.createFile(root.resolve("writer.lock"))
            val dw = DirectoryWitness(root, identity)
            val head0 = dw.provision(1L, "enrolled".toByteArray())
            val ext = DirectoryCustodyExtension(root, identity)
            ext.writeCutoverOnce(head0)
            ext.readCutover().sequence shouldBe 0L

            val ws = UUID.randomUUID()
            val scope = ContinuityScope(identity.installation, ws)
            val auth = WorkspaceAuthority(dw)
            val held = auth.close(auth.join(auth.observe(scope)))
            val eid = UUID.randomUUID()
            val op = UUID.randomUUID()
            val bid = UUID.randomUUID()
            ext.recordReport(buildReportRequest(held, eid, ws)) shouldBe eid
            ext.appendRegisteredMigrationPin(
                held.deployment,
                RegisteredMigrationPin(identity.installation, ws, bid, 1L, UUID.randomUUID(), "2026-12-28T00:00:00Z", 1, "dp_w"),
            )
            ext.lookupRegisteredMigrationPin(ws, bid, 1L).shouldNotBeNull().dedicatedLogin shouldBe "dp_w"
            ext.verifyConsistency() shouldBe true

            verifyDirectoryRpcClientOverSocket(root, identity, ext, ws, eid, op, bid, held)
            verifyDirectoryClosureRoundTrip(root, identity, ext)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Suppress("LongParameterList")
    private fun verifyDirectoryRpcClientOverSocket(
        root: Path,
        identity: WitnessIdentity,
        ext: DirectoryCustodyExtension,
        ws: UUID,
        eid: UUID,
        op: UUID,
        bid: UUID,
        held: WorkspacePrefix,
    ) {
        val sockPath = root.resolve("ordinary.sock")
        val exec = Executors.newSingleThreadExecutor()
        ServerSocketChannel.open(UNIX).use { srv ->
            srv.bind(UnixDomainSocketAddress.of(sockPath))
            val task =
                exec.submit {
                    repeat(13) {
                        srv.accept().use { ch ->
                            readBuf(ch, Int.SIZE_BYTES)
                            val len = readBuf(ch, Int.SIZE_BYTES).int
                            val req = WitnessCoordinates.document(readBuf(ch, len).array())
                            val reply =
                                try {
                                    DirectoryExtRpcDispatch.handle(ext, req["op"] as String, req)
                                } catch (ex: WitnessRefusedException) {
                                    mapOf("status" to "refused", "message" to (ex.message ?: "refused"))
                                } catch (ex: WitnessUnavailableException) {
                                    mapOf("status" to "unavailable", "message" to (ex.message ?: "unavailable"))
                                }
                            val body = WitnessCoordinates.encode(reply)
                            writeBuf(ch, ByteBuffer.allocate(Int.SIZE_BYTES).putInt(body.size).flip())
                            writeBuf(ch, ByteBuffer.wrap(body))
                        }
                    }
                }
            val rt = DirectoryRuntime(WitnessLocation.Directory(root), identity)
            val port = rt.reconciliationPort()
            rt.probeWriterProtocol() shouldBe 2
            val found = port.findReport(eid).shouldNotBeNull()
            port.pendingOperation(eid).shouldBeNull()
            port.beginReconciliation(found, UUID.randomUUID(), 1L, op) shouldBe op
            port.pendingOperation(eid) shouldBe op
            port.liveOperation(ws)?.operationId shouldBe op
            port.recordStep(op, "k1", "v1".toByteArray())
            port.lookupRegisteredMigrationPin(ws, bid, 1L).shouldNotBeNull()
            port.readCutover().sequence shouldBe 0L
            port.consumeReport(eid, op)
            port.reconciledRelease(eid, op, found.canonicalReleasePayload)
            port
                .operationView(operationId = op)
                .shouldNotBeNull()
                .releasedAtSequence
                .shouldNotBeNull()
            shouldThrow<WitnessRefusedException> { port.reconciledRelease(eid, op, found.canonicalReleasePayload) }
            task.get(10, TimeUnit.SECONDS)
        }
        exec.shutdownNow()
        shouldThrow<WitnessUnavailableException> { DirectoryExtRpcDispatch.handle(ext, "bogus", emptyMap()) }
        ReconciliationStepBounds.KEY_PATTERN.matches("a.b:1") shouldBe true
        ReconciliationStepBounds.KEY_PATTERN.matches("BAD!") shouldBe false
        held.state shouldBe WorkspacePrefix.State.HELD
    }

    private fun verifyDirectoryClosureRoundTrip(
        root: Path,
        identity: WitnessIdentity,
        ext: DirectoryCustodyExtension,
    ) {
        val offHost = Files.createDirectory(tempDir.resolve("offhost-unit"))
        val open = DirectoryCustodyClosure.appendIntervalEvent(offHost, identity, 1L, "open", null)
        val capDir = offHost.resolve("cap-1")
        val closure = DirectoryCustodyClosure.capture(root, identity, capDir, "fence-1")
        DirectoryCustodyClosure.verifyCapture(capDir, identity).head shouldBe closure.head
        DirectoryCustodyClosure.appendIntervalEvent(
            offHost,
            identity,
            1L,
            "close",
            open.eventDigest,
            captureRef = "cap-1",
            headDigest = closure.head.digest,
            extensionSetSha256 = closure.extensionSetSha256,
        )
        DirectoryCustodyClosure.readIntervalHistory(offHost, identity).size shouldBe 2
        DirectoryCustodyClosure.provesLastIntervalClosed(offHost, identity, closure, "cap-1") shouldBe true
        DirectoryCustodyClosure.reinstateOrVerifyDescendant(root, identity, capDir, true, true) shouldBe true
        ext.verifyConsistency() shouldBe true
    }

    @Test
    fun `PostgresCustodyExtension covers full PG custody-v1 report, pin, step, consume, release, and views`() {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val baseSchema = "pw_$suffix"
        val owner = "dp_po_$suffix"
        val runtime = "dp_pr_$suffix"
        val operator = "dp_pc_$suffix"
        val pass = "pw_$suffix"
        bootstrapPgWitness(identity, baseSchema, owner, runtime, operator, pass)

        val sysId = readPgSingle("SELECT system_identifier::text FROM pg_catalog.pg_control_system()")
        val metaSysId = if (sysId == "9999999999999999999") "9999999999999999998" else "9999999999999999999"
        val loc = WitnessLocation.Postgres(pg.host, pg.firstMappedPort, pg.databaseName, baseSchema)
        val opDs = pgDataSource(operator, pass)
        val rtDs = pgDataSource(runtime, pass)
        val opPin = PrimaryWitnessPin(identity, loc, sysId, operator, custodian = true, setOf(metaSysId))
        val rtPin = PrimaryWitnessPin(identity, loc, sysId, runtime, custodian = false, setOf(metaSysId))
        val opBase = PostgresWitness(opDs, opPin)
        opBase.provision(1L, "enrolled".toByteArray())
        installPgCustodyV1(owner, pass)

        val opExt = PostgresCustodyExtension(opDs, opPin)
        val rtExt = PostgresCustodyExtension(rtDs, rtPin)
        val ws = UUID.randomUUID()
        val scope = ContinuityScope(identity.installation, ws)
        val held = WorkspaceAuthority(opBase).let { a -> a.close(a.join(a.observe(scope))) }
        val eid = UUID.randomUUID()
        val op = UUID.randomUUID()
        val bid = UUID.randomUUID()

        opExt.verifyInstalled()
        opExt.verifyConsistency() shouldBe true
        opExt.readCutover().sequence shouldBe 0L
        opExt.recordReport(buildReportRequest(held, eid, ws)) shouldBe eid
        opExt.appendRegisteredMigrationPin(
            held.deployment,
            RegisteredMigrationPin(identity.installation, ws, bid, 1L, UUID.randomUUID(), "2026-12-28T00:00:00Z", 1, "dp_w"),
        )
        rtExt.lookupRegisteredMigrationPin(ws, bid, 1L).shouldNotBeNull().dedicatedLogin shouldBe "dp_w"
        val rep = rtExt.findReport(eid).shouldNotBeNull()
        rtExt.beginReconciliation(rep, UUID.randomUUID(), 1L, op) shouldBe op
        rtExt.pendingOperation(eid) shouldBe op
        rtExt.liveOperation(ws)?.operationId shouldBe op
        rtExt.recordStep(op, "s1", "val".toByteArray())
        rtExt.consumeReport(eid, op)
        rtExt.reconciledRelease(eid, op, rep.canonicalReleasePayload)
        rtExt
            .operationView(operationId = op)
            .shouldNotBeNull()
            .releasedAtSequence
            .shouldNotBeNull()
        rtExt.operationView(evidenceId = eid).shouldNotBeNull().consumed shouldBe true
    }

    private fun provisionContentStoreSchema(
        workspaceId: UUID,
        bindingId: UUID,
    ): String {
        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val schema = "cs_$suffix"
        val reader = "dp_r_$suffix"
        val writer = "dp_w_$suffix"
        val raw = repoRoot().resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql").toFile().readText()
        val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()))
        val sql =
            raw
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", sum)
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            db.createStatement().use { st ->
                st.execute("""CREATE ROLE "$reader" LOGIN PASSWORD 'p'""")
                st.execute("""CREATE ROLE "$writer" LOGIN PASSWORD 'p'""")
                st.execute(sql)
            }
        }
        return schema
    }

    @Suppress("LongParameterList")
    private fun bootstrapPgWitness(
        identity: WitnessIdentity,
        baseSchema: String,
        owner: String,
        runtime: String,
        operator: String,
        pass: String,
    ) {
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            db.createStatement().use { st ->
                st.execute("""CREATE ROLE "$owner" LOGIN PASSWORD '$pass'""")
                st.execute("""CREATE ROLE "$runtime" LOGIN PASSWORD '$pass'""")
                st.execute("""CREATE ROLE "$operator" LOGIN PASSWORD '$pass'""")
                st.execute("""GRANT CREATE ON DATABASE "${pg.databaseName}" TO "$owner"""")
            }
        }
        val bootSql =
            repoRoot()
                .resolve("modules/pages-store/src/main/resources/witness/v1/bootstrap.sql")
                .toFile()
                .readText()
                .replace("\${witnessSchema}", baseSchema)
                .replace("\${witnessRuntime}", runtime)
                .replace("\${witnessOperator}", operator)
                .replace("\${installation}", identity.installation.toString())
                .replace("\${witness}", identity.witness.toString())
        DriverManager.getConnection(pg.jdbcUrl, owner, pass).use { db ->
            db.createStatement().use { it.execute(bootSql) }
        }
    }

    private fun installPgCustodyV1(
        owner: String,
        pass: String,
    ) {
        val install = repoRoot().resolve("modules/pages-store/src/main/resources/witness/custody-v1/install.sql").toFile().readText()
        val verify = repoRoot().resolve("modules/pages-store/src/main/resources/witness/custody-v1/verify.sql").toFile().readText()
        DriverManager.getConnection(pg.jdbcUrl, owner, pass).use { db ->
            db.createStatement().use { st ->
                st.execute(install)
                st.execute(verify)
            }
        }
    }

    private fun pgDataSource(
        user: String,
        pass: String,
    ): PGSimpleDataSource =
        PGSimpleDataSource().apply {
            serverNames = arrayOf(pg.host)
            portNumbers = intArrayOf(pg.firstMappedPort)
            databaseName = pg.databaseName
            this.user = user
            password = pass
        }

    private fun readPgSingle(sql: String): String =
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            db.prepareStatement(sql).use { st ->
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
        }

    private companion object {
        val pg: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine")
                .withCommand("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on", "-c", "full_page_writes=on")
                .also { it.start() }
        }
    }
}

private fun repoRoot(): Path =
    generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }

private fun buildReportRequest(
    held: WorkspacePrefix,
    evidenceId: UUID,
    workspaceId: UUID,
): RecordReportRequest =
    RecordReportRequest(
        expectedHead = held.deployment,
        evidenceId = evidenceId,
        workspaceId = workspaceId,
        holdGeneration = checkNotNull(held.holdGeneration),
        holdPosition = checkNotNull(held.position),
        markers = checkNotNull(held.markers),
        participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
        manifestDigest = "a".repeat(64),
    )

private fun insertTestContentRecord(
    db: java.sql.Connection,
    schema: String,
    recordId: UUID,
    siteId: UUID,
) {
    db
        .prepareStatement(
            """
            INSERT INTO ${ContentStoreContract.qualified(schema, "content_records")}
            (id, site_id, record_type, edit_revision, working_revision, archived, created_at, created_by, updated_at, updated_by)
            VALUES (?, ?, 'faq', 1, 1, false, now(), 'a1', now(), 'a1')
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
            VALUES (?, 1, ?, 1, 'slug', '{}'::jsonb, 'a1', now())
            """.trimIndent(),
        ).use { st ->
            st.setObject(1, recordId)
            st.setObject(2, UUID.randomUUID())
            st.executeUpdate()
        }
}

private fun readBuf(
    ch: java.nio.channels.SocketChannel,
    len: Int,
): ByteBuffer {
    val buf = ByteBuffer.allocate(len)
    while (buf.hasRemaining()) check(ch.read(buf) >= 0)
    return buf.flip()
}

private fun writeBuf(
    ch: java.nio.channels.SocketChannel,
    buf: ByteBuffer,
) {
    while (buf.hasRemaining()) check(ch.write(buf) > 0)
}
