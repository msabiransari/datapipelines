package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.application.promotion.DesignWorkspaceContent
import co.datapipelines.application.promotion.PageDependencyProvider
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.StagedVersionRecord
import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.Selector
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pipeline.NavigationRequest
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/** Commands and ingress share the shipped schema but use distinct workspace identities and writer transactions. */
class DesignCommandsPostgresTest {
    @TempDir
    lateinit var protectedDirectory: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val named = NamedParameterJdbcTemplate(jdbc)
    private val transaction = TransactionTemplate(DataSourceTransactionManager(source))
    private val writer = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4))
    private val capabilities =
        requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    private val admission = DesignCompatibility(PagesCapabilities.verifyBuild(capabilities))
    private val pipelines = mockk<PipelineRepository>()
    private val compilation =
        DesignCompilation(Pages.compiler(), pipelines, ClosedDesignReader(), DesignLimits(), PagesPresentations.productionDefault(null))
    private val commands = DesignCommands(writer, compilation, admission, true, RefusingProtectedSelectionPort())
    private val selection = SelectionService(commands, PageReleaseService(commands), ShapeReleaseService(commands))
    private val actor = UUID.randomUUID()
    private val sender = UUID.randomUUID()
    private val receiver = UUID.randomUUID()
    private val page = DesignAddress(sender, DesignKind.PAGE, UUID.randomUUID())
    private val shape = DesignAddress(sender, DesignKind.SHAPE, UUID.randomUUID())
    private val held = PromotionStagedVersionRepository(named)

    @BeforeEach
    fun seed() {
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = actor,
            email = "$actor@example.invalid",
            displayName = "Designer",
            provider = "test",
            providerSubject = actor.toString(),
            isActive = true,
            isAdmin = true,
        )
        for (id in listOf(sender, receiver)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Private')", id, "p-$id") shouldBe 1
        }
    }

    private fun expected(address: DesignAddress): ExpectedDesign =
        writer.locked(address) { db ->
            val rows = PostgresDesignRepository(db, admission, true)
            val draft = requireNotNull(rows.find(address, 1))
            ExpectedDesign(draft.version, draft.digest, draft.head.revision)
        }

    private fun release(
        address: DesignAddress,
        body: ByteArray,
    ): PortableDesign {
        val edit = DesignEdit(address, actor, null)
        val validation = commands.validate(address, body)
        if (validation !is CompileResult.Compiled) error("Control compile refused: $validation")
        val saved = commands.save(edit, body)
        val command = SelectionCommand(address, DesignTransition.RELEASE, expected(address), actor)
        val preview = selection.plan(command)
        expected(address).revision shouldBe saved.revision
        val landed = selection.commit(command)
        landed shouldBe preview
        landed.currentVersion shouldBe 1
        return commands.portable(address, 1)
    }

    @Test
    fun `the shared shape and page writer reserves outside JDBC and checks enrollment again before draft disclosure`() {
        val id = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val directory = Files.createDirectory(protectedDirectory.resolve("journal"))
        Files.createFile(directory.resolve("writer.lock"))
        val history = DirectoryWitness(directory, id)
        history.provision(1L, "enrolled".toByteArray())
        val peer = WorkspaceAuthority(history)
        val admission =
            WorkspaceContinuity(
                id.installation,
                peer::observe,
                { key ->
                    val snapshot = ConnectionCallback { db -> ServingParticipants.captured(db, id.installation, key.workspaceId) }
                    checkNotNull(jdbc.execute(snapshot))
                },
            )
        val rules = DesignCompatibility(PagesCapabilities.verifyBuild(capabilities), admission, peer)
        val replica = DesignWriter(MetadataWriterGuard.NONE, transaction, jdbc, DesignFleetFence(jdbc, 4), rules)
        val operations = DesignCommands(replica, compilation, rules, true, RefusingProtectedSelectionPort())
        val scope = admission.pin(sender).scope
        val edit = DesignEdit(shape, actor, null)
        val virgin = history.read().head
        (operations.validate(shape, shapeBody) is CompileResult.Compiled) shouldBe true
        shouldThrow<DatapipelinesException> { operations.save(edit, byteArrayOf(0)) }
        history.read().head shouldBe virgin
        operations.save(edit, shapeBody)
        val first = peer.ready(scope)
        first.markers.metadata.committedSequence shouldBe 1L
        ShapeReleaseService(operations).release(sender, shape.id, expected(shape), actor)
        operations.save(DesignEdit(page, actor, null), faq)
        val current = peer.ready(scope)
        current.markers.metadata.committedSequence shouldBe 3L
        val checked = expected(page)
        val head = history.read().head
        shouldThrow<DatapipelinesException> { operations.save(edit.copy(expectedDigest = "a".repeat(64)), shapeBody) }
        history.read().head shouldBe head
        val closed = peer.close(peer.observe(scope))
        val denied = shouldThrow<DatapipelinesException> { operations.save(DesignEdit(page, actor, checked.digest), faq) }
        denied.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        shouldThrow<DatapipelinesException> { operations.validate(page, faq) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        expected(page) shouldBe checked
        history.read().head shouldBe closed.deployment
    }

    @Test
    fun `a held enrollment rejects a previously readable projection without disturbing the stock reader`() {
        release(shape, shapeBody)
        release(page, faq)
        val authorityId = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val root = Files.createDirectory(protectedDirectory.resolve("history"))
        Files.createFile(root.resolve("writer.lock"))
        val history = DirectoryWitness(root, authorityId)
        history.provision(1L, "enrolled".toByteArray())
        val independent = WorkspaceAuthority(history)
        val continuity = WorkspaceContinuity(authorityId.installation, independent::observe, { emptyMap() })
        val browser = DesignBrowser(jdbc, true, continuity)
        val request = NavigationRequest(sender, ReadLens.Everything, "", "", null)
        val stable = history.read().head
        browser.navigation(request).single().id shouldBe page.id
        browser.count(sender) shouldBe 1
        history.read().head shouldBe stable
        val scope = continuity.pin(sender).scope
        val closed = independent.close(independent.observe(scope))
        shouldThrow<DatapipelinesException> { browser.navigation(request) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        shouldThrow<DatapipelinesException> { browser.count(sender) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        val failure = shouldThrow<DatapipelinesException> { browser.admitted(sender, page.kind, emptyMap()) }
        failure.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        history.read().head shouldBe closed.deployment
        browser.count(receiver) shouldBe 0
        DesignBrowser(jdbc, true).navigation(request).single().id shouldBe page.id
    }

    @Test
    fun `the enrollment snapshot covers a staged-only receiver alongside a release and an unselected edit`() {
        val child = release(shape, shapeBody)
        val published = release(page, faq)
        val editable = page.copy(id = UUID.randomUUID())
        commands.save(DesignEdit(editable, actor, null), staticPage("/other"))
        val family = provider(DesignKind.PAGE)
        val operation = UUID.randomUUID()
        val receipts = PromotionReceiveRepository(named)
        receipts.insertReceive(receiver, operation, actor, "fixture", "prod", published.digest)
        receipts.insertReceipt(receiver, operation, 1, "page", 1, published.digest, """{"step":1}""".toByteArray())
        val encoded = family.encode(published, published.schemaFormat)
        val staged =
            StagedVersionRecord(
                workspaceId = receiver,
                family = BuiltInPromotableFamilies.PAGE.key,
                canonicalIdentity = family.identity(OwnerScope.Workspace(receiver), published).key,
                logicalName = published.name,
                displayName = published.name,
                version = published.version,
                portableBytes = encoded,
                bodyHash = published.digest,
                formatVersion = published.schemaFormat,
                pinsJson = "[]",
                localRequirementsJson = "[]",
                impactFactsJson = "{}",
                sourceOperationId = operation,
                sourceStepId = 1,
                stagedAt = Instant.EPOCH,
            )
        held.insertStaged(staged)
        val inventory = readEnrollment()
        inventory.requireCoveredBy(PagesCapabilities.verifyBuild(capabilities))
        inventory.active.single { it.workspace == sender && it.family == "shape" }.digest shouldBe child.digest
        val selected = inventory.active.single { it.workspace == sender && it.family == "page" }
        selected.digest shouldBe published.digest
        selected.dependencies.single().digest shouldBe child.digest
        inventory.retained.single { it.workspace == receiver } shouldBe selected.copy(workspace = receiver)
        inventory.retained.any { it.workspace == sender && it.name != selected.name } shouldBe true
        inventory.catalog.contains("table@1") shouldBe true
        assertFloorRefusals(inventory)
        try {
            jdbc.update("UPDATE promotion_staged_version SET body_hash = repeat('f', 64) WHERE workspace_id = ?", receiver) shouldBe 1
            shouldThrow<IllegalArgumentException> { readEnrollment() }
        } finally {
            jdbc.update("DELETE FROM promotion_staged_version WHERE workspace_id = ? AND source_operation_id = ?", receiver, operation)
        }
    }

    private fun assertFloorRefusals(inventory: EnrollmentInventory) {
        val build = capabilities.decodeToString()
        val changes =
            listOf(
                build.replace("table@1", "table@9"),
                build.replaceFirst("[1, 2]", "[2, 2]"),
                build.replaceAfter("\"writers\":", """ {"page":[2,2],"shape":[1,1]}}"""),
            )
        changes.forEach { restricted ->
            check(restricted != build)
            shouldThrow<IllegalStateException> { inventory.requireCoveredBy(PagesCapabilities.decode(restricted.toByteArray())) }
        }
    }

    private fun verifyFramedReply(
        login: String,
        password: String,
    ) {
        val database = URI(requireNotNull(source.url).removePrefix("jdbc:"))
        val installation = UUID.randomUUID()
        val pin =
            mapOf(
                "host" to database.host,
                "port" to database.port.toLong(),
                "database" to database.path.removePrefix("/"),
                "schema" to "public",
                "reader_credential_ref" to "dedicated",
            )
        val environment =
            mapOf(
                "DP_PAGES_INSTALLATION_ID" to installation.toString(),
                "DP_PAGES_ENROLLMENT_READER_USER" to login,
                "DP_PAGES_ENROLLMENT_COORDINATES" to WitnessCoordinates.encode(pin).decodeToString(),
            )
        val attempt = UUID.randomUUID()
        val request = """{"format":1,"installation_id":"$installation","attempt_id":"$attempt","predecessor_digest":null}"""
        val secret = WitnessCoordinates.encode(mapOf("username" to login, "password" to password))
        Files.write(protectedDirectory.resolve("dedicated"), secret)
        val frame = EnrollmentRequirementsMain.derive(environment, (request + "\n").byteInputStream(), protectedDirectory)
        val fields = WitnessCoordinates.document(frame.takeWhile { it != '\n'.code.toByte() }.toByteArray())
        fields["attempt_id"] shouldBe attempt.toString()
        (fields["active_pins"] as List<*>).isNotEmpty() shouldBe true
        (fields["rollback_pins"] as List<*>).isNotEmpty() shouldBe true
        val peer = environment + ("DP_PAGES_ENROLLMENT_READER_USER" to "other")
        shouldThrow<IllegalArgumentException> {
            EnrollmentRequirementsMain.derive(peer, (request + "\n").byteInputStream(), protectedDirectory)
        }
    }

    private fun readEnrollment(): EnrollmentInventory {
        val user = "seed_" + UUID.randomUUID().toString().replace("-", "")
        val key = UUID.randomUUID().toString()
        val admin = SharedPostgres.ownerJdbc
        admin.execute("CREATE ROLE $user LOGIN PASSWORD '$key'")
        try {
            admin.execute("GRANT USAGE ON SCHEMA public TO $user")
            val relations = "public.pages, public.shapes, public.page_versions, public.shape_versions, public.promotion_staged_version"
            admin.execute("GRANT SELECT ON $relations TO $user")
            val privateLogin = DriverManagerDataSource(requireNotNull(source.url), user, key)
            val snapshot = EnrollmentScanner.read(privateLogin, user)
            verifyFramedReply(user, key)
            return snapshot
        } finally {
            admin.execute("DROP OWNED BY $user")
            admin.execute("DROP ROLE $user")
        }
    }

    @Test
    fun `two authoring services release exact design pins and hidden versions still prevent destructive edits`() {
        val child = release(shape, shapeBody)
        val released = release(page, faq)
        released.pins.single().digest shouldBe child.digest
        val attempted = SelectionCommand(shape, DesignTransition.DISCARD, expected(shape), actor)
        shouldThrow<DatapipelinesException> { selection.plan(attempted) }.code shouldBe PagesErrorCodes.SHAPE_CONFLICT
        shouldThrow<DatapipelinesException> { selection.commit(attempted) }.code shouldBe PagesErrorCodes.SHAPE_CONFLICT
        expected(shape) shouldBe attempted.expected
        val browser = DesignBrowser(jdbc, true)
        browser.count(sender) shouldBe 1
        browser.count(receiver) shouldBe 0
        val request = NavigationRequest(sender, ReadLens.Everything, "", "", null)
        browser.navigation(request).single().id shouldBe page.id
        browser.navigation(request.copy(lens = ReadLens.NOTHING)).isEmpty() shouldBe true
        browser.admitted(sender, page.kind, emptyMap()).admits(released.name) shouldBe true
        browser.admitted(sender, page.kind, mapOf(released.name to 1)).admits(released.name) shouldBe false
        val content = DesignWorkspaceContent(jdbc, held)
        content.counts(sender) shouldBe mapOf("pages" to 1, "shapes" to 1)
        content.counts(receiver) shouldBe emptyMap<String, Int>()
        val lookup = DesignPinLookup(jdbc, true) { ReadLens.Everything }
        lookup.pins(sender, "unrelated", 3) shouldBe lookup.pins(receiver, "unrelated", null)
        val discard = SelectionCommand(page, DesignTransition.DISCARD, expected(page), actor)
        selection.commit(discard).currentVersion shouldBe null
        browser.count(sender) shouldBe 0
        selection.commit(discard.copy(operation = DesignTransition.RESTORE, expected = expected(page))).currentVersion shouldBe 1
        commands.portable(page, 1).digest shouldBe released.digest
        val denied = discard.copy(operation = DesignTransition.SWITCH, expected = expected(page))
        shouldThrow<DatapipelinesException> { selection.plan(denied) }
            .code shouldBe PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT
        shouldThrow<DatapipelinesException> { selection.commit(denied) }
            .code shouldBe PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT
        expected(page) shouldBe denied.expected
    }

    @Test
    fun `the receiver rebinds identities locally and never repoints a replay or invents a missing shape`() {
        val child = release(shape, shapeBody)
        val parent = release(page, faq)
        val port = provider(DesignKind.PAGE)
        val scope = OwnerScope.Workspace(receiver)
        val key = port.identity(scope, parent)
        shouldThrow<DatapipelinesException> { port.validateTransfer(receiver, parent, null) }
        port.storage.listStoredObjects(scope).isEmpty() shouldBe true
        copy(provider(DesignKind.SHAPE), child)
        copy(port, parent)
        port.declaredPins(scope, parent).single().lookupKey shouldBe child.name
        port.pins(scope, parent).single().version shouldBe 1
        port.storage.findPointer(scope, key)?.currentVersion shouldBe 1
        val selected = transaction.execute { port.storage.setPointerIfNone(scope, key, 1) }
        selected shouldBe false
        val identity = "SELECT id FROM pages WHERE workspace_id = ? AND name = ?"
        val local = requireNotNull(jdbc.queryForObject(identity, UUID::class.java, receiver, parent.name))
        (local == page.id) shouldBe false
        val target = page.copy(workspaceId = receiver, id = local)
        commands.portable(target, 1).digest shouldBe parent.digest
        val changes = requireNotNull(port.storage.findStoredVersion(scope, key, 1))
        changes.released shouldBe true
        changes.bodyHash shouldBe parent.digest
        checkGraph(parent, child)
    }

    @Test
    fun `both exact shape releases survive independently and each page resolves its own shape digest`() {
        val initial = release(shape, shapeBody)
        val changed = shapeBody.decodeToString().replace("Question", "Second label").toByteArray()
        val draft = commands.save(DesignEdit(shape, actor, null), changed)
        val stored =
            source.connection.use { db ->
                requireNotNull(PostgresDesignRepository(db, admission, true).find(shape, 2))
            }
        val expected = ExpectedDesign(2, stored.digest, draft.revision)
        selection.commit(SelectionCommand(shape, DesignTransition.RELEASE, expected, actor)).currentVersion shouldBe 2
        val second = commands.portable(shape, 2)
        (initial.digest != second.digest) shouldBe true
        for (child in listOf(initial, second)) {
            val address = page.copy(id = UUID.randomUUID())
            val body =
                faq
                    .decodeToString()
                    .replace("FaqEntry@1", "FaqEntry@${child.version}")
                    .replace(""""name":"Faq"""", """"name":"Faq${child.version}"""")
                    .replace("/questions", "/questions${child.version}")
            val parent = release(address, body.toByteArray())
            parent.pins.single().version shouldBe child.version
            parent.pins.single().digest shouldBe child.digest
            source.connection.use { db ->
                val rows = PostgresDesignRepository(db, admission, false)
                val pin = checkNotNull(rows.find(address, 1)).pins.single()
                val actual = checkNotNull(rows.find(shape, pin.version))
                actual.digest shouldBe pin.digest
                actual.status.name shouldBe "RELEASED"
                actual.head.currentVersion shouldBe 2
            }
        }
    }

    private fun provider(kind: DesignKind): DesignPromotableFamily {
        val storage = DesignTransferStorage(kind, jdbc, commands, writer, admission)
        val descriptor = if (kind == DesignKind.PAGE) BuiltInPromotableFamilies.PAGE else BuiltInPromotableFamilies.SHAPE
        return DesignPromotableFamily(descriptor, storage, pipelines)
    }

    private fun copy(
        provider: DesignPromotableFamily,
        original: PortableDesign,
    ) {
        val scope = OwnerScope.Workspace(receiver)
        val storage = provider.storage
        val format = original.schemaFormat
        val payload = provider.encode(original, format)
        val decoded = provider.decode(payload, format, CodecLimits())
        val key = provider.identity(scope, decoded)
        val hash = provider.digest(decoded, format)
        hash shouldBe original.digest
        provider.name(decoded) shouldBe original.name
        provider.version(decoded) shouldBe 1
        provider.isPresentationOnlyChange(original, decoded) shouldBe true
        storage.existsByName(scope, decoded.name) shouldBe false
        storage.resolvePinTarget(scope, decoded.name) shouldBe null
        storage.readReleased(scope, key, 1) shouldBe null
        provider.validateTransfer(receiver, decoded, null)
        storage.validate(scope, decoded)
        val context = SaveContext(scope, actor)
        val first =
            transaction.execute {
                storage.lockForSave(scope, listOf(key))
                storage.saveRelease(context, decoded, hash)
            }
        (first is SaveOutcome.Added) shouldBe true
        transaction.execute { storage.setPointerIfNone(scope, key, decoded.version) } shouldBe true
        val retry = transaction.execute { storage.saveRelease(context, decoded, hash) }
        (retry is SaveOutcome.Unchanged) shouldBe true
        storage.existsByName(scope, decoded.name) shouldBe true
        storage.resolvePinTarget(scope, decoded.name) shouldBe key
        storage.readReleased(scope, key, 1)?.digest shouldBe hash
        storage.listReleasedVersions(scope, key).single().bodyHash shouldBe hash
        storage.listStoredObjects(scope).single().currentVersion shouldBe 1
        storage.listStoredObjects(scope).single().newestHash shouldBe hash
        provider.impact(scope, decoded).changedDependencies shouldBe provider.pins(scope, decoded)
        provider.requirements(scope, decoded).size shouldBe decoded.localRequirements.size
    }

    private fun checkGraph(
        parent: PortableDesign,
        child: PortableDesign,
    ) {
        val provider = PageDependencyProvider(PostgresStatementCeiling(source))
        val family = BuiltInPromotableFamilies.PAGE.key
        val scope = LookupScope(receiver)
        val request = ObjectRequest(ObjectAddress(family, scope, parent.name), Selector.ExactVersion(1))
        val missing = request.copy(selector = Selector.ExactVersion(9))
        val context =
            ResolveContext(
                receiver,
                MetadataSnapshot.READ_COMMITTED,
                Purpose.RELEASE_PLANNING,
                Authority.System,
                Deadline.none(),
                ReadIsolation.NONE,
            )
        transaction.execute {
            val facts = provider.resolveMany(listOf(request, missing), context)
            facts.getValue(missing) shouldBe Outcome.Missing
            val found = facts.getValue(request)
            require(found is Outcome.Resolved)
            found.body.digest shouldBe parent.digest
            val pin = provider.outgoing(found).single()
            val address = ObjectAddress(BuiltInPromotableFamilies.SHAPE.key, scope, child.name)
            pin.request shouldBe ObjectRequest(address, Selector.ExactVersion(1))
        }
    }

    @Test
    fun `a rejected body at a new identity neither creates a draft nor calls the receiver insert`() {
        val good = staticPage("/safe")
        val unknown = good.decodeToString().replace(""""text":"Welcome"""", """"x":true,"text":"Welcome"""").toByteArray()
        val input = DesignEdit(page, actor, null)
        val noWrite = shouldThrow<DesignRefusal> { commands.save(input, unknown) }
        noWrite.code shouldBe PagesErrorCodes.PAGE_INVALID_DESIGN
        noWrite.issues.single().path shouldBe "/slots/main/0/props/x"
        val rejected = shouldThrow<DesignRefusal> { commands.receive(page, unknown) { _, _ -> error("Unexpected insert") } }
        rejected.issues shouldBe noWrite.issues
        DesignBrowser(jdbc, true).count(sender) shouldBe 0
        val fresh =
            commands.receive(page, good) { connection, compiled ->
                PostgresDesignRepository(connection, admission, false).importRelease(page, 1, compiled, actor)
            }
        fresh.currentVersion shouldBe null
        commands.portable(page, 1).name shouldBe "About"
    }

    @Test
    fun `an edit of an existing design refuses another workspace's identifier and an unused one alike and writes nothing`() {
        val stored = release(page, staticPage("/held"))
        for (kind in DesignKind.entries) {
            val held =
                if (kind ==
                    DesignKind.PAGE
                ) {
                    page
                } else {
                    shape.also { commands.save(DesignEdit(it, actor, null), SurvivorBodies.SHAPE) }
                }
            val body = if (kind == DesignKind.PAGE) staticPage("/other") else SurvivorBodies.SHAPE
            val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_NOT_FOUND else PagesErrorCodes.SHAPE_NOT_FOUND
            for (hash in listOf(null, stored.digest)) {
                val refusals =
                    listOf(held.id, UUID.randomUUID()).map { id ->
                        shouldThrow<DatapipelinesException> {
                            commands.save(DesignEdit(DesignAddress(receiver, kind, id), actor, hash, existing = true), body)
                        }
                    }
                refusals.map { it.code } shouldBe listOf(code, code)
                refusals.map { it.message }.distinct().size shouldBe 1
            }
        }
        DesignBrowser(jdbc, true).count(receiver) shouldBe 0
        commands.save(DesignEdit(page, actor, null, existing = true), staticPage("/held-again")).currentVersion shouldBe 1
    }

    @Test
    fun `admission checks writer and reader ranges and rejects loss of a retained version before switching`() {
        val stored = release(page, staticPage("/first"))
        val build = capabilities.decodeToString()
        val mutations =
            listOf(
                build.replaceFirst("[1, 2]", "[2, 2]"),
                build.replaceAfter("\"writers\":", """ {"page":[2,2],"shape":[1,1]}}"""),
                build.replace("\"heading@1\", ", ""),
            )
        for (restricted in mutations) {
            (restricted != build) shouldBe true
            val reduced = DesignCompatibility(PagesCapabilities.decode(restricted.toByteArray()))
            val candidate = DesignCommands(writer, compilation, reduced, true, RefusingProtectedSelectionPort())
            val peer = page.copy(workspaceId = receiver, id = UUID.randomUUID())
            val missing = shouldThrow<DatapipelinesException> { candidate.save(DesignEdit(peer, actor, null), stored.definition) }
            missing.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
            val check = shouldThrow<DatapipelinesException> { candidate.plan(page, expected(page), DesignTransition.DISCARD) }
            check.code shouldBe missing.code
            DesignBrowser(jdbc, true).count(receiver) shouldBe 0
            val refused = shouldThrow<IllegalStateException> { reduced.verifyRetained(jdbc, held) }
            refused.message shouldBe "Pages admission refused retained for PAGE"
        }
        commands.portable(page, 1).digest shouldBe stored.digest
    }

    private val faq =
        """
        {"name":"Faq","site":"community","route":"/questions","title":"Questions",
         "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[{"id":"entries","component":"table@1","binding":"faq",
           "props":{"caption":"Questions","columns":[{"field":"question","label":"Question"}]}}]},
         "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
         "demo":{"inputs":{},"rows":{"faq":[{"question":"Synthetic question 1347","answer":"Synthetic answer"}]}}}
        """.trimIndent().toByteArray(Charsets.UTF_8)

    private val shapeBody =
        """
        {"name":"FaqEntry","fields":[
          {"id":"question","label":"Question","type":"STRING","nullable":false},
          {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
         "projections":{"public":["question","answer"],"editor":["question","answer"]}}
        """.trimIndent().toByteArray()

    private fun staticPage(route: String): ByteArray =
        """
        {"name":"About","site":"community","route":"$route","title":"About us",
         "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
         "parameters":{},"bindings":{}}
        """.trimIndent().toByteArray()
}
