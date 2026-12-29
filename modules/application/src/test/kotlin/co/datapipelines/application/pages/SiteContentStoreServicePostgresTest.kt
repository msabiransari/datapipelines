package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/**
 * End-to-end PostgreSQL verification of `SiteContentStoreService` (B 519/531: first attach, sibling attach,
 * rotation, detach blockers, last-detach retirement, bound session settlement, bound `PagesRecoverySweep`),
 * and Section H.2.2 drain-first compatibility boundaries (`d1`, `d2`, `d4`, `d5`, `d6`).
 */
class SiteContentStoreServicePostgresTest {
    @TempDir
    lateinit var tempDir: Path

    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()
    private var rig: EnrolledPeerRig? = null

    @AfterEach
    fun cleanup() {
        rig?.drop()
        val admin = SharedPostgres.ownerJdbc
        createdSchemas.asReversed().forEach { runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$it" CASCADE""") } }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
        createdSchemas.clear()
        createdRoles.clear()
    }

    @Test
    fun `B519 B531 attach two sites, session write, detach blockers, sibling detach, last detach, and bound sweep recovery`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val peerA = env.Peer("a").also { it.start() }
        val peerB = env.Peer("b").also { it.start() }

        // Create two disabled sites in the enrolled workspace.
        val designWriter =
            DesignWriter(
                MetadataWriterGuard.NONE,
                env.transactions,
                env.jdbc,
                DesignFleetFence(env.jdbc, 4),
                DesignCompatibility(env.fleet, peerA.continuity(), env.authority),
            )
        val siteCommands = SiteCommands(designWriter)
        val site1 = siteCommands.createDisabled(env.workspace, "site-one")
        val site2 = siteCommands.createDisabled(env.workspace, "site-two")

        // Provision a real content store on SharedPostgres and reserve it in the custody registry.
        val store = provisionContentStore(env.identity.installation, env.workspace, "b519")
        val nextPin =
            env.custodian.update(env.published) { current ->
                EnrollmentRecord(
                    current.generation + 1,
                    current.installation,
                    current.phase,
                    current.mixedRouting,
                    current.witness,
                    current.bindings + (store.tuple to SettlementPackage.ORDINARY),
                    current.history,
                )
            }
        env.published = nextPin
        peerA.mount(Files.readAllBytes(env.operator), nextPin)
        peerB.mount(Files.readAllBytes(env.operator), nextPin)

        val mountDir = Files.createDirectory(tempDir.resolve("runtime-store-secrets")).toRealPath()
        writeSecret(mountDir, "r1", store.reader)
        writeSecret(mountDir, "w1", store.writer)
        val creds = ContentStoreCredentialAdapter(testEncryptor(), mountDir)
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 1000)

        pools.use {
            val startup =
                EnrolledStartup(
                    env.identity.installation,
                    co.datapipelines.pages.witness.WitnessTarget(env.location, null),
                    peerA.registry,
                )
            val continuity = startup.continuity(env.fleet, env.jdbc, pools.asMarkerProbe())
            val service =
                SiteContentStoreService(
                    continuity,
                    env.authority,
                    env.transactions,
                    env.jdbc,
                    creds,
                    pools,
                    startup::verifiedRegistry,
                )

            // 1. First attach advances pristine (0,0) content marker to reserved sequence.
            val req1 =
                ContentStoreAttachRequest(
                    env.workspace,
                    site1.id,
                    site1.revision,
                    store.tuple.bindingId,
                    store.tuple.target.server.host,
                    store.tuple.target.server.port,
                    store.tuple.target.server.database,
                    store.tuple.target.server.schema,
                    "r1",
                    "w1",
                )
            val rev1 = service.attach(req1, env.fleet)
            rev1 shouldBe 2L
            pools.reservedCapacity() shouldBe 6

            val attachedPrefix = env.prefix()
            attachedPrefix.state shouldBe WorkspacePrefix.State.READY
            attachedPrefix.markers?.content?.committedSequence shouldBe attachedPrefix.markers?.metadata?.committedSequence
            attachedPrefix.markers?.content?.epoch shouldBe 1L

            // 2. Sibling attach verifies current markers and adds 0 pool capacity.
            val rev2 = service.attach(req1.copy(siteId = site2.id, expectedRevision = site2.revision), env.fleet)
            rev2 shouldBe 2L
            pools.reservedCapacity() shouldBe 6

            // 3. Ordinary session write commits receipt and advances both markers.
            val recordId = UUID.randomUUID()
            val opId = UUID.randomUUID()
            val sessionReceipt =
                service.writeSession(env.workspace, opId, auditActor = "author-1") { db ->
                    insertRecord(db, store.tuple.target.server.schema, recordId, site1.id)
                    recordId to 1L
                }
            sessionReceipt.outcome shouldBe OperationOutcome.COMMITTED
            sessionReceipt.recordId shouldBe recordId
            pools.withConnection(store.tuple.bindingId, StoreRole.READER) { db ->
                ContentStoreJournal(db, store.tuple.target.server.schema).observeMarker(
                    ContinuityScope(env.identity.installation, env.workspace),
                    StoreParticipant(store.tuple.bindingId, 1L),
                )?.committedSequence shouldBe env.prefix().markers?.metadata?.committedSequence
            }

            // 4. Detach of site1 refused while site1 retains records.
            shouldThrow<DatapipelinesException> {
                service.detach(env.workspace, site1.id, rev1)
            }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

            // 5. Detach of empty sibling site2 succeeds and preserves site1 & pools.
            val detach2Rev = service.detach(env.workspace, site2.id, rev2)
            detach2Rev shouldBe 3L
            pools.isAttached(store.tuple.bindingId) shouldBe true
            pools.reservedCapacity() shouldBe 6

            // 6. Bound PagesRecoverySweep settles an interrupted bound reservation (d6).
            val beforePending = env.prefix()
            val prevMarkers = checkNotNull(beforePending.markers)
            val prevMeta = prevMarkers.metadata
            val prevContent = checkNotNull(prevMarkers.content)
            val abandonedOp = UUID.randomUUID()
            val abandonedTarget =
                ParticipantMarkers(
                    prevMeta.copy(committedSequence = prevMeta.committedSequence + 1, epoch = prevMeta.epoch + 1),
                    prevContent.copy(committedSequence = prevContent.committedSequence + 1, epoch = prevContent.epoch + 1),
                )
            env.authority.reserve(beforePending, abandonedOp, abandonedTarget)
            val sweepCompat = DesignCompatibility(env.fleet, continuity, env.authority, contentStores = service)
            var clock = 0L
            val sweep =
                PagesRecoverySweep(
                    sweepCompat,
                    env.transactions,
                    env.jdbc,
                    Duration.ofSeconds(30),
                    clock = { clock },
                    boundRecovery = { res -> service.recoverBound(res) },
                )
            sweep.tick().awaiting shouldBe 1
            clock += Duration.ofSeconds(35).toNanos()
            val recovered = sweep.tick()
            recovered.recovered shouldBe 1
            env.prefix().state shouldBe WorkspacePrefix.State.READY
            // Second peer reads back the cancellation tombstone in content_operations by original operation ID.
            val tombstone =
                pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
                    ContentStoreJournal(db, store.tuple.target.server.schema).readOperation(abandonedOp)
                }
            tombstone?.outcome shouldBe OperationOutcome.CANCELLED
            tombstone?.recordId shouldBe null
            tombstone?.resultRevision shouldBe null

            // 7. Remove site1's retained record -> last detach settles store=null, retires site_content_stores, disposes pools.
            SharedPostgres.ownerJdbc.execute("""TRUNCATE "${store.tuple.target.server.schema}".content_records CASCADE""")
            val detach1Rev = service.detach(env.workspace, site1.id, rev1)
            detach1Rev shouldBe 3L
            pools.isAttached(store.tuple.bindingId) shouldBe false
            pools.reservedCapacity() shouldBe 0
            env.prefix().markers?.metadata?.store shouldBe null
            env.jdbc.queryForObject(
                "SELECT retired_at IS NOT NULL FROM site_content_stores WHERE workspace_id = ?",
                Boolean::class.java,
                env.workspace,
            ) shouldBe true
        }
    }

    @Test
    fun `d1 d2 d4 d5 drain-first design-narrow survivor vs journal-1 peer, narrow reboot global scan, and L1 held reconcile`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val wsA = env.workspace
        val wsB = env.workspace("ws-b")
        val peerWide = env.Peer("wide").also { it.start() }

        // Write cutover for Directory witness so level-2 pin & custody-v1 are active.
        val dirExt = DirectoryCustodyExtension(env.location.path, env.identity)
        dirExt.writeCutoverOnce(env.authority.observe(ContinuityScope(env.identity.installation, wsA)).deployment)

        // Compatible format-1 page in wsA first (compatible-first control for d2).
        val wideWriter =
            DesignWriter(
                MetadataWriterGuard.NONE,
                env.transactions,
                env.jdbc,
                DesignFleetFence(env.jdbc, 4),
                DesignCompatibility(env.fleet, peerWide.continuity(), env.authority),
            )
        val wideCommands =
            DesignCommands(
                wideWriter,
                DesignCompilation(
                    Pages.compiler(),
                    mockk(relaxed = true),
                    ClosedDesignReader(),
                    co.datapipelines.pages.DesignLimits(),
                    co.datapipelines.pages.PagesPresentations.productionDefault(null),
                ),
                DesignCompatibility(env.fleet, peerWide.continuity(), env.authority),
                authoring = true,
                selection = co.datapipelines.pages.RefusingProtectedSelectionPort(),
            )
        val staticPageBody =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent().toByteArray(Charsets.UTF_8)
        wideCommands.save(DesignEdit(DesignAddress(wsA, DesignKind.PAGE, UUID.randomUUID()), UUID.randomUUID(), null), staticPageBody)

        // Build fleets: page-narrow ([1,1], witness-journal=[1,2]) and journal-1 ([1,2], witness-journal=[1,1]).
        val pageNarrow =
            decodeFleet(
                env.fleet.catalogIds,
                env.fleet.schemas + ("page" to 1..1),
                env.fleet.writers + ("page" to 1..1),
            )
        val journal1Fleet =
            decodeFleet(
                env.fleet.catalogIds,
                env.fleet.schemas + ("witness-journal" to 1..1),
                env.fleet.writers,
            )
        val catalogNarrow =
            decodeFleet(
                env.fleet.catalogIds - "single-column@1",
                env.fleet.schemas,
                env.fleet.writers,
            )

        // d1: append a level-2 registered-migration-pin for wsB; design-narrow (witness-journal=[1,2]) survivor still
        // reads & settles format-1 edits in wsA, while witness-journal=[1,1] peer refuses wsA read & write (0 reservations).
        val headBeforePin = env.authority.observe(ContinuityScope(env.identity.installation, wsA)).deployment
        val pinEntry =
            RegisteredMigrationPin(
                installationId = env.identity.installation,
                workspaceId = wsB,
                bindingId = UUID.randomUUID(),
                bindingGeneration = 1L,
                operationId = UUID.randomUUID(),
                installedAt = "2026-12-28T12:00:00Z",
                writerContractVersion = 1,
                dedicatedLogin = "dp_settlement_runtime_b",
            )
        dirExt.appendRegisteredMigrationPin(headBeforePin, pinEntry)

        val startupA = EnrolledStartup(env.identity.installation, co.datapipelines.pages.witness.WitnessTarget(env.location, null), peerWide.registry)
        val pageNarrowCont = startupA.continuity(pageNarrow, env.jdbc)
        val catalogNarrowCont = startupA.continuity(catalogNarrow, env.jdbc)
        val journal1Cont = startupA.continuity(journal1Fleet, env.jdbc)

        // Page-narrow & catalog-narrow with witness-journal=[1,2] still read wsA after wsB's level-2 pin.
        DesignBrowser(env.jdbc, true, pageNarrowCont).count(wsA) shouldBe 1
        DesignBrowser(env.jdbc, true, catalogNarrowCont).count(wsA) shouldBe 1
        // Journal-1 peer refuses wsA read after level-2 pin!
        shouldThrow<DatapipelinesException> {
            DesignBrowser(env.jdbc, true, journal1Cont).count(wsA)
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

        // d2: narrow reboot global scan refuses when retained table has an incompatible format-2/catalog row after a compatible row.
        val stagedReal = PromotionStagedVersionRepository(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(env.jdbc))
        // Compatible-first wsA uses single-column@1; catalogNarrow reboot fails verifyRetained globally!
        shouldThrow<IllegalStateException> {
            DesignCompatibility(catalogNarrow).verifyRetained(env.jdbc, stagedReal)
        }
        // Wide fleet passes verifyRetained.
        DesignCompatibility(env.fleet).verifyRetained(env.jdbc, stagedReal)

        // d4: settled HELD workspace -> ready pin returns 409 page.recovery_hold while SiteReconciliation (L1 + observe + C10) releases once.
        val siteWriter =
            DesignWriter(
                MetadataWriterGuard.NONE,
                env.transactions,
                env.jdbc,
                DesignFleetFence(env.jdbc, 4),
                DesignCompatibility(env.fleet, peerWide.continuity(), env.authority),
            )
        val siteA = SiteCommands(siteWriter).createDisabled(wsA, "held-site")
        val heldPrefix = env.authority.close(env.authority.observe(ContinuityScope(env.identity.installation, wsA)))
        val wideCont = startupA.continuity(env.fleet, env.jdbc)
        shouldThrow<DatapipelinesException> {
            wideCont.pin(wsA)
        }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD

        val evidenceId = UUID.randomUUID()
        val digest = "c".repeat(64)
        dirExt.recordReport(
            RecordReportRequest(
                expectedHead = heldPrefix.deployment,
                evidenceId = evidenceId,
                workspaceId = wsA,
                holdGeneration = checkNotNull(heldPrefix.holdGeneration),
                holdPosition = checkNotNull(heldPrefix.position),
                markers = checkNotNull(heldPrefix.markers),
                participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
                manifestDigest = digest,
            ),
        )
        val reconPort = dirExt
        val evidence = WitnessRecoveryEvidenceAdapter(reconPort)
        val reconcile =
            SiteReconciliation(
                wideCont,
                env.authority,
                env.transactions,
                env.jdbc,
                ReconcileAuthority { ReconcileAuthority.Decision.ADMINISTRATOR },
                evidence,
                reconPort,
            )
        val result = reconcile.reconcile(siteA.id, siteA.revision, evidenceId)
        result.siteId shouldBe siteA.id
        env.prefix(wsA).state shouldBe WorkspacePrefix.State.READY

        // d5(2): unsupported ENROLL seed (schema_floors page=2) refused on page-narrow fleet with 0 higher rows/pins.
        val seedRoot = Files.createTempDirectory("d5-seed-").toRealPath()
        val seedDir = Files.createDirectories(seedRoot.resolve("wit"))
        val seedReg = seedRoot.resolve("d5-reg.json")
        val seedInst = UUID.randomUUID()
        val seedWit = UUID.randomUUID()
        val seedIdentity = co.datapipelines.pages.witness.WitnessIdentity(seedInst, seedWit)
        val seedLoc = co.datapipelines.pages.witness.WitnessLocation.Directory(seedDir)
        Files.createFile(seedDir.resolve("writer.lock"))
        val seedDw = co.datapipelines.pages.witness.DirectoryWitness(seedDir, seedIdentity)
        val enrollingRec =
            co.datapipelines.pages.witness.EnrollmentRecord(
                1L,
                seedInst,
                co.datapipelines.pages.witness.EnrollmentPhase.ENROLLING,
                false,
                seedLoc,
                emptyMap(),
                emptyList(),
            )
        val custodian = co.datapipelines.pages.witness.RegistryCustodian(seedReg)
        val enrollingPin = custodian.first(enrollingRec)
        val activeRec =
            co.datapipelines.pages.witness.EnrollmentRecord(
                2L,
                seedInst,
                co.datapipelines.pages.witness.EnrollmentPhase.ACTIVE,
                false,
                seedLoc,
                emptyMap(),
                emptyList(),
            )
        val seedPin = custodian.update(enrollingPin) { activeRec }
        val attemptId = UUID.randomUUID().toString()
        val seedDoc =
            mapOf(
                "format" to 1L,
                "installation_id" to seedInst.toString(),
                "attempt_id" to attemptId,
                "predecessor_digest" to null,
                "required_ids" to listOf(env.fleet.catalogIds.first { it !in catalogNarrow.catalogIds }),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        val enrollPayload =
            WitnessCoordinates.encode(
                mapOf(
                    "format" to 1L,
                    "installation_id" to seedInst.toString(),
                    "witness_id" to seedWit.toString(),
                    "attempt_id" to attemptId,
                    "predecessor_sequence" to null,
                    "predecessor_fence" to null,
                    "predecessor_digest" to null,
                    "epoch" to 1L,
                    "admission_generation" to 1L,
                    "before_generation" to enrollingPin.generation,
                    "before_digest" to enrollingPin.digest,
                    "after_generation" to seedPin.generation,
                    "after_digest" to seedPin.digest,
                    "seed" to seedDoc,
                ),
            )
        seedDw.provision(1L, enrollPayload)
        val seedAdmission =
            co.datapipelines.pages.witness.ServingAdmission(
                seedReg,
                seedPin,
                seedIdentity,
                seedLoc,
                1L,
                1L,
                seedDw::replay,
            )
        try {
            shouldThrow<IllegalStateException> { seedAdmission.verify(catalogNarrow) { _, _ -> } }
            seedAdmission.verify(env.fleet) { _, _ -> }
        } finally {
            seedRoot.toFile().deleteRecursively()
        }
    }

    private fun decodeFleet(
        catalogIds: Set<String>,
        schemas: Map<String, IntRange>,
        writers: Map<String, IntRange>,
    ): PagesCapabilities {
        val doc =
            mapOf(
                "catalogIds" to catalogIds.sorted(),
                "schemas" to schemas.mapValues { (_, r) -> listOf(r.first.toLong(), r.last.toLong()) },
                "writers" to writers.mapValues { (_, r) -> listOf(r.first.toLong(), r.last.toLong()) },
            )
        return PagesCapabilities.decode(WitnessCoordinates.encode(doc))
    }

    private fun testEncryptor(): CredentialEncryptor {
        val keyBytes = ByteArray(32) { (it + 19).toByte() }
        return CredentialEncryptor(
            object : KeyProvider {
                override val name: String = "test"
                private val key = DataKey(1, keyBytes)

                override fun current(): DataKey = key

                override fun byVersion(version: Int): DataKey? = if (version == 1) key else null
            },
        )
    }

    private fun writeSecret(
        dir: Path,
        name: String,
        login: StoreLogin,
    ) {
        login.useSecret { u, p ->
            Files.write(dir.resolve(name), WitnessCoordinates.encode(mapOf("username" to u, "password" to p)))
        }
    }

    private fun insertRecord(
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
                VALUES (?, ?, 'faq', 1, 1, false, now(), 'author-1', now(), 'author-1')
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
                VALUES (?, 1, ?, 1, 'entry-one', '{}'::jsonb, 'author-1', now())
                """.trimIndent(),
            ).use { st ->
                st.setObject(1, recordId)
                st.setObject(2, UUID.randomUUID())
                st.executeUpdate()
            }
    }

    private data class StoreFixture(
        val tuple: BindingTuple,
        val reader: StoreLogin,
        val writer: StoreLogin,
    )

    private fun provisionContentStore(
        installation: UUID,
        workspaceId: UUID,
        tag: String,
    ): StoreFixture {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val migPass = "mig_$suffix"
        val rdrPass = "rdr_$suffix"
        val wtrPass = "wtr_$suffix"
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
        val sysId = checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val server = WitnessLocation.Postgres(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort, dbName, schema)
        return StoreFixture(
            BindingTuple(installation, workspaceId, bindingId, PhysicalTarget(server, sysId)),
            StoreLogin(reader, rdrPass.toCharArray()),
            StoreLogin(writer, wtrPass.toCharArray()),
        )
    }
}
