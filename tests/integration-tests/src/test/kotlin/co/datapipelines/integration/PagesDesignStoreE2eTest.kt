package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceInUseException
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignAdmission
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignSlice
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.PrivateDesignIndex
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionImpact
import co.datapipelines.pages.SelectionMode
import co.datapipelines.pipeline.PageBlockers
import co.datapipelines.pipeline.PageVersionPin
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.SiteGrantPin
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.WriterBusy
import co.datapipelines.web.api.ApiErrorCatalog
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** PostgreSQL state, with the downstream admission decision isolated from the transaction under test. */
@Suppress("LargeClass") // one design-store suite over the shared context; #1349 P-11 added the site grant pin case
class PagesDesignStoreE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext
    private val workspaces = mutableListOf<UUID>()
    private val workspace by lazy { newWorkspace().workspaceId }
    private val actor = UUID.randomUUID()
    private val address by lazy { DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID()) }
    private val source get() = context.getBean("dataSource", DataSource::class.java)

    private fun admissionFor(expectedWorkspace: UUID) =
        object : DesignAdmission {
            override fun save(
                address: DesignAddress,
                candidate: CompileResult.Compiled,
            ) {
                address.workspaceId shouldBe expectedWorkspace
                candidate.design.kind shouldBe address.kind
            }

            override fun change(
                version: DesignVersion,
                operation: DesignTransition,
                currentAfter: Int?,
            ) {
                version.head.address.workspaceId shouldBe expectedWorkspace
            }
        }

    private fun compile(
        input: ByteArray,
        workspaceId: UUID = workspace,
    ): CompileResult.Compiled {
        val ctx = PagesAuthorityFixtures.context(DesignOperation.SAVE, BodyOrigin.SUBMITTED).copy(workspaceId = workspaceId.toString())
        return Pages.compiler().compile(input, ctx) as CompileResult.Compiled
    }

    private fun isolated(block: (PostgresDesignRepository) -> Unit) {
        source.connection.use { db ->
            db.autoCommit = false
            try {
                block(PostgresDesignRepository(db, admissionFor(workspace), authoring = true))
            } finally {
                db.rollback()
            }
        }
    }

    private val writer get() = context.getBean(DesignWriter::class.java)
    private val service get() = context.getBean(WorkspaceService::class.java)
    private val admin by lazy {
        val email = "$actor@example.invalid"
        source.connection.use { db ->
            SharedE2e.insertHumanUser(
                connection = db,
                id = actor,
                email = email,
                displayName = "Design test",
                provider = "test",
                providerSubject = actor.toString(),
                isActive = true,
                isAdmin = true,
            )
        }
        AuthenticatedPrincipal(actor, email, "Test", AuthMethod.OIDC, superAdmin = true)
    }

    @AfterEach
    fun removeRowsALaterStartRefuses() {
        if (workspaces.isEmpty()) return
        val owner = SharedE2e.postgres
        DriverManager.getConnection(owner.jdbcUrl, owner.username, owner.password).use { db ->
            db.createStatement().use { statement ->
                workspaces.forEach { key ->
                    statement.execute("DELETE FROM promotion_staged_version WHERE workspace_id = '$key'")
                    statement.execute("DELETE FROM site_exposure_grants WHERE workspace_id = '$key'")
                    statement.execute("DELETE FROM sites WHERE workspace_id = '$key'")
                }
            }
        }
    }

    private fun newWorkspace(): DesignAddress {
        val id = UUID.randomUUID()
        workspaces += id
        source.connection.use { connection ->
            connection.prepareStatement("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Design race')").use {
                it.setObject(1, id)
                it.setString(2, "design-$id")
                it.executeUpdate() shouldBe 1
            }
        }
        return DesignAddress(id, DesignKind.PAGE, UUID.randomUUID())
    }

    private fun firstSave(target: DesignAddress) {
        val first = compile(PagesAuthorityFixtures.staticPage("/first"), target.workspaceId)
        writer.locked(target) {
            PostgresDesignRepository(it, admissionFor(target.workspaceId), authoring = true).saveDraft(target, first, null, actor)
        }
    }

    @Nested
    inner class PrivateSelectionAndNavigation {
        @Test
        fun `a direct page switch refuses protected and uncertain impact before selection and can retry`() {
            val target = newWorkspace()
            val compiler = context.getBean(DesignCompilation::class.java)
            val fleet = context.getBean(DesignCompatibility::class.java)
            var decision: SelectionDecision = SelectionDecision.Allowed
            val classify =
                ProtectedSelectionPort { request ->
                    request.mode shouldBe SelectionMode.DIRECT
                    request.workspaceId shouldBe target.workspaceId.toString()
                    request.candidate.version shouldBe 1
                    request.resultingGraph shouldBe listOf(request.candidate)
                    decision
                }
            val commands = DesignCommands(writer, compiler, fleet, true, classify)
            val before = readSelected(target, 1)
            val first = commands.save(DesignEdit(target, actor, null), PagesAuthorityFixtures.staticPage("/old"))
            before shouldBe null
            val digest = requireNotNull(readSelected(target, 1)).digest
            val old =
                PageReleaseService(commands).release(target.workspaceId, target.id, ExpectedDesign(1, digest, first.revision), actor)
            val second = commands.save(DesignEdit(target, actor, null), PagesAuthorityFixtures.staticPage("/new"))
            val next = requireNotNull(readSelected(target, 2))
            val live =
                PageReleaseService(commands).release(target.workspaceId, target.id, ExpectedDesign(2, next.digest, second.revision), actor)
            live.currentVersion shouldBe 2
            val working = commands.save(DesignEdit(target, actor, null), PagesAuthorityFixtures.staticPage("/pending"))
            val expected = ExpectedDesign(1, digest, working.revision)
            val sql = JdbcTemplate(source)
            admin.userId shouldBe actor
            stage(sql, target.workspaceId, "page", "PendingPeer", 4)
            val original = selectionState(sql, target)
            val snapshot = requireNotNull(readSelected(target, 2))
            old.currentVersion shouldBe 1
            for (impact in SelectionImpact.entries) {
                decision = SelectionDecision.ActivationConflict(impact)
                val denied = shouldThrow<DatapipelinesException> { commands.change(target, expected, DesignTransition.SWITCH, actor) }
                denied.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT
                ApiErrorCatalog.statusFor(denied.code).value() shouldBe 409
                readSelected(target, 1)?.head shouldBe working
                selectionState(sql, target) shouldBe original
                readSelected(target, 2)?.digest shouldBe snapshot.digest
            }
            decision = SelectionDecision.ProviderUnavailable
            val outage = shouldThrow<DatapipelinesException> { commands.change(target, expected, DesignTransition.SWITCH, actor) }
            outage.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            ApiErrorCatalog.statusFor(outage.code).value() shouldBe 503
            readSelected(target, 1)?.head shouldBe working
            selectionState(sql, target) shouldBe original
            decision = SelectionDecision.Allowed
            val result = commands.change(target, expected, DesignTransition.SWITCH, actor)
            result.currentVersion shouldBe 1
            result.revision shouldBe working.revision + 1
            selectionState(sql, target) shouldNotBe original
            readSelected(target, 2)?.head shouldBe result
        }

        /** Each read outside the command opens its own metadata connection. Compare every column, including hashes and timestamps. */
        private fun selectionState(
            sql: JdbcTemplate,
            target: DesignAddress,
        ): String =
            requireNotNull(
                sql.queryForObject(
                    """
                    SELECT jsonb_build_array(
                        (SELECT to_jsonb(h) FROM pages h WHERE h.workspace_id=? AND h.id=?),
                        (SELECT jsonb_agg(to_jsonb(v) ORDER BY version) FROM page_versions v WHERE v.workspace_id=? AND v.object_id=?),
                        (SELECT jsonb_agg(to_jsonb(s) ORDER BY version) FROM promotion_staged_version s WHERE s.workspace_id=?)
                    )::text
                    """.trimIndent(),
                    String::class.java,
                    target.workspaceId,
                    target.id,
                    target.workspaceId,
                    target.id,
                    target.workspaceId,
                ),
            )

        private fun readSelected(
            address: DesignAddress,
            number: Int,
        ): DesignVersion? =
            source.connection.use { PostgresDesignRepository(it, admissionFor(address.workspaceId), true).find(address, number) }

        @Test
        fun `private design names are scoped before deriving folders counts and peer releases`() {
            source.connection.use { db ->
                db.autoCommit = false
                try {
                    val store = PostgresDesignRepository(db, admissionFor(workspace), authoring = true)
                    val design = compile(PagesAuthorityFixtures.staticPage("/private"))
                    val name = store.saveDraft(address, design, null, actor).name
                    val narrow = setOf(name)
                    val search = DesignSlice("", name, "", 2)
                    PrivateDesignIndex.count(db, workspace, true) shouldBe 1
                    PrivateDesignIndex.count(db, workspace, false) shouldBe 0
                    PrivateDesignIndex.level(db, workspace, narrow, true, search) shouldBe emptyList()
                    PrivateDesignIndex.level(db, workspace, null, true, search).single().draft shouldBe 1
                    val draft = requireNotNull(store.find(address, 1))
                    val released =
                        store.transition(
                            address,
                            ExpectedDesign(1, draft.digest, draft.head.revision),
                            DesignTransition.RELEASE,
                            actor,
                        )
                    PrivateDesignIndex.count(db, workspace, false) shouldBe 1
                    PrivateDesignIndex.newer(db, workspace, DesignKind.PAGE, emptyMap()) shouldBe narrow
                    PrivateDesignIndex.newer(db, workspace, DesignKind.PAGE, mapOf(name to 1)) shouldBe emptySet()
                    PrivateDesignIndex.newer(db, workspace, DesignKind.SHAPE, emptyMap()) shouldBe emptySet()
                    val leaf = PrivateDesignIndex.level(db, workspace, narrow, false, search).single()
                    leaf.id shouldBe address.id
                    leaf.version shouldBe 1
                    leaf.draft shouldBe null
                    PrivateDesignIndex.level(db, UUID.randomUUID(), narrow, true, search) shouldBe emptyList()
                    PrivateDesignIndex.level(db, workspace, emptySet(), true, search.copy(search = null)) shouldBe emptyList()
                    store.transition(address, ExpectedDesign(1, draft.digest, released.revision), DesignTransition.DISCARD, actor)
                    PrivateDesignIndex.newer(db, workspace, DesignKind.PAGE, emptyMap()) shouldBe emptySet()
                    PrivateDesignIndex.level(db, workspace, narrow, true, search) shouldBe emptyList()
                } finally {
                    db.rollback()
                }
            }
        }
    }

    @Test
    fun `an inactive or deleted workspace loses first-save admission even after an earlier live read`() {
        val deleted = newWorkspace()
        val disabled = newWorkspace()
        val control = newWorkspace()
        service.delete(admin, "design-${deleted.workspaceId}")
        service.deactivate(admin, "design-${disabled.workspaceId}")
        for (target in listOf(deleted, disabled)) {
            shouldThrow<DatapipelinesException> { firstSave(target) }.code shouldBe "workspace.not_found"
            context.getBean(WorkspaceContentCheck::class.java).nonDeletedCounts(target.workspaceId) shouldBe emptyMap<String, Int>()
        }
        firstSave(control)
        val error = shouldThrow<WorkspaceInUseException> { service.delete(admin, "design-${control.workspaceId}") }
        error.details["counts"] shouldBe mapOf("pages" to 1)
    }

    @Test
    fun `workspace deletion waits for a saved private page and observes the committed blocker`() {
        val target = newWorkspace()
        val first = compile(PagesAuthorityFixtures.staticPage("/first"), target.workspaceId)
        val inserted = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val peerId = CompletableFuture<Int>()
        val creator =
            CompletableFuture.supplyAsync {
                writer.locked(target) { owner ->
                    val store = PostgresDesignRepository(owner, admissionFor(target.workspaceId), authoring = true)
                    val result = store.saveDraft(target, first, null, actor)
                    peerId.complete(
                        owner.createStatement().use { sql ->
                            sql.executeQuery("SELECT pg_backend_pid()").use {
                                it.next()
                                it.getInt(1)
                            }
                        },
                    )
                    inserted.countDown()
                    check(resume.await(15, TimeUnit.SECONDS))
                    result
                }
            }
        try {
            inserted.await(15, TimeUnit.SECONDS) shouldBe true
            val deleted =
                CompletableFuture.supplyAsync {
                    shouldThrow<WorkspaceInUseException> { service.delete(admin, "design-${target.workspaceId}") }
                }
            try {
                awaitBlockedPeer(peerId.get())
            } finally {
                resume.countDown()
            }
            creator.get(15, TimeUnit.SECONDS).revision shouldBe 1L
            deleted.get(15, TimeUnit.SECONDS).details["counts"] shouldBe mapOf("pages" to 1)
        } finally {
            resume.countDown()
        }
    }

    @Test
    fun `deletion first excludes both private writers before any identity is created`() {
        val guard = context.getBean(WorkspaceDeletionGuard::class.java)
        val content = context.getBean(WorkspaceContentCheck::class.java)
        val workspaces = context.getBean(WorkspaceRepository::class.java)
        for (kind in DesignKind.entries) {
            val target = newWorkspace().copy(kind = kind)
            val started = CompletableFuture<String>()
            guard.locked(target.workspaceId) {
                content.nonDeletedCounts(target.workspaceId) shouldBe emptyMap<String, Int>()
                CompletableFuture
                    .supplyAsync {
                        shouldThrow<DatapipelinesException> {
                            writer.locked(target) { error("An inactive write reached its first insert") }
                        }.code
                    }.whenComplete { code, failure ->
                        if (failure == null) started.complete(code) else started.completeExceptionally(failure)
                    }
                val owner = context.getBean(org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate::class.java).jdbcTemplate
                awaitBlockedPeer(checkNotNull(owner.queryForObject("SELECT pg_backend_pid()", Int::class.java)))
                workspaces.softDelete(target.workspaceId) shouldBe true
                emptyList()
            }
            started.get(15, TimeUnit.SECONDS) shouldBe "workspace.not_found"
            content.nonDeletedCounts(target.workspaceId) shouldBe emptyMap<String, Int>()
        }
    }

    private fun awaitBlockedPeer(holder: Int) {
        val sql = "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        val probe = JdbcTemplate(source)
        while (System.nanoTime() < deadline) {
            if (probe.queryForObject(sql, Boolean::class.java, holder) == true) return
            Thread.sleep(20)
        }
        error("The design transaction did not block workspace deletion")
    }

    @Test
    fun `only one competing editor can replace a committed working hash`() {
        competingSave(DesignKind.PAGE) { route -> PagesAuthorityFixtures.staticPage("/$route") }
    }

    @Test
    fun `a competing shape edit cannot replace the winning draft or advance its revision`() {
        competingSave(DesignKind.SHAPE) { label ->
            """
            {"name":"Entry","fields":[{"id":"question","label":"$label","type":"STRING","nullable":false}],
             "projections":{"public":["question"],"editor":["question"]}}
            """.trimIndent().toByteArray()
        }
    }

    private fun competingSave(
        kind: DesignKind,
        body: (String) -> ByteArray,
    ) {
        val id = UUID.randomUUID()
        val target = address.copy(workspaceId = id, kind = kind)
        val ctx = PagesAuthorityFixtures.context(DesignOperation.SAVE, BodyOrigin.SUBMITTED).copy(workspaceId = id.toString(), kind = kind)

        fun candidate(value: String) = Pages.compiler().compile(body(value), ctx) as CompileResult.Compiled
        val first = candidate("before")
        val winner = candidate("one")
        val stale = candidate("two")
        val peer = source.connection
        try {
            peer.autoCommit = false
            val initial = PostgresDesignRepository(peer, admissionFor(id), authoring = true)
            peer.prepareStatement("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Design competition')").use {
                it.setObject(1, id)
                it.setString(2, "design-$id")
                it.executeUpdate()
            }
            initial.saveDraft(target, first, null, actor)
            peer.commit()
            initial.saveDraft(target, winner, first.design.digest, actor)
            val competing =
                CompletableFuture.supplyAsync {
                    source.connection.use { other ->
                        other.autoCommit = false
                        val store = PostgresDesignRepository(other, admissionFor(id), authoring = true)
                        try {
                            store.saveDraft(target, stale, first.design.digest, actor)
                            other.commit()
                            "committed"
                        } catch (problem: DatapipelinesException) {
                            other.rollback()
                            problem.code
                        }
                    }
                }
            try {
                awaitBlockedWriter(peer)
            } finally {
                peer.commit()
            }
            competing.get(15, TimeUnit.SECONDS) shouldBe if (kind == DesignKind.PAGE) "page.conflict" else "shape.conflict"
            checkWinner(target, winner)
        } finally {
            peer.rollback()
            peer.close()
        }
    }

    private fun checkWinner(
        target: DesignAddress,
        winner: CompileResult.Compiled,
    ) {
        source.connection.use { other ->
            val store = PostgresDesignRepository(other, admissionFor(target.workspaceId), authoring = false)
            val after = requireNotNull(store.find(target, 1))
            after.digest shouldBe winner.design.digest
            after.head.revision shouldBe 2L
            val family = if (target.kind == DesignKind.PAGE) "pages" else "shapes"
            context.getBean(WorkspaceContentCheck::class.java).nonDeletedCounts(target.workspaceId)[family] shouldBe 1
        }
    }

    private fun awaitBlockedWriter(owner: java.sql.Connection) {
        val sql = "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)))"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        owner.createStatement().use { statement ->
            while (System.nanoTime() < deadline) {
                val waiting = statement.executeQuery(sql).use { it.next() && it.getBoolean(1) }
                if (waiting) return
                Thread.sleep(20)
            }
        }
        error("The second editor never waited on the first")
    }

    @Test
    fun `draft replacement compares the locked digest and persists the compiled snapshot as a unit`() {
        val first = compile(PagesAuthorityFixtures.FAQ_PAGE)
        val second =
            compile(
                PagesAuthorityFixtures.FAQ_PAGE
                    .decodeToString()
                    .replace("Synthetic answer", "Updated answer")
                    .toByteArray(),
            )
        isolated { store ->
            store.saveDraft(address, first, null, actor).revision shouldBe 1L
            val initial = requireNotNull(store.find(address, 1))
            initial.schemaFormat shouldBe 2
            initial.pins shouldBe first.pins
            initial.canonical.contentEquals(first.design.canonical) shouldBe true
            store.saveDraft(address, first, initial.digest, actor) shouldBe initial.head
            store.saveDraft(address, second, initial.digest, actor).revision shouldBe 2L
            shouldThrow<DatapipelinesException> { store.saveDraft(address, first, initial.digest, actor) }.code shouldBe "page.conflict"
            val after = requireNotNull(store.find(address, 1))
            after.digest shouldBe second.design.digest
            after.head.revision shouldBe 2L
            after.canonical.contentEquals(second.design.canonical) shouldBe true
            store.find(address.copy(workspaceId = UUID.randomUUID()), 1) shouldBe null
        }
    }

    @Test
    fun `release preserves bytes and stale revisions cannot switch even to the selected release`() {
        val design = compile(PagesAuthorityFixtures.staticPage("/private"))
        isolated { store ->
            store.saveDraft(address, design, null, actor)
            val draft = requireNotNull(store.find(address, 1))
            draft.schemaFormat shouldBe 1
            val expected = ExpectedDesign(1, draft.digest, draft.head.revision)
            val released = store.transition(address, expected, DesignTransition.RELEASE, actor)
            released.currentVersion shouldBe 1
            released.revision shouldBe 2L
            shouldThrow<DatapipelinesException> { store.transition(address, expected, DesignTransition.SWITCH, actor) }.code shouldBe
                "page.conflict"
            val fresh = expected.copy(revision = released.revision)
            store.transition(address, fresh, DesignTransition.SWITCH, actor) shouldBe released
            val discarded = store.transition(address, fresh, DesignTransition.DISCARD, actor)
            discarded.currentVersion shouldBe null
            store.find(address, 1)?.status shouldBe DesignStatus.DISCARDED
            val restored = store.transition(address, expected.copy(revision = discarded.revision), DesignTransition.RESTORE, actor)
            restored.currentVersion shouldBe 1
            store.saveDraft(address, design, null, actor)
            val next = requireNotNull(store.find(address, 2))
            val purge = ExpectedDesign(2, next.digest, next.head.revision)
            store.transition(address, purge, DesignTransition.PURGE, actor).currentVersion shouldBe 1
            store.find(address, 2) shouldBe null
            requireNotNull(store.find(address, 1)).canonical.contentEquals(draft.canonical) shouldBe true
        }
    }

    @Test
    fun `a held workspace refuses deletion and both first writes with only the configured guard wait`() {
        val target = newWorkspace()
        val reader = context.getBean(WorkspaceContentCheck::class.java)
        val actor = admin
        source.connection.use { peer ->
            peer.autoCommit = false
            try {
                holdWorkspace(peer, target.workspaceId)
                assertBusy("workspace.write.busy") { service.delete(actor, "design-${target.workspaceId}") }
                assertBusy("page.release.busy") { firstSave(target) }
                assertBusy("shape.release.busy") { writer.locked(target.copy(kind = DesignKind.SHAPE)) { error("entered") } }
                reader.nonDeletedCounts(target.workspaceId) shouldBe emptyMap<String, Int>()
            } finally {
                peer.rollback()
            }
        }
        firstSave(target)
        reader.nonDeletedCounts(target.workspaceId) shouldBe mapOf("pages" to 1)
        val empty = newWorkspace()
        service.delete(actor, "design-${empty.workspaceId}")
    }

    @Test
    fun `a fleet change excludes both writers until the operator transaction ends`() {
        val target = newWorkspace()
        val reader = context.getBean(WorkspaceContentCheck::class.java)
        source.connection.use { peer ->
            peer.autoCommit = false
            try {
                peer.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(${DesignFleetFence.KEY})") }
                assertBusy("page.release.busy") { firstSave(target) }
                assertBusy("shape.release.busy") { writer.locked(target.copy(kind = DesignKind.SHAPE)) { error("entered") } }
                reader.nonDeletedCounts(target.workspaceId) shouldBe emptyMap<String, Int>()
            } finally {
                peer.rollback()
            }
        }
        firstSave(target)
        reader.nonDeletedCounts(target.workspaceId) shouldBe mapOf("pages" to 1)
    }

    @Test
    fun `a change ordered after a real first save must inspect the newly committed requirement`() {
        val target = newWorkspace()
        val editor = context.getBean(DesignCommands::class.java)
        val body = PagesAuthorityFixtures.staticPage("/writer-first")
        val edit = DesignEdit(target, admin.userId, null)
        val change =
            writer.locked(target) { db ->
                val saved = editor.save(edit, body)
                val owner =
                    db.createStatement().use { sql ->
                        sql.executeQuery("SELECT pg_backend_pid()").use {
                            it.next() shouldBe true
                            it.getInt(1)
                        }
                    }
                val pending = CompletableFuture.supplyAsync { inspectAfterFence(target, saved.revision) }
                awaitBlockedPeer(owner)
                pending
            }
        change.get(15, TimeUnit.SECONDS) shouldBe "page.incompatible"
        val fresh = JdbcTemplate(source)
        val query = "SELECT body_hash FROM page_versions WHERE workspace_id=? AND object_id=? AND version=1"
        val digest = requireNotNull(fresh.queryForObject(query, String::class.java, target.workspaceId, target.id))
        editor.save(edit.copy(expectedDigest = digest), body).revision shouldBe 1L
    }

    private fun inspectAfterFence(
        target: DesignAddress,
        revision: Long,
    ): String =
        source.connection.use { peer ->
            peer.autoCommit = false
            try {
                peer.createStatement().use { sql ->
                    sql.execute("SET LOCAL lock_timeout = '10s'")
                    sql.execute("SELECT pg_advisory_xact_lock(${DesignFleetFence.KEY})")
                }
                val stock = context.getBean(DesignCompatibility::class.java)
                val store = PostgresDesignRepository(peer, stock, authoring = true)
                val draft = requireNotNull(store.find(target, 1))
                draft.head.revision shouldBe revision
                draft.status shouldBe DesignStatus.DRAFT
                stock.change(draft, DesignTransition.RELEASE, null)
                val missing =
                    shouldThrow<DatapipelinesException> {
                        narrowerFleet().change(draft, DesignTransition.RELEASE, null)
                    }
                missing.message.orEmpty().contains("heading@1") shouldBe true
                missing.code
            } finally {
                peer.rollback()
            }
        }

    private fun narrowerFleet() =
        DesignCompatibility(
            PagesCapabilities.decode(
                """{"catalogIds":["single-column@1"],"schemas":{"page":[1,1]},"writers":{"page":[1,1]}}""".toByteArray(),
            ),
        )

    @Test
    fun `the checked deployment admits a static draft and a narrower peer rejects its catalog before identity insertion`() {
        val target = newWorkspace()
        val candidate = compile(PagesAuthorityFixtures.staticPage("/compatible"), target.workspaceId)
        val stock = context.getBean(DesignCompatibility::class.java)
        val peer = narrowerFleet()
        val refusal =
            shouldThrow<DatapipelinesException> {
                writer.locked(target) { db ->
                    PostgresDesignRepository(db, peer, authoring = true).saveDraft(target, candidate, null, actor)
                }
            }
        refusal.code shouldBe "page.incompatible"
        refusal.message.orEmpty().contains("heading@1") shouldBe true
        context.getBean(WorkspaceContentCheck::class.java).nonDeletedCounts(target.workspaceId) shouldBe emptyMap<String, Int>()
        writer.locked(target) { db ->
            PostgresDesignRepository(db, stock, authoring = true).saveDraft(target, candidate, null, actor)
        }
        context.getBean(WorkspaceContentCheck::class.java).nonDeletedCounts(target.workspaceId) shouldBe mapOf("pages" to 1)
    }

    @Test
    fun `authoring startup counts draft designs while released and staged copies remain eligible`() {
        val page = newWorkspace()
        admin.userId shouldBe actor
        val drafts = context.getBean(co.datapipelines.web.config.DesignDraftInventory::class.java)
        val before = drafts.read().mapValues { it.value.size }
        firstSave(page)
        val jdbc = JdbcTemplate(source)
        val key = page.workspaceId
        try {
            for (kind in listOf("page", "shape")) {
                stage(jdbc, key, kind, "Isolated", 1)
            }
            drafts.read().mapValues { it.value.size } shouldBe before + ("page" to before.getValue("page") + 1)
            writer.locked(page) { db ->
                val store = PostgresDesignRepository(db, admissionFor(key), authoring = true)
                val draft = requireNotNull(store.find(page, 1))
                val expected = ExpectedDesign(1, draft.digest, draft.head.revision)
                store.transition(page, expected, DesignTransition.RELEASE, actor)
            }
            drafts.read().mapValues { it.value.size } shouldBe before
        } finally {
            jdbc.update("DELETE FROM promotion_staged_version WHERE workspace_id = ?", key)
        }
    }

    private fun holdWorkspace(
        peer: Connection,
        workspaceId: UUID,
    ) {
        peer.prepareStatement("SELECT id FROM workspaces WHERE id = ? FOR NO KEY UPDATE").use {
            it.setObject(1, workspaceId)
            it.executeQuery().use { rows -> rows.next() shouldBe true }
        }
    }

    @Test
    fun `a held workspace refuses each release service and the original draft can be released after unlock`() {
        val editor = context.getBean(DesignCommands::class.java)
        for (kind in DesignKind.entries) {
            val target = newWorkspace().copy(kind = kind)
            val body =
                if (kind == DesignKind.PAGE) {
                    PagesAuthorityFixtures.staticPage("/held")
                } else {
                    """
                    {"name":"First","fields":[{"id":"label","label":"Label","type":"STRING","nullable":false}],
                     "projections":{"public":["label"],"editor":["label"]}}
                    """.trimIndent().toByteArray()
                }
            val draft = editor.save(DesignEdit(target, actor, null), body)

            fun version() =
                source.connection.use { db ->
                    requireNotNull(PostgresDesignRepository(db, admissionFor(target.workspaceId), true).find(target, 1))
                }
            val expected = ExpectedDesign(1, version().digest, draft.revision)

            fun release() =
                if (kind == DesignKind.PAGE) {
                    PageReleaseService(editor).release(target.workspaceId, target.id, expected, actor)
                } else {
                    ShapeReleaseService(editor).release(target.workspaceId, target.id, expected, actor)
                }
            source.connection.use { peer ->
                peer.autoCommit = false
                try {
                    holdWorkspace(peer, target.workspaceId)
                    assertBusy(if (kind == DesignKind.PAGE) "page.release.busy" else "shape.release.busy") { release() }
                    version().head shouldBe draft
                    version().status shouldBe DesignStatus.DRAFT
                } finally {
                    peer.rollback()
                }
            }
            release().currentVersion shouldBe 1
            version().status shouldBe DesignStatus.RELEASED
        }
    }

    private fun assertBusy(
        expected: String,
        block: () -> Unit,
    ) {
        val refusal = shouldThrow<DatapipelinesException> { block() }
        refusal.code shouldBe expected
        refusal.message shouldBe WriterBusy.MESSAGE
        refusal.details.keys shouldBe setOf(WriterBusy.DETAIL_LOCK_WAIT_SECONDS)
        (refusal.details[WriterBusy.DETAIL_LOCK_WAIT_SECONDS] as Int > 0) shouldBe true
    }

    @Test
    fun `retained and ordinary keys count once and a staged shape alone preserves the workspace`() {
        val target = newWorkspace()
        val counts = context.getBean(WorkspaceContentCheck::class.java)
        val sql = JdbcTemplate(source)
        val id = target.workspaceId
        val principal = admin
        stage(sql, id, "shape", "FaqEntry", 1)
        stage(sql, id, "shape", "FaqEntry", 2)
        counts.nonDeletedCounts(id) shouldBe mapOf("shapes" to 1)
        val refusal = shouldThrow<WorkspaceInUseException> { service.delete(principal, "design-$id") }
        refusal.details["counts"] shouldBe mapOf("shapes" to 1)
        firstSave(target)
        stage(sql, id, "page", "About", 2)
        counts.nonDeletedCounts(id) shouldBe mapOf("pages" to 1, "shapes" to 1)
        stage(sql, id, "page", "Questions", 1)
        counts.nonDeletedCounts(id) shouldBe mapOf("pages" to 2, "shapes" to 1)
    }

    @Test
    fun `page references hide working and staged addresses but still block lifecycle changes`() {
        val target = newWorkspace()
        val key = target.workspaceId
        val sql = JdbcTemplate(source)
        val open = DesignPinLookup(sql, true) { ReadLens.Everything }
        val closed = DesignPinLookup(sql, false) { ReadLens.Everything }
        val limited = DesignPinLookup(sql, true) { ReadLens.NOTHING }
        val evidence = PageBlockers(listOf(PageVersionPin(target.id, 1)))
        val concealed = PageBlockers(concealed = true)
        val pins = """[{"family":"pipeline","name":"reports/public","version":7}]"""
        admin.userId shouldBe actor
        firstSave(target)
        open.pins(key, "reports/public", null) shouldBe PageBlockers()
        sql.update("UPDATE page_versions SET pins_json=?::jsonb WHERE workspace_id=?", pins, key) shouldBe 1
        open.pins(key, "reports/public", 7) shouldBe evidence
        closed.pins(key, "reports/public", 7) shouldBe concealed
        open.pins(key, "reports/public", 8) shouldBe PageBlockers()
        open.pins(key, "reports/public", null) shouldBe evidence
        open.pins(UUID.randomUUID(), "reports/public", 7) shouldBe PageBlockers()
        sql.update("UPDATE page_versions SET status='RELEASED',released_at=now(),released_by=? WHERE workspace_id=?", actor, key) shouldBe 1
        closed.pins(key, "reports/public", 7) shouldBe evidence
        limited.pins(key, "reports/public", 7) shouldBe concealed
        stage(sql, key, "page", "Elsewhere", 2)
        val stagedPins = pins.replace("public", "confined")
        sql.update("UPDATE promotion_staged_version SET pins_json=?::jsonb WHERE workspace_id=?", stagedPins, key) shouldBe 1
        open.pins(key, "reports/confined", 7) shouldBe concealed
        open.pins(key, "reports/confined", 8) shouldBe PageBlockers()
        open.pins(key, "reports/confined", null) shouldBe concealed
    }

    @Test
    fun `1349 P-11 - a site grant pinning a pipeline blocks it, concealed without site manage authority and exact with it`() {
        val target = newWorkspace()
        val key = target.workspaceId
        val sql = JdbcTemplate(source)
        val site = UUID.randomUUID()
        val shape = UUID.randomUUID()
        val grant = UUID.randomUUID()
        sql.update("INSERT INTO shapes(id, workspace_id, name, next_version) VALUES (?, ?, 'Grant', 2)", shape, key) shouldBe 1
        sql.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, pins_json, " +
                "requirements_json, created_by, released_at, released_by) VALUES (?, ?, 1, 'RELEASED', 1, '{}'::jsonb, ?, '[]'::jsonb, " +
                "'[]'::jsonb, ?, now(), ?)",
            key,
            shape,
            "b".repeat(64),
            actor,
            actor,
        ) shouldBe 1
        sql.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, 'granted', false, 1, '{}'::jsonb, '{}'::jsonb)",
            site,
            key,
        ) shouldBe 1
        sql.update(
            "INSERT INTO site_exposure_grants VALUES (?, ?, ?, '[]', NULL, ?, 1, '[]', ?::jsonb, '{}', 'anonymous', false, 1)",
            key,
            site,
            grant,
            shape,
            """{"family":"pipeline","name":"reports/granted","version":3}""",
        ) shouldBe 1
        val hidden = DesignPinLookup(sql, true) { ReadLens.Everything }
        val manager = DesignPinLookup(sql, true, { it == key }) { ReadLens.Everything }
        val concealed = PageBlockers(concealed = true)
        hidden.pins(key, "reports/granted", 3) shouldBe concealed
        hidden.pins(key, "reports/granted", null) shouldBe concealed
        hidden.pins(key, "reports/granted", 4) shouldBe PageBlockers()
        hidden.pins(key, "reports/other", null) shouldBe PageBlockers()
        manager.pins(key, "reports/granted", 3) shouldBe PageBlockers(siteGrants = listOf(SiteGrantPin(site, grant)))
        manager.pins(UUID.randomUUID(), "reports/granted", 3) shouldBe PageBlockers()
    }

    private fun stage(
        jdbc: JdbcTemplate,
        workspace: UUID,
        family: String,
        name: String,
        version: Int,
    ) {
        val operation = UUID.randomUUID()
        val digest = "a".repeat(64)
        jdbc.update(
            """
            INSERT INTO promotion_receive(workspace_id, operation_id, peer_actor_id, peer_key_id, target_deployment, plan_sha256)
            VALUES (?, ?, ?, 'synthetic-peer', 'local-test', ?)
            """.trimIndent(),
            workspace,
            operation,
            actor,
            digest,
        )
        jdbc.update(
            """
            INSERT INTO promotion_receipt(workspace_id, operation_id, step_id, family, format_version, payload_sha256, receipt_bytes)
            VALUES (?, ?, 1, ?, 1, ?, ?)
            """.trimIndent(),
            workspace,
            operation,
            family,
            digest,
            byteArrayOf(1),
        )
        jdbc.update(
            """
            INSERT INTO promotion_staged_version(
                workspace_id, family, canonical_identity, logical_name, display_name, version, portable_bytes, body_hash,
                format_version, pins_json, local_requirements_json, impact_facts_json, source_operation_id, source_step_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, '[]', '[]', '{}', ?, 1)
            """.trimIndent(),
            workspace,
            family,
            LogicalObjectKey(listOf(name)).encode(),
            name,
            name,
            version,
            byteArrayOf(1),
            digest,
            operation,
        )
    }
}
