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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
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
 * - PermitCoordinator & PermitSocketServer (`d6`: exact fit `14/3` vs `13/3` & `14/2`, CLI cap, streamed base, receiver restart + drain)
 * - A1 `migrate` (virgin & registered), `d3` preflight (`witness-journal=[1,1]` -> `page.incompatible`, missing -> `page.unavailable`,
 *   `[1,2]` -> F02 + level-2 pin), `OffHostCustodyMain`, and Test 6(a) virgin stray-file control.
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
                            objects = listOf(ManifestObjectRef("backups/m.snap", null, "b".repeat(64))),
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
                archive.reservePublication(
                    inst,
                    ws,
                    "/dest/cont2.jws",
                    manifestObj.sha256,
                    UUID.randomUUID(),
                    "c".repeat(64),
                    1L,
                    2L,
                    deadline,
                )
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
        verifyReceiverRestartOverSocket(coord, sysId)
    }

    private fun verifyReceiverRestartOverSocket(
        coord: PermitCoordinator,
        sysId: String,
    ) {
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
                requestSocketGrant(sock, sysId, start1)["status"] shouldBe "ok"
                coord.read(sysId).activeGrants.count { it.kind == PermitKind.RECEIVER } shouldBe 1

                val start2 = UUID.randomUUID()
                requestSocketGrant(sock, sysId, start2)["status"] shouldBe "refused"

                runningCid = "cid-2"
                terminatedCid = "cid-1"
                requestSocketGrant(sock, sysId, start2)["status"] shouldBe "refused"

                drained = true
                requestSocketGrant(sock, sysId, start2)["status"] shouldBe "ok"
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

    private fun requestSocketGrant(
        sock: Path,
        sysId: String,
        startUuid: UUID,
    ): Map<String, Any?> =
        PermitSocketServer.requestGrant(
            sock,
            mapOf("system_identifier" to sysId, "start_uuid" to startUuid.toString()),
            Duration.ofSeconds(5),
        )

    @org.junit.jupiter.api.Test
    fun `A3 an ordinary witnessed write after proof prevents base and continuation publication`(
        @TempDir root: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, root).use {
            RecoveryScenarios(it).captureRace()
        }
    }

    @org.junit.jupiter.api.Test
    fun `A3 shared source replays the original base through a streamed attachment`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp, shared = true).use {
            RecoveryScenarios(it).boundHistory()
        }
    }

    @org.junit.jupiter.api.Test
    fun `A3 a participant that joined and left in one interval must supply its base`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use {
            RecoveryScenarios(it).transientHistory()
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource("DIRECTORY,DIRECTORY", "DIRECTORY,OBJECT", "POSTGRES,DIRECTORY", "POSTGRES,OBJECT")
    fun `A3 a bound history is captured, restored from its archive and only then evidenced`(
        backend: MatrixWitnessBackend,
        archive: RecoveryArchive,
        @TempDir temp: Path,
    ) {
        RecoveryRig(backend, archive, temp).use { RecoveryScenarios(it).boundHistory() }
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource("DIRECTORY,OBJECT", "POSTGRES,DIRECTORY")
    fun `A3 a detached binding is evidenced by its signed receipts alone`(
        backend: MatrixWitnessBackend,
        archive: RecoveryArchive,
        @TempDir temp: Path,
    ) {
        RecoveryRig(backend, archive, temp).use { RecoveryScenarios(it).detachedHistory() }
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource("DIRECTORY,DIRECTORY", "POSTGRES,OBJECT")
    fun `A3 a workspace without a content store is evidenced from its metadata`(
        backend: MatrixWitnessBackend,
        archive: RecoveryArchive,
        @TempDir temp: Path,
    ) {
        RecoveryRig(backend, archive, temp).use { RecoveryScenarios(it).metadataOnlyHistory() }
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource("DIRECTORY,DIRECTORY", "POSTGRES,OBJECT")
    fun `A3 the custodian holds an active slot and keeps every segment until its readback matched`(
        backend: MatrixWitnessBackend,
        archive: RecoveryArchive,
        @TempDir temp: Path,
    ) {
        RecoveryRig(backend, archive, temp).use { CustodyScenarios(it).continuousCustody() }
    }

    @ParameterizedTest
    @EnumSource(MatrixWitnessBackend::class)
    fun `A2 a third CLI command refuses before any contact and is admitted after one release`(
        backend: MatrixWitnessBackend,
        @TempDir temp: Path,
    ) {
        RecoveryRig(backend, RecoveryArchive.DIRECTORY, temp).use { AllowanceScenarios(it).exhaustedAllowance() }
    }

    @Test
    fun `A2 uncertain observer reply returns the committed charge`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).uncertainReply() }
    }

    @Test
    fun `A2 partial backup reservation rolls back before reporting busy`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).rollback() }
    }

    @Test
    fun `A2 SIGTERM joins an in-flight observer before process exit`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).terminate() }
    }

    @Test
    fun `A2 receiver restart proves orphan sessions drained even at full allowance`(
        @TempDir temp: Path,
    ) {
        RecoveryRig(MatrixWitnessBackend.DIRECTORY, RecoveryArchive.DIRECTORY, temp).use { ObserverScenarios(it).restart() }
    }

    @Test
    fun `A1 virgin and registered migrate with d3 preflight, OffHostCustody, and Test 6(a)`(
        @TempDir temp: Path,
    ) {
        val inst = UUID.randomUUID()
        val wit = UUID.randomUUID()
        val ws = UUID.randomUUID()
        val binding = UUID.randomUUID()

        verifyVirginStrayFileControl(temp, inst, wit)
        val env = setupOperatorFixture(temp, inst, wit)

        // 1. Virgin migrate + 2. Registered migrate with d3 preflight & F02 + level-2 pin.
        verifyVirginAndRegisteredMigrate(temp, env, ws, binding)
        // 3. OffHostCustodyMain open-interval / close-interval / read-admission round-trip.
        verifyOffHostCustodyRoundTrip(temp, env.witDir, inst, wit)
        // 4. P-12 step 5: WorkspaceHold on BOUND workspace vs UNBOUND P3 control.
        verifyBoundAndUnboundWorkspaceHold(env.dw, inst)
    }

    private data class OperatorFixture(
        val inst: UUID,
        val wit: UUID,
        val witDir: Path,
        val dw: DirectoryWitness,
        val ext: DirectoryCustodyExtension,
        val registry: Path,
        val peer1: Path,
        val initRec: EnrollmentRecord,
        val opAuthFields: Map<String, Any>,
        val profile: StoreProfile,
        val mounts: MountedCredentials,
        val authority: EnrollmentAuthority,
        val backend: DeploymentWitness,
        val reader: String,
        val writer: String,
        val migrator: String,
        val pass: String,
        val permits: Map<String, String>,
    )

    private fun verifyVirginStrayFileControl(
        temp: Path,
        inst: UUID,
        wit: UUID,
    ) {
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
    }

    private fun setupOperatorFixture(
        temp: Path,
        inst: UUID,
        wit: UUID,
    ): OperatorFixture {
        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(6)
        val schema = "cs_$suffix"
        val migrator = "dp_cm_$suffix"
        val reader = "dp_cr_$suffix"
        val writer = "dp_cw_$suffix"
        val pass = "pw_$suffix"
        createPgRolesForTarget(migrator, reader, writer, pass)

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

        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val secrets = Files.createDirectory(temp.resolve("secrets"))
        val opAuthFields = buildOpAuthFields(inst, wit, witDir, pin2, peer1, registry)
        writeFixtureSecrets(secrets, reader, writer, migrator, pass, kp.private.encoded, opAuthFields)

        val archiveDir = Files.createDirectory(temp.resolve("archive"))
        val profile = buildFixtureProfile(inst, registry, witDir, schema, reader, writer, archiveDir, kp.public.encoded)
        val mounts = MountedCredentials(secrets)
        val authority = EnrollmentAuthority.verified(mounts.operator("op"), profile)
        val backend = DeploymentWitness.connect(profile, authority.pins, mounts)
        return OperatorFixture(
            inst,
            wit,
            witDir,
            dw,
            ext,
            registry,
            peer1,
            initRec,
            opAuthFields,
            profile,
            mounts,
            authority,
            backend,
            reader,
            writer,
            migrator,
            pass,
            provisionPermits(temp.resolve("permits")),
        )
    }

    private var broker: PermitSocketServer? = null

    @org.junit.jupiter.api.AfterEach
    fun closeHelper() {
        broker?.close()
    }

    private fun provisionPermits(control: Path): Map<String, String> {
        val source = DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { it.single(SYSTEM_IDENTIFIER) }
        val aliases = listOf(SourceAlias.of(pg.host, pg.firstMappedPort))
        val coordinator = PermitCoordinator(DirectoryPermitControlStore(control))
        coordinator.provision(SourceReservation(source, 1L, 14, 3, 8, 2, allowedAliases = aliases))
        val command = CommandBroker(coordinator, DrainProbe(emptyMap()))
        val socket = control.resolveSibling("permit.sock")
        val server = PermitSocketServer(socket, System.getProperty("user.name")) { command.handle(it) }
        broker = server
        kotlin.concurrent.thread(isDaemon = true) {
            while (runCatching { server.serveOne() }.isSuccess) {
                // One authenticated exchange per connection.
            }
        }
        return mapOf("DP_PAGES_PERMIT_SOCKET" to socket.toString())
    }

    private fun createPgRolesForTarget(
        migrator: String,
        reader: String,
        writer: String,
        pass: String,
    ) {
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
    }

    @Suppress("LongParameterList")
    private fun buildOpAuthFields(
        inst: UUID,
        wit: UUID,
        witDir: Path,
        pin2: co.datapipelines.pages.witness.RegistryPin,
        peer1: Path,
        registry: Path,
    ): Map<String, Any> =
        mapOf(
            "format" to 1L,
            "history" to "enrolled",
            "witness_pin" to
                mapOf(
                    "installation_id" to inst.toString(),
                    "witness_id" to wit.toString(),
                    "witness_target" to mapOf("kind" to "directory", "path" to witDir.toString()),
                ),
            "epoch" to 1L,
            "admission" to 1L,
            "generation" to pin2.generation,
            "digest" to pin2.digest,
            "peers" to listOf(peer1.toString()),
            "enrollment_file" to registry.toString(),
            "fenced" to true,
        )

    @Suppress("LongParameterList")
    private fun writeFixtureSecrets(
        secrets: Path,
        reader: String,
        writer: String,
        migrator: String,
        pass: String,
        privateKey: ByteArray,
        opAuthFields: Map<String, Any>,
    ) {
        fun put(
            dir: String,
            name: String,
            bytes: ByteArray,
        ) {
            Files.write(Files.createDirectories(secrets.resolve(dir)).resolve(name), bytes)
        }
        put("reader", "r1", WitnessCoordinates.encode(mapOf("username" to reader, "password" to pass)))
        put("writer", "w1", WitnessCoordinates.encode(mapOf("username" to writer, "password" to pass)))
        put("migrator", "m1", WitnessCoordinates.encode(mapOf("username" to migrator, "password" to pass)))
        put("metadata", "meta", WitnessCoordinates.encode(mapOf("username" to pg.username, "password" to pg.password)))
        put("replication", "repl", WitnessCoordinates.encode(mapOf("username" to pg.username, "password" to pg.password)))
        put("signer", "s1", privateKey)
        put("operator", "op", WitnessCoordinates.encode(opAuthFields))
    }

    @Suppress("LongParameterList")
    private fun buildFixtureProfile(
        inst: UUID,
        registry: Path,
        witDir: Path,
        schema: String,
        reader: String,
        writer: String,
        archiveDir: Path,
        publicKey: ByteArray,
    ): StoreProfile =
        StoreProfile.decode(
            WitnessCoordinates.encode(
                mapOf(
                    "installation_id" to inst.toString(),
                    "enrollment_file" to registry.toString(),
                    "operator_secret_ref" to "op",
                    "witness_target" to mapOf("kind" to "directory", "path" to witDir.toString()),
                    "metadata_target" to
                        mapOf(
                            "host" to pg.host,
                            "port" to pg.firstMappedPort.toLong(),
                            "database" to pg.databaseName,
                            "schema" to "public",
                            "credential_ref" to "meta",
                            "replication_secret_ref" to "repl",
                        ),
                    "targets" to
                        mapOf(
                            "t1" to
                                mapOf(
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
                    "backup_verification_keys" to mapOf("k1" to Base64.getEncoder().encodeToString(publicKey)),
                ),
            ),
        )

    private fun verifyVirginAndRegisteredMigrate(
        temp: Path,
        env: OperatorFixture,
        ws: UUID,
        binding: UUID,
    ) {
        val logins =
            mapOf(
                "reader" to DatabaseLogin(env.reader, env.pass),
                "writer" to DatabaseLogin(env.writer, env.pass),
                "migrator" to DatabaseLogin(env.migrator, env.pass),
            )
        val virginOut =
            MigrateCommand(env.profile, env.authority, env.backend, env.permits, env.registry) {
                Files.write(env.peer1, Files.readAllBytes(env.registry))
                listOf(env.peer1)
            }.execute(StoreAction.Migrate(binding, "m1", ws, "t1"), env.initRec, logins)
        WitnessCoordinates.document(virginOut.toByteArray())["binding_id"] shouldBe binding.toString()

        val rec3 = RegistryCodec.decode(Files.readAllBytes(env.registry))
        val pin3 = RegistryReader.pin(rec3)
        val auth3 =
            EnrollmentAuthority.verified(env.opAuthFields + mapOf("generation" to pin3.generation, "digest" to pin3.digest), env.profile)

        val headBeforeD3 = env.dw.read().head
        shouldThrow<StoreRefusal> {
            MigrateCommand(env.profile, auth3, env.backend, env.permits, env.registry) { listOf(env.peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        }.envelope() shouldBe """{"code":"page.unavailable"}"""

        val buildJson =
            PagesCapabilities::class.java
                .getResourceAsStream(PagesCapabilities.RESOURCE)!!
                .readAllBytes()
                .decodeToString()
        val narrowJson = buildJson.replace(Regex("\"witness-journal\"\\s*:\\s*\\[1,\\s*2]"), "\"witness-journal\":[1,1]")
        require(narrowJson != buildJson)
        val narrowEnv = writeFleetEnv(temp.resolve("fleet-narrow.json"), narrowJson.toByteArray())
        shouldThrow<StoreRefusal> {
            MigrateCommand(env.profile, auth3, env.backend, env.permits + narrowEnv, env.registry) { listOf(env.peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        }.envelope() shouldBe """{"code":"page.incompatible"}"""
        env.dw.read().head shouldBe headBeforeD3

        val wideEnv = writeFleetEnv(temp.resolve("fleet-wide.json"), buildJson.toByteArray())
        val regOut =
            MigrateCommand(env.profile, auth3, env.backend, env.permits + wideEnv, env.registry) { listOf(env.peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        WitnessCoordinates.document(regOut.toByteArray())["pin_appended"] shouldBe true
        env.ext
            .lookupRegisteredMigrationPin(ws, binding, 1L)
            .shouldNotBeNull()
            .dedicatedLogin shouldBe env.writer

        val retryOut =
            MigrateCommand(env.profile, auth3, env.backend, env.permits + wideEnv, env.registry) { listOf(env.peer1) }
                .execute(StoreAction.Migrate(binding, "m1"), rec3, logins)
        WitnessCoordinates.document(retryOut.toByteArray())["pin_appended"] shouldBe false
    }

    private fun writeFleetEnv(
        path: Path,
        bytes: ByteArray,
    ): Map<String, String> {
        Files.write(path, bytes)
        return mapOf(
            "DP_PAGES_FLEET_CAPABILITIES_FILE" to path.toString(),
            "DP_PAGES_FLEET_CAPABILITIES_SHA256" to SignedManifest.sha256Hex(bytes),
        )
    }

    private fun verifyOffHostCustodyRoundTrip(
        temp: Path,
        witDir: Path,
        inst: UUID,
        wit: UUID,
    ) {
        val offHost = Files.createDirectory(temp.resolve("offhost"))
        val oOut = mutableListOf<String>()
        val oErr = mutableListOf<String>()
        val baseArgs = arrayOf("--off-host-root", offHost.toString(), "--installation", inst.toString(), "--witness", wit.toString())
        OffHostCustodyMain.execute(arrayOf("open-interval", *baseArgs, "--interval-id", "1"), oOut::add, oErr::add) shouldBe 0
        OffHostCustodyMain.execute(
            arrayOf(
                "close-interval",
                *baseArgs,
                "--witness-root",
                witDir.toString(),
                "--capture-id",
                "cap-1",
                "--exclusion-record",
                "fenced",
            ),
            oOut::add,
            oErr::add,
        ) shouldBe 0
        OffHostCustodyMain.execute(arrayOf("read-admission", *baseArgs), oOut::add, oErr::add) shouldBe 0
        WitnessCoordinates.document(oOut.last().toByteArray())["last_capture"] shouldBe "cap-1"
    }

    private fun verifyBoundAndUnboundWorkspaceHold(
        dw: DirectoryWitness,
        inst: UUID,
    ) {
        val wsAuth = WorkspaceAuthority(dw)
        val wsBound = UUID.randomUUID()
        val wsUnbound = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        val boundScope = ContinuityScope(inst, wsBound)
        val unboundScope = ContinuityScope(inst, wsUnbound)
        val storePart = co.datapipelines.pages.StoreParticipant(bindingId, 1L)
        val boundMeta = co.datapipelines.pages.MetadataMarker(boundScope, 1L, 1L, storePart)
        val boundContent = co.datapipelines.pages.ContentMarker(boundScope, storePart, 1L, 1L)
        val unboundMeta = co.datapipelines.pages.MetadataMarker(unboundScope, 1L, 1L, null)

        settleWorkspaceMarkers(wsAuth, boundScope, boundMeta, boundContent)
        settleWorkspaceMarkers(wsAuth, unboundScope, unboundMeta, null)

        val staleContentHold =
            WorkspaceHold(wsAuth, { _, _ -> boundContent.copy(committedSequence = 0L) }) {
                WorkspaceObservation(exists = true, operational = true, marker = boundMeta)
            }
        shouldThrow<StoreRefusal> { staleContentHold.apply(boundScope) }.envelope() shouldBe """{"code":"page.recovery_hold"}"""

        val drainedBoundHold =
            WorkspaceHold(wsAuth, { _, b ->
                b shouldBe bindingId
                boundContent
            }) { WorkspaceObservation(exists = true, operational = true, marker = boundMeta) }
        val boundReply = WitnessCoordinates.document(drainedBoundHold.apply(boundScope).toByteArray())
        boundReply["workspace_id"] shouldBe wsBound.toString()
        (boundReply["hold_generation"] as String).isNotBlank() shouldBe true

        val unboundHold = WorkspaceHold(wsAuth) { WorkspaceObservation(exists = true, operational = true, marker = unboundMeta) }
        val unboundReply = WitnessCoordinates.document(unboundHold.apply(unboundScope).toByteArray())
        unboundReply["workspace_id"] shouldBe wsUnbound.toString()
        (unboundReply["hold_generation"] as String).isNotBlank() shouldBe true
    }

    private fun settleWorkspaceMarkers(
        wsAuth: WorkspaceAuthority,
        scope: ContinuityScope,
        meta: co.datapipelines.pages.MetadataMarker,
        content: co.datapipelines.pages.ContentMarker?,
    ) {
        wsAuth.join(wsAuth.observe(scope))
        val op = UUID.randomUUID()
        val participants = co.datapipelines.pages.ParticipantMarkers(meta, content)
        wsAuth.reserve(wsAuth.observe(scope), op, participants)
        wsAuth.settle(
            wsAuth.observe(scope),
            co.datapipelines.pages.WorkspaceReceipt(op, meta, co.datapipelines.pages.OperationOutcome.COMMITTED),
            participants,
        )
    }

    companion object {
        private const val SYSTEM_IDENTIFIER = "SELECT system_identifier::text FROM pg_control_system()"
        private val pg: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine").apply { start() }
        }
    }
}
