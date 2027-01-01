package co.datapipelines.pages

import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.util.UUID

class PostgresDesignRepositoryIntegrationTest {
    private val actor = UUID.randomUUID()
    private val workspace = UUID.randomUUID()
    private val page = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
    private val directory by lazy { compile(PagesFixtures.DIRECTORY) }

    @Test
    fun `the serving inventory distinguishes a metadata marker from a restored site missing its anchor`() {
        transaction { db, _ ->
            val identity = ContinuityScope(UUID.randomUUID(), workspace)
            ServingParticipants.captured(db, identity.installationId).isEmpty() shouldBe true
            val site = UUID.randomUUID()
            db.createStatement().use { sql ->
                sql.execute("INSERT INTO sites VALUES ('$site', '$workspace', 'Directory', false, 1, '{}', '{}', NULL)")
            }
            ServingParticipants.captured(db, identity.installationId) shouldBe mapOf(workspace to null)
            ServingParticipants.captured(db, identity.installationId, UUID.randomUUID()).isEmpty() shouldBe true
            ServingParticipants.captured(db, identity.installationId, workspace) shouldBe mapOf(workspace to null)
            val journal = WorkspaceJournal(db)
            journal.initialize(identity)
            ServingParticipants.captured(db, identity.installationId, workspace) shouldBe mapOf(workspace to journal.observe(identity))
            ServingParticipants.captured(db, identity.installationId) shouldBe mapOf(workspace to journal.observe(identity))
            shouldThrow<IllegalStateException> { ServingParticipants.captured(db, UUID.randomUUID()) }
            OperationalInventory.requiresEnrollment(OperationalInventory.populated(db)) shouldBe true
        }
    }

    @Test
    fun `the enrolled-only metadata reader needs precisely the five private relations and no effective writes`() {
        val reader = "private_requirements"
        val accessible = listOf("pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version")
        val grants = accessible.joinToString { "public.$it" }
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { owner ->
            owner.createStatement().use { sql ->
                sql.execute("CREATE ROLE $reader LOGIN PASSWORD '${postgres.password}'")
                sql.execute("""GRANT CONNECT ON DATABASE "${postgres.databaseName}" TO $reader""")
                sql.execute("GRANT USAGE ON SCHEMA public TO $reader")
                sql.execute("GRANT SELECT ON $grants TO $reader")
                readerTransaction(reader) { db ->
                    EnrollmentReaderAccess.verify(db, reader)
                    shouldThrow<IllegalStateException> { EnrollmentReaderAccess.verify(db, postgres.username) }
                    accessible.forEach { table ->
                        db.createStatement().use { query -> query.executeQuery("SELECT * FROM $table LIMIT 0").close() }
                    }
                }
                proveSqlDenial(reader)
                proveReaderDrift(sql, reader, grants)
            }
        }
    }

    private fun proveReaderDrift(
        sql: Statement,
        reader: String,
        grants: String,
    ) {
        val changes =
            listOf(
                "SELECT ON public.site_operations",
                "UPDATE(name) ON public.pages",
                "CREATE ON SCHEMA public",
                "SELECT ON public.pages WITH GRANT OPTION",
            )
        changes.forEach { permission ->
            val grant = permission.removeSuffix(" WITH GRANT OPTION")
            sql.execute("GRANT $grant TO $reader${permission.removePrefix(grant)}")
            readerTransaction(reader) { db -> shouldThrow<IllegalStateException> { EnrollmentReaderAccess.verify(db, reader) } }
            sql.execute("REVOKE ${permission.removeSuffix(" WITH GRANT OPTION")} FROM $reader")
            sql.execute("GRANT SELECT ON $grants TO $reader")
            readerTransaction(reader) { db -> EnrollmentReaderAccess.verify(db, reader) }
        }
        sql.execute("REVOKE SELECT ON public.page_versions FROM $reader")
        readerTransaction(reader) { db -> shouldThrow<IllegalStateException> { EnrollmentReaderAccess.verify(db, reader) } }
        sql.execute("GRANT SELECT ON public.page_versions TO $reader")
        sql.execute("GRANT ${MetadataLogins.RUNTIME} TO $reader")
        readerTransaction(reader) { db -> shouldThrow<IllegalStateException> { EnrollmentReaderAccess.verify(db, reader) } }
        sql.execute("REVOKE ${MetadataLogins.RUNTIME} FROM $reader")
        sql.execute("ALTER DEFAULT PRIVILEGES FOR ROLE ${MetadataLogins.MIGRATOR} IN SCHEMA public GRANT SELECT ON TABLES TO $reader")
        readerTransaction(reader) { db -> shouldThrow<IllegalStateException> { EnrollmentReaderAccess.verify(db, reader) } }
        sql.execute("ALTER DEFAULT PRIVILEGES FOR ROLE ${MetadataLogins.MIGRATOR} IN SCHEMA public REVOKE SELECT ON TABLES FROM $reader")
        readerTransaction(reader) { db -> EnrollmentReaderAccess.verify(db, reader) }
    }

    private fun readerTransaction(
        login: String,
        body: (Connection) -> Unit,
    ) {
        DriverManager.getConnection(postgres.jdbcUrl, login, postgres.password).use { db ->
            db.isReadOnly = true
            db.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            db.autoCommit = false
            try {
                body(db)
            } finally {
                db.rollback()
            }
        }
    }

    private fun proveSqlDenial(login: String) {
        DriverManager.getConnection(postgres.jdbcUrl, login, postgres.password).use { db ->
            db.isReadOnly shouldBe false
            listOf("SELECT * FROM site_operations", "DELETE FROM pages WHERE false", "CREATE TEMP TABLE planted(id int)").forEach { query ->
                shouldThrow<SQLException> { db.createStatement().use { it.execute(query) } }.sqlState shouldBe "42501"
            }
            shouldThrow<IllegalStateException> { EnrollmentReaderAccess.verify(db, login) }
        }
    }

    @Test
    fun `static sizes publish once per deployment only for the still selected inputs`() {
        transaction { db, store ->
            val compiled = compile(PagesFixtures.staticPage())
            store.saveDraft(page, compiled, null, actor)
            val site = UUID.randomUUID()
            db.createStatement().use {
                it.executeUpdate("INSERT INTO sites VALUES ('$site', '$workspace', 'Staff', true, 1, '{}', '{}', NULL)")
                it.executeUpdate("INSERT INTO site_routes VALUES ('$workspace', '$site', '${page.id}', 1, '/people', '/people', true)")
            }
            val asset = RenderAssets(null, null, "/_pages/runtime/${"a".repeat(64)}.js")
            val current =
                StaticSelection(
                    site,
                    page.id,
                    1,
                    "https://example.invalid",
                    "/people",
                    compiled.design.digest,
                    emptySet(),
                    asset,
                    PagesPresentations.productionDefault(null),
                    checkNotNull(compiled.plan),
                )
            val deployment = MeasurementDeployment("build-a", 1_000_000) { "fixture" }
            val count = current.measure(Pages.renderer(), deployment) as MeasureResult.Fits
            val exact = deployment.copy(maxResponseBytes = count.length)
            val smaller = exact.copy(maxResponseBytes = count.length - 1)
            val sizes = StaticSizes(db)
            val key = current.key(exact)
            val overflow = current.key(smaller)
            val changed = exact.copy(fingerprint = PresentationFingerprint { "replacement" })
            val staged = current.key(changed)
            val locked = LockedSelection { _, _ -> current }
            sizes.lookup(listOf(key, overflow, staged)) shouldBe emptyMap()
            sizes.publish(key, changed, count, locked) shouldBe false
            sizes.publish(key, exact, count) { _, _ -> current.copy(route = "/other") } shouldBe false
            sizes.lookup(listOf(key, overflow, staged)) shouldBe emptyMap()
            val measured = current.measure(Pages.renderer(), exact)
            measured shouldBe count
            repeat(2) { sizes.publish(key, exact, measured, locked) shouldBe true }
            val tooLarge = current.measure(Pages.renderer(), smaller)
            tooLarge shouldBe MeasureResult.Overflow
            sizes.publish(overflow, smaller, tooLarge, locked) shouldBe true
            sizes.lookup(listOf(key, overflow, staged)) shouldBe mapOf(key to count, overflow to tooLarge)
            sizes.publish(staged, changed, count, locked) shouldBe true
            sizes.lookup(listOf(key, staged)) shouldBe mapOf(key to count, staged to count)
            db.createStatement().use {
                it.executeUpdate("DELETE FROM site_routes WHERE site_id = '$site'") shouldBe 1
                sizes.publish(staged, changed, count, locked) shouldBe false
                sizes.lookup(listOf(key, overflow, staged)) shouldBe emptyMap()
            }
        }
    }

    @Test
    fun `each operational relation independently requires enrollment even with private designs present`() {
        transaction { db, store ->
            val shape = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())
            store.saveDraft(shape, compile(PagesFixtures.STAFF_SUMMARY, shape.kind), null, actor)
            store.saveDraft(page, directory, null, actor)
            OperationalInventory.requireEmpty(db)
            val site = UUID.randomUUID()
            val assets = "encode(sha256('demo'::bytea), 'hex')"
            val fixtures =
                linkedMapOf(
                    "site_content_stores" to
                        "('$workspace', gen_random_uuid(), 'isolated', 'store', 1, 'a', 'b', 1, 0, NULL)",
                    "sites" to "('$site', '$workspace', 'Directory', false, 1, '{}', '{}', NULL)",
                    "site_origins" to "('$workspace', '$site', 'example.invalid')",
                    "site_routes" to "('$workspace', '$site', '${page.id}', 1, '/people', '/people', false)",
                    "site_editor_shapes" to "('$workspace', '$site', 'staff', '${shape.id}', 1)",
                    "site_static_sizes" to "('$site', '${page.id}', 1, repeat('a', 64), 52, false)",
                    "site_assets" to "('$site', $assets, 'text/css', 'demo', 4)",
                    "site_release_assets" to "('$site', $assets, '${page.id}', 1, NULL)",
                    "site_exposure_grants" to
                        "('$workspace', '$site', gen_random_uuid(), '[]', NULL, '${shape.id}', 1, " +
                        "'[]', NULL, '{}', 'anonymous', false, 1)",
                    "site_continuity" to "('$workspace', gen_random_uuid(), 1, 0, NULL, NULL)",
                    "site_operations" to "('$workspace', gen_random_uuid(), 1, 'CANCELLED', '{}', NULL)",
                )
            val present = mutableSetOf<String>()
            fixtures.forEach { (table, values) ->
                db.createStatement().use { it.executeUpdate("INSERT INTO $table VALUES $values") shouldBe 1 }
                present.add(table)
                OperationalInventory.populated(db) shouldBe present
                OperationalInventory.requiresEnrollment(setOf(table)) shouldBe true
                shouldThrow<IllegalStateException> { OperationalInventory.requireEmpty(db) }.message shouldBe
                    "Pages operational rows require enrolled admission."
            }
        }
    }

    /** #1431: stock admission counts the record of an interrupted first use, and the record reads itself as clean or not. */
    @Test
    fun `a recorded first use requires enrollment and is clean only while nothing else belongs to the workspace`() {
        transaction { db, _ ->
            val scope = ContinuityScope(UUID.randomUUID(), workspace)
            val operation = UUID.randomUUID()
            val journal = WorkspaceJournal(db)
            OperationalInventory.requireEmpty(db)
            journal.initializeFirstUse(scope, 3L, operation)
            OperationalInventory.populated(db) shouldBe setOf("site_continuity")
            shouldThrow<IllegalStateException> { OperationalInventory.requireEmpty(db) }.message shouldBe
                "Pages operational rows require enrolled admission."
            val record = MetadataMarker(scope, 0, 0, null, FirstUseIntent(3L, operation, clean = true))
            journal.observe(scope) shouldBe record
            ServingParticipants.captured(db, scope.installationId, workspace) shouldBe mapOf(workspace to record)
            val others =
                mapOf(
                    "sites" to "('${UUID.randomUUID()}', '$workspace', 'Directory', false, 1, '{}', '{}', NULL)",
                    "site_content_stores" to "('$workspace', gen_random_uuid(), 'isolated', 'store', 1, 'a', 'b', 1, 0, NULL)",
                    "site_operations" to "('$workspace', gen_random_uuid(), 1, 'CANCELLED', '{}', NULL)",
                )
            for ((table, values) in others) {
                val before = db.setSavepoint()
                db.createStatement().use { it.executeUpdate("INSERT INTO $table VALUES $values") shouldBe 1 }
                val dirty = record.copy(firstUse = FirstUseIntent(3L, operation, clean = false))
                journal.observe(scope) shouldBe dirty
                ServingParticipants.captured(db, scope.installationId, workspace) shouldBe mapOf(workspace to dirty)
                db.rollback(before)
            }
            journal.observe(scope) shouldBe record
        }
    }

    @Test
    fun `a committed revision replays and a recovery tombstone fences a delayed effect`() {
        transaction { db, _ ->
            val scope = ContinuityScope(UUID.randomUUID(), workspace)
            val journal = WorkspaceJournal(db)
            journal.observe(scope) shouldBe null
            journal.initialize(scope)
            val initial = MetadataMarker(scope, 0, 0, null)
            journal.observe(scope) shouldBe initial
            journal.observe(ContinuityScope(UUID.randomUUID(), workspace)) shouldBe null
            val first = reservation(initial)
            val saved = journal.write(first) { 7L }
            saved.resultingSiteRevision shouldBe 7L
            journal.recover(first) shouldBe saved
            journal.write(first) { error("Duplicate effect") } shouldBe saved
            val delayed = reservation(saved.metadata)
            val cancellation = journal.recover(delayed)
            cancellation.outcome shouldBe OperationOutcome.CANCELLED
            journal.write(delayed) { error("Cancelled effect") } shouldBe cancellation
            journal.observe(scope) shouldBe saved.metadata.copy(committedSequence = 2)
            shouldThrow<ContinuityHold> { journal.write(first) { error("Stale effect") } }
        }
    }

    @Test
    fun `a peer cannot cancel across an uncommitted effect and a rollback leaves the slot for recovery`() {
        val scope = ContinuityScope(UUID.randomUUID(), workspace)
        val first = reservation(MetadataMarker(scope, 0, 0, null))
        migratedDatabase().use { database ->
            transaction(database) { db, _ ->
                val writer = WorkspaceJournal(db)
                writer.initialize(scope)
                db.commit()
                writer.write(first) { 11L }
                DriverManager.getConnection(database.jdbcUrl, MetadataLogins.RUNTIME, database.password).use { peer ->
                    peer.autoCommit = false
                    try {
                        peer.createStatement().use { it.execute("SET LOCAL lock_timeout = '250ms'") }
                        val recovery = WorkspaceJournal(peer)
                        recovery.observe(scope) shouldBe first.predecessor.markers.metadata
                        shouldThrow<java.sql.SQLException> { recovery.recover(first) }.sqlState shouldBe "55P03"
                        peer.rollback()
                        db.rollback()
                        val cancelled = recovery.recover(first)
                        cancelled.outcome shouldBe OperationOutcome.CANCELLED
                        peer.commit()
                        writer.write(first) { error("Delayed writer") } shouldBe cancelled
                        writer.observe(scope) shouldBe cancelled.metadata
                    } finally {
                        peer.rollback()
                    }
                }
            }
        }
    }

    private fun reservation(marker: MetadataMarker): WorkspaceReservation {
        val predecessor = ContinuityPin(UUID.randomUUID(), ParticipantMarkers(marker, null))
        val next = marker.copy(committedSequence = marker.committedSequence + 1, epoch = marker.epoch + 1)
        return WorkspaceReservation(UUID.randomUUID(), predecessor, UUID.randomUUID(), ParticipantMarkers(next, null))
    }

    @Test
    fun `a draft edit replaces its pins under the expected digest and stale commands leave the release intact`() {
        transaction { db, store ->
            val initial = store.saveDraft(page, directory, null, actor)
            store.saveDraft(page, directory, directory.design.digest, actor) shouldBe initial
            val changed = compile(PagesFixtures.DIRECTORY.replace("staff-directory@3", "staff-directory@4"))
            val updated = store.saveDraft(page, changed, directory.design.digest, actor)
            updated.revision shouldBe initial.revision + 1
            val draft = checkNotNull(store.find(page, 1))
            draft.pins shouldBe changed.pins
            draft.requirements shouldBe changed.requirements
            draft.canonical.contentEquals(changed.design.canonical) shouldBe true
            draft.schemaFormat shouldBe 2
            val references = DesignReferences(db, workspace)
            references.pagePins("pipeline", "people/staff-directory", 3) shouldBe emptyList()
            references.pagePins("pipeline", "people/staff-directory", 4) shouldBe
                listOf(ReferringDesign(page.id, 1, DesignStatus.DRAFT, "Directory"))
            references.stagedPagePins("shape", "StaffSummary", null) shouldBe false
            DesignInventory.draftNames(db, page.kind) shouldBe listOf("Directory")
            val expected = ExpectedDesign(1, draft.digest, updated.revision)
            conflict { store.saveDraft(page, directory, directory.design.digest, actor) }
            conflict { store.transition(page, expected.copy(digest = directory.design.digest), DesignTransition.RELEASE, actor) }
            store.lock(page) shouldBe updated
            val released = store.transition(page, expected, DesignTransition.RELEASE, actor)
            released.currentVersion shouldBe 1
            conflict { store.transition(page, expected, DesignTransition.DISCARD, actor) }
            store.lock(page) shouldBe released
            store.find(page, 1)?.status shouldBe DesignStatus.RELEASED
            DesignInventory.draftNames(db, page.kind) shouldBe emptyList()
        }
    }

    @Test
    fun `discard selects a fallback while preserving history and restore makes the exact name address visible again`() {
        transaction { db, store ->
            val refs = DesignReferences(db, workspace)
            val name = ObjectReference("Directory", 2)
            val first = store.saveDraft(page, directory, null, actor)
            store.transition(page, ExpectedDesign(1, directory.design.digest, first.revision), DesignTransition.RELEASE, actor)
            val second = store.saveDraft(page, directory, null, actor)
            val target = ExpectedDesign(2, directory.design.digest, second.revision)
            val released = store.transition(page, target, DesignTransition.RELEASE, actor)
            refs.named(page.kind, name)?.head shouldBe released
            DesignReferences(db, UUID.randomUUID()).named(page.kind, name) shouldBe null
            val current = target.copy(revision = released.revision)
            val plan = store.plan(page, current, DesignTransition.DISCARD)
            store.lock(page) shouldBe released
            val discarded = store.transition(page, current, DesignTransition.DISCARD, actor)
            discarded shouldBe plan
            discarded.currentVersion shouldBe 1
            refs.named(page.kind, name) shouldBe null
            DesignInventory.names(db, workspace, page.kind) shouldBe listOf("Directory")
            val history = mutableListOf<Int>()
            DesignInventory.scanHistory(db, page.kind) { format, bytes ->
                compile(bytes.decodeToString()).design.digest shouldBe directory.design.digest
                history += format
            }
            history shouldBe listOf(2, 2)
            val restore = current.copy(revision = discarded.revision)
            store.transition(page, restore, DesignTransition.RESTORE, actor).currentVersion shouldBe 2
            refs.named(page.kind, name)?.status shouldBe DesignStatus.RELEASED
        }
    }

    @Test
    fun `a receiver reserves gaps and replay preserves an existing selection`() {
        transaction { db, store ->
            val receiver = PostgresDesignRepository(db, admission, authoring = false)
            val shape = DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID())
            val staff = compile(PagesFixtures.STAFF_SUMMARY, shape.kind)
            val imported = receiver.importRelease(shape, 5, staff, actor)
            imported.currentVersion shouldBe null
            receiver.importRelease(shape, 5, staff, actor) shouldBe imported
            receiver.selectIfAbsent(shape, 5) shouldBe true
            receiver.importRelease(shape, 2, staff, actor)
            receiver.selectIfAbsent(shape, 2) shouldBe false
            receiver.lock(shape)?.currentVersion shouldBe 5
            store.saveDraft(shape, staff, null, actor)
            val draft = checkNotNull(store.find(shape, 6))
            draft.status shouldBe DesignStatus.DRAFT
            val purge = ExpectedDesign(6, draft.digest, draft.head.revision)
            store.transition(shape, purge, DesignTransition.PURGE, actor).currentVersion shouldBe 5
            store.find(shape, 6) shouldBe null
            store.find(shape, 5)?.status shouldBe DesignStatus.RELEASED
        }
    }

    @Test
    fun `inventory distinguishes latest from selected and scopes draft visibility before pagination`() {
        transaction { db, store ->
            val index = DesignTransferIndex(db, workspace, page.kind)
            val other = DesignTransferIndex(db, UUID.randomUUID(), page.kind)
            val slice = DesignSlice("", null, "", 10)
            val name = "Directory"
            store.saveDraft(page, directory, null, actor)
            PrivateDesignIndex.count(db, workspace, drafts = false) shouldBe 0
            PrivateDesignIndex.count(db, workspace, drafts = true) shouldBe 1
            PrivateDesignIndex.level(db, workspace, null, true, slice).single().draft shouldBe 1
            index.inventory(null) { it.version } shouldBe emptyList()
            store.importRelease(page, 3, directory, actor)
            store.importRelease(page, 5, directory, actor)
            store.selectIfAbsent(page, 3) shouldBe true
            index.address(name) shouldBe page
            index.pointer(name)?.currentVersion shouldBe 3
            index.find(name, 1)?.status shouldBe DesignStatus.DRAFT
            index.inventory(null) { it.version } shouldBe listOf(5)
            index.inventory(name) { it.version } shouldBe listOf(3, 5)
            val requests = setOf(name to 1, name to 3, name to 4)
            index.exact(requests, WorkMeter.NONE).keys shouldBe setOf(name to 3)
            other.exact(requests, WorkMeter.NONE) shouldBe emptyMap()
            other.pointer(name) shouldBe null
            PrivateDesignIndex.newer(db, workspace, page.kind, mapOf(name to 3)) shouldBe setOf(name)
            PrivateDesignIndex.newer(db, workspace, page.kind, mapOf(name to 5)) shouldBe emptySet()
            PrivateDesignIndex.level(db, workspace, setOf(name), false, slice).single().draft shouldBe null
            PrivateDesignIndex.level(db, workspace, emptySet(), true, slice) shouldBe emptyList()
        }
    }

    @Test
    fun `a retained demo round trips at format two and refuses downgrade or rebind`() {
        transaction { _, store ->
            val initial = store.saveDraft(page, directory, null, actor)
            val target = ExpectedDesign(1, directory.design.digest, initial.revision)
            val draft = checkNotNull(store.find(page, 1))
            shouldThrow<IllegalArgumentException> { PortableDesign.released(draft) }
            store.transition(page, target, DesignTransition.RELEASE, actor)
            val source = PortableDesign.released(checkNotNull(store.find(page, 1)))
            shouldThrow<DatapipelinesException> { source.encode(1) }.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
            val wire = source.encode(2)
            val received = PortableDesign.decode(page.kind, wire, 2, wire.size, 64)
            received.digest shouldBe directory.design.digest
            received.version shouldBe 1
            received.pins shouldBe directory.pins
            received.sameBehavior(source) shouldBe true
            received.verify(directory)
            val changed = compile(PagesFixtures.DIRECTORY.replace("staff-directory@3", "staff-directory@4"))
            shouldThrow<IllegalArgumentException> { received.verify(changed) }
            wire.fill(0)
            received.definition.contentEquals(directory.design.canonical) shouldBe true
            store.lock(page)?.currentVersion shouldBe 1
        }
    }

    private fun conflict(write: () -> Unit) {
        shouldThrow<DatapipelinesException> { write() }.code shouldBe "page.conflict"
    }

    private val pipelines = mapOf("people/staff-directory@3" to true, "people/staff-directory@4" to true)

    private fun compile(
        body: String,
        kind: DesignKind = DesignKind.PAGE,
    ): CompileResult.Compiled {
        val context = PagesFixtures.context(kind = kind, resolver = PagesFixtures.Resolver(pipelines = pipelines))
        return Pages.compiler().compile(PagesFixtures.bytes(body), context) as CompileResult.Compiled
    }

    private fun transaction(
        database: PostgreSQLContainer = postgres,
        checks: (Connection, PostgresDesignRepository) -> Unit,
    ) {
        DriverManager.getConnection(database.jdbcUrl, MetadataLogins.RUNTIME, database.password).use { db ->
            db.autoCommit = false
            try {
                db.prepareStatement("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Pages')").use {
                    it.setObject(1, workspace)
                    it.setString(2, "pages-$workspace")
                    it.executeUpdate()
                }
                val authIdentityId = UUID.randomUUID()
                val actorEmail = "$actor@example.invalid"
                db
                    .prepareStatement(
                        "INSERT INTO public.auth_identities " +
                            "(id, normalized_email, side, local_account_id, state, ever_active, generation, revision) " +
                            "VALUES (?, ?, 'system', ?, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1)",
                    ).use {
                        it.setObject(1, authIdentityId)
                        it.setString(2, actorEmail)
                        it.setObject(3, actor)
                        it.executeUpdate()
                    }
                db
                    .prepareStatement(
                        "INSERT INTO users(id, email, display_name, provider, provider_subject, is_active, is_admin, " +
                            "kind, auth_identity_id, auth_identity_side) " +
                            "VALUES (?, ?, 'Pages', 'test', ?, true, false, 'human', ?, 'system')",
                    ).use {
                        it.setObject(1, actor)
                        it.setString(2, actorEmail)
                        it.setString(3, actor.toString())
                        it.setObject(4, authIdentityId)
                        it.executeUpdate()
                    }
                checks(db, PostgresDesignRepository(db, admission, authoring = true))
            } finally {
                db.rollback()
            }
        }
    }

    private companion object {
        val admission =
            object : DesignAdmission {
                override fun save(
                    address: DesignAddress,
                    candidate: CompileResult.Compiled,
                ) {
                    candidate.design.kind shouldBe address.kind
                }

                override fun change(
                    version: DesignVersion,
                    operation: DesignTransition,
                    currentAfter: Int?,
                ) {
                    if (operation == DesignTransition.RELEASE || operation == DesignTransition.SWITCH) currentAfter shouldBe version.version
                }
            }

        val postgres by lazy { migratedDatabase() }

        fun migratedDatabase() =
            PostgreSQLContainer("postgres:16-alpine").withDatabaseName("datapipelines_pages").also { container ->
                container.start()
                MetadataLogins.provision(container.jdbcUrl, container.username, container.password)
                val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
                val migrations = File(root, "modules/app/src/main/resources/db/migration")
                val scripts = checkNotNull(migrations.listFiles()).filter { it.extension == "sql" }
                DriverManager.getConnection(container.jdbcUrl, MetadataLogins.MIGRATOR, container.password).use { db ->
                    db.createStatement().use { sql ->
                        scripts
                            .sortedBy {
                                it.name
                                    .substringBefore("__")
                                    .removePrefix("V")
                                    .toInt()
                            }.forEach {
                                sql.execute(MetadataLogins.migration(it.readText()))
                            }
                    }
                }
            }
    }
}
