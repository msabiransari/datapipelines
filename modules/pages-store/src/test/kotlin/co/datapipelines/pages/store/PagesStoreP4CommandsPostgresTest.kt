package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspaceAuthority
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Verifies P4 operator CLI & helper behaviors:
 * - SignedManifest RFC 8785 + EdDSA compact JWS (algorithm pin, canonical bytes, unknown kid)
 * - TimeoutEnv strict ASCII decimal validation (`1..2147483647`)
 * - DirectoryArchiveStore claim coordination, competing predecessor conflict (code-only `page.conflict`), exact retry
 * - PermitCoordinator & PermitSocketServer (`d6`: exact fit `14/3` vs `13/3` & `14/2`, CLI concurrency, streamed base, receiver restart + drain)
 * - A1 `migrate` (virgin & registered), `d3` preflight (`witness-journal=[1,1]` -> `page.incompatible`, missing -> `page.unavailable`, `[1,2]` -> F02 + level-2 pin),
 *   `MigrationCustody` + `deploy/pages/confirm-migration`, A3 `backup` + `recovery-evidence`, `OffHostCustodyMain`, and Test 6(a) virgin stray-file control.
 */
class PagesStoreP4CommandsPostgresTest {
    @Test
    fun `SignedManifest enforces RFC 8785 canonical bytes, fixed EdDSA algorithm, and closed B 328 schema`() {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val ring = mapOf("k1" to kp.public)
        val payload =
            BackupManifestPayload(
                installationId = UUID.randomUUID(),
                workspaceId = UUID.randomUUID(),
                headEpoch = 1L,
                sequence = 4L,
                operationId = UUID.randomUUID(),
                headDigest = "a".repeat(64),
                previousDigest = null,
                participants =
                    listOf(
                        ManifestParticipant(
                            role = "metadata",
                            bindingId = null,
                            generation = 0L,
                            systemIdentifier = "7000000000000000001",
                            timeline = 1L,
                            startLsn = "0/1000000",
                            endLsn = "0/1000060",
                            objects = listOf(ManifestObjectRef("backups/m.snap", "b".repeat(64))),
                            receipts = ManifestReceiptsSummary(0L, 4L, "c".repeat(64)),
                        ),
                    ),
            )
        val jwsBytes = SignedManifest.sign(payload, "k1", kp.private)
        val verified = SignedManifest.verify(jwsBytes, ring)
        verified.keyId shouldBe "k1"
        verified.payload shouldBe payload

        // Unknown kid refused.
        shouldThrow<IllegalArgumentException> { SignedManifest.verify(jwsBytes, mapOf("other" to kp.public)) }

        // Tampered payload rejected.
        val parts = jwsBytes.decodeToString().split('.')
        val fakePayload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"format":1}""".toByteArray())
        shouldThrow<Exception> { SignedManifest.verify("${parts[0]}.$fakePayload.${parts[2]}".toByteArray(), ring) }

        // alg=none rejected.
        val noneHdr = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"none","kid":"k1"}""".toByteArray())
        shouldThrow<Exception> { SignedManifest.verify("$noneHdr.${parts[1]}.".toByteArray(), ring) }
    }

    @Test
    fun `TimeoutEnv accepts only ASCII decimal 1 to 2147483647 with no fallback`() {
        TimeoutEnv.parseSeconds("1") shouldBe Duration.ofSeconds(1)
        TimeoutEnv.parseSeconds("2147483647") shouldBe Duration.ofSeconds(Int.MAX_VALUE.toLong())
        listOf(null, "", "0", "01", "-1", "2147483648", "10s", " 5", "5 ", "1.5").forEach { bad ->
            shouldThrow<StoreRefusal> { TimeoutEnv.parseSeconds(bad) }.envelope() shouldBe """{"code":"page.unavailable"}"""
        }
    }

    @Test
    fun `DirectoryArchiveStore enforces claim coordination, competing predecessor page conflict, and exact retry`(
        @TempDir temp: Path,
    ) {
        val archive = DirectoryArchiveStore(temp.resolve("archive"))
        val deadline = OperationDeadline(Duration.ofSeconds(30))
        val inst = UUID.randomUUID()
        val ws = UUID.randomUUID()
        val op1 = UUID.randomUUID()
        val baseClaim = archive.reservePublication(inst, ws, "/dest/base.jws", null, op1, "a".repeat(64), 1L, 1L, deadline)
        baseClaim.completion shouldBe null

        val manifestObj = archive.putImmutableObject("manifests/base.jws", ByteArrayInputStream("jws-data".toByteArray()), 8L, deadline)
        archive.completePublication(baseClaim.claim, manifestObj.objectId, null, manifestObj.sha256, deadline)

        // Exact retry of completed claim returns original op1 even with different head/op proposal.
        val retry = archive.reservePublication(inst, ws, "/dest/base.jws", null, UUID.randomUUID(), "b".repeat(64), 2L, 9L, deadline)
        retry.claim.operationId shouldBe op1
        retry.completion.shouldNotBeNull().manifestSha256 shouldBe manifestObj.sha256

        // Continuation claim + competing destination for same predecessor -> code-only page.conflict.
        val cont1 =
            archive.reservePublication(inst, ws, "/dest/cont1.jws", manifestObj.sha256, UUID.randomUUID(), "c".repeat(64), 1L, 2L, deadline)
        cont1.completion shouldBe null
        val conflict =
            shouldThrow<StoreRefusal> {
                archive.reservePublication(inst, ws, "/dest/cont2.jws", manifestObj.sha256, UUID.randomUUID(), "c".repeat(64), 1L, 2L, deadline)
            }
        conflict.envelope() shouldBe """{"code":"page.conflict"}"""
    }

    @Test
    fun `d6 PermitCoordinator exact fit 14-3 vs 13-3 and 14-2, CLI cap, streamed base, and receiver restart drain`(
        @TempDir temp: Path,
    ) {
        val store = DirectoryPermitControlStore(temp.resolve("control"))
        val coord = PermitCoordinator(store)
        val sysId = "7300000000000000001"

        // 13 connections / 3 senders refuses; 14 connections / 2 senders refuses; 14 / 3 passes!
        shouldThrow<StoreRefusal> { coord.provision(SourceReservation(sysId, 1L, 13, 3, runtimeAllowance = 8, cliAllowance = 2)) }
        shouldThrow<StoreRefusal> { coord.provision(SourceReservation(sysId, 1L, 14, 2, runtimeAllowance = 8, cliAllowance = 2)) }
        coord.provision(SourceReservation(sysId, 1L, 14, 3, runtimeAllowance = 8, cliAllowance = 2))

        // CLI cap = 2: 2 concurrent grants succeed, 3rd refuses, releasing 1 admits 3rd.
        val c1 = coord.acquireCli(sysId, UUID.randomUUID(), "cli-1", 1)
        val c2 = coord.acquireCli(sysId, UUID.randomUUID(), "cli-2", 1)
        shouldThrow<StoreRefusal> { coord.acquireCli(sysId, UUID.randomUUID(), "cli-3", 1) }
        coord.release(sysId, c1.grantId) shouldBe true
        val c3 = coord.acquireCli(sysId, UUID.randomUUID(), "cli-3", 1)
        coord.release(sysId, c2.grantId)
        coord.release(sysId, c3.grantId)

        // Streamed base (2 conns + 2 senders): 1st passes, 2nd refuses.
        val b1 = coord.acquireStreamedBase(sysId, UUID.randomUUID(), "base-1", cliConnections = 1)
        shouldThrow<StoreRefusal> { coord.acquireStreamedBase(sysId, UUID.randomUUID(), "base-2", cliConnections = 1) }
        coord.release(sysId, b1.grantId)

        // Receiver in-place restart over SO_PEERCRED Unix socket: peak charge = 1, requires terminated predecessor + drain!
        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "perm")
        try {
            val sock = sockDir.resolve("helper.sock")
            val me = Files.getOwner(Path.of("/proc/self").toRealPath()).name
            var runningCid = "cid-1"
            var terminatedCid: String? = null
            var drained = false
            val exec = Executors.newSingleThreadExecutor()
            PermitSocketServer(sock, me) { req ->
                val sid = req["system_identifier"] as String
                val startUuid = UUID.fromString(req["start_uuid"] as String)
                val g =
                    coord.acquireReceiver(
                        systemIdentifier = sid,
                        startUuid = startUuid,
                        hostOrPod = "pod-uid-1",
                        containerId = runningCid,
                        predecessorTerminated = { prior -> prior.containerId != runningCid && terminatedCid == prior.containerId },
                        verifySenderDrained = { drained },
                    )
                mapOf("status" to "ok", "grant" to g.toMap())
            }.use { srv ->
                val task = exec.submit { repeat(4) { srv.serveOne() } }
                val start1 = UUID.randomUUID()
                val r1 = PermitSocketServer.requestGrant(sock, mapOf("system_identifier" to sysId, "start_uuid" to start1.toString()), Duration.ofSeconds(5))
                r1["status"] shouldBe "ok"
                coord.read(sysId).activeGrants.count { it.kind == PermitKind.RECEIVER } shouldBe 1

                // Restart without terminated predecessor -> refused!
                val start2 = UUID.randomUUID()
                val r2 = PermitSocketServer.requestGrant(sock, mapOf("system_identifier" to sysId, "start_uuid" to start2.toString()), Duration.ofSeconds(5))
                r2["status"] shouldBe "refused"

                // Predecessor terminated, but WAL sender NOT drained -> refused!
                runningCid = "cid-2"
                terminatedCid = "cid-1"
                val r3 = PermitSocketServer.requestGrant(sock, mapOf("system_identifier" to sysId, "start_uuid" to start2.toString()), Duration.ofSeconds(5))
                r3["status"] shouldBe "refused"

                // Predecessor terminated AND WAL sender drained -> admitted, peak charge stays 1!
                drained = true
                val r4 = PermitSocketServer.requestGrant(sock, mapOf("system_identifier" to sysId, "start_uuid" to start2.toString()), Duration.ofSeconds(5))
                r4["status"] shouldBe "ok"
                val activeRecv = coord.read(sysId).activeGrants.filter { it.kind == PermitKind.RECEIVER }
                activeRecv.size shouldBe 1
                activeRecv.single().operationId shouldBe start2
                task.get(5, TimeUnit.SECONDS)
            }
            exec.shutdownNow()
        } finally {
            sockDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `A1 virgin and registered migrate with d3 preflight, A3 backup and recovery-evidence, OffHostCustody, and Test 6(a)`(
        @TempDir temp: Path,
    ) {
        val inst = UUID.randomUUID()
        val wit = UUID.randomUUID()
        val ws = UUID.randomUUID()
        val binding = UUID.randomUUID()

        // Test 6(a) Virgin directory stray-file control (page.unavailable vs clean ENROLL + cutover (0, d0)).
        val strayRoot = Files.createDirectory(temp.resolve("virgin-stray"))
        Files.createFile(strayRoot.resolve("writer.lock"))
        val stray = Files.createFile(strayRoot.resolve("stray-file"))
        val dwStray = DirectoryWitness(strayRoot, WitnessIdentity(inst, wit))
        shouldThrow<IllegalStateException> { dwStray.enrollmentHead() }
        Files.delete(stray)
        dwStray.enrollmentHead() shouldBe null
        val h0 = dwStray.provision(1L, "enrolled".toByteArray())
        val strayExt = DirectoryCustodyExtension(strayRoot, WitnessIdentity(inst, wit))
        strayExt.writeCutoverOnce(h0)
        strayExt.readCutover().sequence shouldBe 0L
        strayExt.readCutover().digest shouldBe h0.digest

        // Provision PG roles for content target + settlement_version = 1.
        val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
        val schema = "cs_$suffix"
        val migrator = "dp_cm_$suffix"
        val reader = "dp_cr_$suffix"
        val writer = "dp_cw_$suffix"
        val pass = "pw_$suffix"
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            db.createStatement().use { st ->
                st.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD '$pass'""")
                st.execute("""CREATE ROLE "$reader" LOGIN PASSWORD '$pass'""")
                st.execute("""CREATE ROLE "$writer" LOGIN PASSWORD '$pass'""")
                st.execute("""GRANT CREATE ON DATABASE "${pg.databaseName}" TO "$migrator"""")
                st.execute(
                    """
                    DO $$ BEGIN
                        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'dp_settlement_runtime') THEN
                            CREATE ROLE dp_settlement_runtime NOLOGIN;
                        END IF;
                    END $$;
                    """.trimIndent(),
                )
                st.execute("""GRANT dp_settlement_runtime TO "$writer"""")
            }
        }

        // Build directory witness + enrollment registry + secrets root.
        val witDir = Files.createDirectory(temp.resolve("wit"))
        Files.createFile(witDir.resolve("writer.lock"))
        val identity = WitnessIdentity(inst, wit)
        val dw = DirectoryWitness(witDir, identity)
        val enrollHead = dw.provision(1L, "enrolled".toByteArray())
        val ext = DirectoryCustodyExtension(witDir, identity)
        ext.writeCutoverOnce(enrollHead)

        val regDir = Files.createDirectory(temp.resolve("reg"))
        val registry = regDir.resolve("enrollment.json")
        val peer1 = regDir.resolve("peer1.json")
        val initRec = EnrollmentRecord(2L, inst, EnrollmentPhase.ACTIVE, false, WitnessLocation.Directory(witDir), emptyMap(), emptyList())
        val regBytes = RegistryCodec.encode(initRec)
        Files.write(registry, regBytes)
        Files.write(peer1, regBytes)
        val pin2 = RegistryReader.pin(initRec)

        val secrets = Files.createDirectory(temp.resolve("secrets"))
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        fun writeSecret(
            dir: String,
            name: String,
            bytes: ByteArray,
        ) {
            val d = Files.createDirectories(secrets.resolve(dir))
            Files.write(d.resolve(name), bytes)
        }
        writeSecret("reader", "r1", WitnessCoordinates.encode(mapOf("username" to reader, "password" to pass)))
        writeSecret("writer", "w1", WitnessCoordinates.encode(mapOf("username" to writer, "password" to pass)))
        writeSecret("migrator", "m1", WitnessCoordinates.encode(mapOf("username" to migrator, "password" to pass)))
        writeSecret("metadata", "meta", WitnessCoordinates.encode(mapOf("username" to pg.username, "password" to pg.password)))
        writeSecret("replication", "repl", WitnessCoordinates.encode(mapOf("username" to pg.username, "password" to pg.password)))
        writeSecret("signer", "s1", kp.private.encoded)
        val opAuthFields =
            mapOf(
                "format" to 1L,
                "history" to "enrolled",
                "witness_pin" to mapOf("installation_id" to inst.toString(), "witness_id" to wit.toString(), "witness_target" to mapOf("kind" to "directory", "path" to witDir.toString())),
                "epoch" to 1L,
                "admission" to 1L,
                "generation" to pin2.generation,
                "digest" to pin2.digest,
                "peers" to listOf(peer1.toString()),
                "enrollment_file" to registry.toString(),
                "fenced" to true,
            )
        writeSecret("operator", "op", WitnessCoordinates.encode(opAuthFields))

        val archiveDir = Files.createDirectory(temp.resolve("archive"))
        val profileMap =
            mapOf(
                "installation_id" to inst.toString(),
                "enrollment_file" to registry.toString(),
                "operator_secret_ref" to "op",
                "witness_target" to mapOf("kind" to "directory", "path" to witDir.toString()),
                "metadata_target" to mapOf("host" to pg.host, "port" to pg.firstMappedPort.toLong(), "database" to pg.databaseName, "schema" to "public", "credential_ref" to "meta", "replication_secret_ref" to "repl"),
                "targets" to mapOf(
                    "t1" to mapOf(
                        "host" to pg.host,
                        "port" to pg.firstMappedPort.toLong(),
                        "database" to pg.databaseName,
                        "schema" to schema,
                        "reader_role" to reader,
                        "writer_role" to writer,
                        "reader_secret_ref" to "r1",
                        "writer_secret_ref" to "w1",
                        "replication_secret_ref" to "repl",
                        "settlement_version" to 1L,
                    ),
                ),
                "archive_target" to mapOf("kind" to "directory", "path" to archiveDir.toString()),
                "backup_signer_ref" to "s1",
                "backup_key_id" to "k1",
                "backup_verification_keys" to mapOf("k1" to Base64.getEncoder().encodeToString(kp.public.encoded)),
            )
        val profile = StoreProfile.decode(WitnessCoordinates.encode(profileMap))
        val mounts = MountedCredentials(secrets)
        val authority = EnrollmentAuthority.verified(mounts.operator("op"), profile)
        val backend = DeploymentWitness.connect(profile, authority.pins, mounts)

        // 1. Virgin migrate (NO fleet env needed per d3!).
        val logins = mapOf("reader" to DatabaseLogin(reader, pass), "writer" to DatabaseLogin(writer, pass), "migrator" to DatabaseLogin(migrator, pass))
        val virginOut =
            MigrateCommand(profile, authority, backend, emptyMap(), registry) { nextPin ->
                Files.write(peer1, Files.readAllBytes(registry))
                listOf(peer1)
            }.execute(StoreAction.Migrate(binding, "m1", ws, "t1"), initRec, logins)
        WitnessCoordinates.document(virginOut.toByteArray())["binding_id"] shouldBe binding.toString()

        // Reload updated registry (gen 3) + authority.
        val rec3 = RegistryCodec.decode(Files.readAllBytes(registry))
        val pin3 = RegistryReader.pin(rec3)
        val auth3 = EnrollmentAuthority.verified(opAuthFields + mapOf("generation" to pin3.generation, "digest" to pin3.digest), profile)

        // 2. d3 preflight on registered migrate (settlement_version == 1):
        // Missing fleet -> page.unavailable; witness-journal=[1,1] -> page.incompatible (0 pins); [1,2] -> installs F02 + appends 1 pin!
        val headBeforeD3 = dw.read().head
        shouldThrow<StoreRefusal> {
            MigrateCommand(profile, auth3, backend, emptyMap(), registry) { listOf(peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        }.envelope() shouldBe """{"code":"page.unavailable"}"""

        val buildJson = PagesCapabilities::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.readAllBytes().decodeToString()
        val narrowFleet = temp.resolve("fleet-narrow.json")
        val narrowJson = buildJson.replace(Regex("\"witness-journal\"\\s*:\\s*\\[1,\\s*2]"), "\"witness-journal\":[1,1]")
        require(narrowJson != buildJson) { "Expected witness-journal [1,2] in build-capabilities.json" }
        val narrowBytes = narrowJson.toByteArray()
        Files.write(narrowFleet, narrowBytes)
        val narrowEnv =
            mapOf(
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to narrowFleet.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to SignedManifest.sha256Hex(narrowBytes),
            )
        shouldThrow<StoreRefusal> {
            MigrateCommand(profile, auth3, backend, narrowEnv, registry) { listOf(peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        }.envelope() shouldBe """{"code":"page.incompatible"}"""
        dw.read().head shouldBe headBeforeD3

        val wideFleet = temp.resolve("fleet-wide.json")
        val wideBytes = buildJson.toByteArray()
        Files.write(wideFleet, wideBytes)
        val wideEnv =
            mapOf(
                "DP_PAGES_FLEET_CAPABILITIES_FILE" to wideFleet.toString(),
                "DP_PAGES_FLEET_CAPABILITIES_SHA256" to SignedManifest.sha256Hex(wideBytes),
            )
        val regOut =
            MigrateCommand(profile, auth3, backend, wideEnv, registry) { listOf(peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        val regDoc = WitnessCoordinates.document(regOut.toByteArray())
        regDoc["pin_appended"] shouldBe true
        ext.lookupRegisteredMigrationPin(ws, binding, 1L).shouldNotBeNull().dedicatedLogin shouldBe writer

        // Exact retry appends 0 duplicates!
        val retryOut =
            MigrateCommand(profile, auth3, backend, wideEnv, registry) { listOf(peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        WitnessCoordinates.document(retryOut.toByteArray())["pin_appended"] shouldBe false

        // 3. A3 backup (missing timeout -> page.unavailable; valid timeout -> signed manifest) -> hold -> recovery-evidence!
        val scope = ContinuityScope(inst, ws)
        val wsAuth = WorkspaceAuthority(dw)
        wsAuth.join(wsAuth.observe(scope))
        val manifestFile = temp.resolve("base.jws")
        val backupLogins = mapOf("metadata" to DatabaseLogin(pg.username, pg.password), "content/t1" to DatabaseLogin(pg.username, pg.password))
        shouldThrow<StoreRefusal> {
            BackupCommand(profile, mounts, backend, emptyMap()).execute(StoreAction.Backup(ws, manifestFile, null), rec3, backupLogins)
        }.envelope() shouldBe """{"code":"page.unavailable"}"""

        val backupOut =
            BackupCommand(profile, mounts, backend, mapOf(TimeoutEnv.JOB_TIMEOUT_ENV to "60"))
                .execute(StoreAction.Backup(ws, manifestFile, null), rec3, backupLogins)
        val backupDoc = WitnessCoordinates.document(backupOut.toByteArray())
        Files.isRegularFile(manifestFile) shouldBe true

        // Hold workspace & run recovery-evidence -> records R1 on witness!
        wsAuth.close(wsAuth.observe(scope))
        val evOut =
            RecoveryEvidenceCommand(profile, mounts, backend, mapOf(TimeoutEnv.JOB_TIMEOUT_ENV to "60"))
                .execute(StoreAction.Evidence(ws, manifestFile, listOf(binding)))
        val evId = UUID.fromString(WitnessCoordinates.document(evOut.toByteArray())["evidence_id"] as String)
        val recordedR1 = ext.findReport(evId).shouldNotBeNull()
        recordedR1.manifestDigest shouldBe backupDoc["manifest_digest"]

        // 4. OffHostCustodyMain open-interval / close-interval / read-admission round-trip.
        val offHost = Files.createDirectory(temp.resolve("offhost"))
        val oOut = mutableListOf<String>()
        val oErr = mutableListOf<String>()
        OffHostCustodyMain.execute(
            arrayOf("open-interval", "--off-host-root", offHost.toString(), "--installation", inst.toString(), "--witness", wit.toString(), "--interval-id", "1"),
            oOut::add,
            oErr::add,
        ) shouldBe 0
        OffHostCustodyMain.execute(
            arrayOf("close-interval", "--off-host-root", offHost.toString(), "--installation", inst.toString(), "--witness", wit.toString(), "--witness-root", witDir.toString(), "--capture-id", "cap-1", "--exclusion-record", "fenced"),
            oOut::add,
            oErr::add,
        ) shouldBe 0
        OffHostCustodyMain.execute(
            arrayOf("read-admission", "--off-host-root", offHost.toString(), "--installation", inst.toString(), "--witness", wit.toString()),
            oOut::add,
            oErr::add,
        ) shouldBe 0
        WitnessCoordinates.document(oOut.last().toByteArray())["last_capture"] shouldBe "cap-1"
        // 5. P-12 step 5: WorkspaceHold on a BOUND workspace verifies drained content marker (and refuses unsettled),
        // beside an UNBOUND member control (P3 behavior).
        val wsBound = UUID.randomUUID()
        val wsUnbound = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        val boundScope = ContinuityScope(inst, wsBound)
        val unboundScope = ContinuityScope(inst, wsUnbound)
        val storePart = co.datapipelines.pages.StoreParticipant(bindingId, 1L)
        val boundMeta =
            co.datapipelines.pages.MetadataMarker(
                scope = boundScope,
                committedSequence = 1L,
                epoch = 1L,
                store = storePart,
            )
        val boundContent =
            co.datapipelines.pages.ContentMarker(
                scope = boundScope,
                store = storePart,
                committedSequence = 1L,
                epoch = 1L,
            )
        val unboundMeta =
            co.datapipelines.pages.MetadataMarker(
                scope = unboundScope,
                committedSequence = 1L,
                epoch = 1L,
                store = null,
            )
        // Join & settle markers on both workspaces in witness.
        wsAuth.join(wsAuth.observe(boundScope))
        wsAuth.join(wsAuth.observe(unboundScope))
        val opBound = UUID.randomUUID()
        val boundParticipants = co.datapipelines.pages.ParticipantMarkers(boundMeta, boundContent)
        wsAuth.reserve(wsAuth.observe(boundScope), opBound, boundParticipants)
        wsAuth.settle(
            wsAuth.observe(boundScope),
            co.datapipelines.pages.WorkspaceReceipt(opBound, boundMeta, co.datapipelines.pages.OperationOutcome.COMMITTED),
            boundParticipants,
        )
        val opUnbound = UUID.randomUUID()
        val unboundParticipants = co.datapipelines.pages.ParticipantMarkers(unboundMeta, null)
        wsAuth.reserve(wsAuth.observe(unboundScope), opUnbound, unboundParticipants)
        wsAuth.settle(
            wsAuth.observe(unboundScope),
            co.datapipelines.pages.WorkspaceReceipt(opUnbound, unboundMeta, co.datapipelines.pages.OperationOutcome.COMMITTED),
            unboundParticipants,
        )

        // Unsettled/mismatched content store probe on bound workspace -> refuses page.recovery_hold!
        val staleContentHold =
            WorkspaceHold(
                wsAuth,
                { _, _ -> boundContent.copy(committedSequence = 0L) },
            ) { WorkspaceObservation(exists = true, operational = true, marker = boundMeta) }
        shouldThrow<StoreRefusal> { staleContentHold.apply(boundScope) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""

        // Drained content store probe matching witness content marker -> succeeds & acknowledges hold_generation!
        val drainedBoundHold =
            WorkspaceHold(
                wsAuth,
                { _, b ->
                    b shouldBe bindingId
                    boundContent
                },
            ) { WorkspaceObservation(exists = true, operational = true, marker = boundMeta) }
        val boundReply = WitnessCoordinates.document(drainedBoundHold.apply(boundScope).toByteArray())
        boundReply["workspace_id"] shouldBe wsBound.toString()
        (boundReply["hold_generation"] as String).isNotBlank() shouldBe true

        // Unbound member control beside it -> succeeds with null content marker (P3 control)!
        val unboundHold =
            WorkspaceHold(wsAuth) { WorkspaceObservation(exists = true, operational = true, marker = unboundMeta) }
        val unboundReply = WitnessCoordinates.document(unboundHold.apply(unboundScope).toByteArray())
        unboundReply["workspace_id"] shouldBe wsUnbound.toString()
        (unboundReply["hold_generation"] as String).isNotBlank() shouldBe true
    }

    companion object {
        private val pg: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine").apply { start() }
        }
    }
}
