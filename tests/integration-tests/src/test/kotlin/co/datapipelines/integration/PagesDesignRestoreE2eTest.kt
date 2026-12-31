package co.datapipelines.integration

import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignRefusal
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PagesAdmissionAcquireResult
import co.datapipelines.application.pages.PagesExecutionAdmission
import co.datapipelines.application.pages.PagesExecutionAdmissionHandle
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.application.pages.SelectionCommand
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DesignPromotableFamily
import co.datapipelines.application.promotion.DesignTransferStorage
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PipelineParameter
import co.datapipelines.pages.PortableDesign
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProjectedRows
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SourceReader
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineReleaseService
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.PlannedRelease
import co.datapipelines.web.pipelines.PromotableFamilyStepPort
import co.datapipelines.web.pipelines.PromotionStagingValidation
import co.datapipelines.web.pipelines.PromotionStepFamilies
import co.datapipelines.web.pipelines.PromotionStepPayloads
import co.datapipelines.web.pipelines.PromotionStepPort
import co.datapipelines.web.pipelines.PromotionStepShape
import co.datapipelines.web.pipelines.StepItem
import co.datapipelines.web.pipelines.StepPinKey
import co.datapipelines.web.ui.PipelineLifecycleDialogModel
import co.datapipelines.web.ui.pages.SampleDocuments
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.spyk
import io.mockk.verify
import io.restassured.RestAssured.given
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Every verification reads committed versions on a separate connection from the command. */
class PagesDesignRestoreE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext
    private val actor by lazy {
        val id = UUID.randomUUID()
        val email = "$id@example.invalid"
        SharedE2e.insertHumanUser(
            jdbc = jdbc,
            id = id,
            email = email,
            displayName = "Restore",
            provider = "test",
            providerSubject = id.toString(),
            isActive = true,
            isAdmin = true,
        )
        id
    }
    private val source get() = context.getBean("dataSource", DataSource::class.java)
    private val jdbc get() = JdbcTemplate(source)
    private val admission get() = context.getBean(DesignCompatibility::class.java)

    private fun workspace(): UUID {
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Restore')", id, "restore-$id") shouldBe 1
        return id
    }

    private fun commands(
        reader: SourceReader = ClosedDesignReader(),
        limits: DesignLimits = DesignLimits(),
    ): DesignCommands {
        val compilation =
            DesignCompilation(
                Pages.compiler(),
                context.getBean(PipelineRepository::class.java),
                reader,
                limits,
                PagesPresentations.productionDefault(null),
                coordinator = if (reader is ClosedDesignReader) null else PagesReadCoordinator(reader, admittingProbe()),
            )
        return DesignCommands(
            context.getBean(DesignWriter::class.java),
            compilation,
            admission,
            true,
            ProtectedSelectionPort { SelectionDecision.Allowed },
        )
    }

    private fun admittingProbe(): PagesExecutionAdmission =
        PagesExecutionAdmission { scope ->
            PagesAdmissionAcquireResult.Admitted(
                object : PagesExecutionAdmissionHandle {
                    override val admissionId: String = "restore-probe"
                    override val deadlineNanos: Long = scope.deadlineNanos

                    override fun isCurrent(): Boolean = true

                    override fun close() = Unit
                },
            )
        }

    private fun release(
        commands: DesignCommands,
        workspace: UUID,
        kind: DesignKind,
        body: ByteArray,
    ): DesignAddress {
        val address = DesignAddress(workspace, kind, UUID.randomUUID())
        commands.save(DesignEdit(address, actor, null), body)
        val expected = expected(address)
        when (kind) {
            DesignKind.PAGE -> PageReleaseService(commands).release(workspace, address.id, expected, actor)
            DesignKind.SHAPE -> ShapeReleaseService(commands).release(workspace, address.id, expected, actor)
        }
        read(address).status shouldBe DesignStatus.RELEASED
        return address
    }

    private fun read(address: DesignAddress) =
        source.connection.use {
            requireNotNull(PostgresDesignRepository(it, admission, true).find(address, 1))
        }

    private fun expected(address: DesignAddress) = read(address).let { ExpectedDesign(1, it.digest, it.head.revision) }

    private fun snapshot(address: DesignAddress): String {
        val table = if (address.kind == DesignKind.PAGE) "page" else "shape"
        return requireNotNull(
            jdbc.queryForObject(
                """
                SELECT jsonb_build_array(to_jsonb(h), (SELECT jsonb_agg(to_jsonb(v) ORDER BY v.version)
                    FROM ${table}_versions v WHERE v.workspace_id=h.workspace_id AND v.object_id=h.id))::text
                FROM ${table}s h
                WHERE h.workspace_id=? AND h.id=?
                """.trimIndent(),
                String::class.java,
                address.workspaceId,
                address.id,
            ),
        )
    }

    private fun refuse(
        commands: DesignCommands,
        address: DesignAddress,
        request: ExpectedDesign,
        code: String,
        status: Int,
    ) {
        val before = snapshot(address)
        val failure =
            shouldThrow<DatapipelinesException> {
                selection(commands).commit(SelectionCommand(address, DesignTransition.RESTORE, request, actor))
            }
        failure.code shouldBe code
        PagesErrorCodes.status(failure.code) shouldBe status
        snapshot(address) shouldBe before
    }

    private fun discardPinnedShape(
        commands: DesignCommands,
        shape: DesignAddress,
    ) {
        val before = snapshot(shape)
        val request = SelectionCommand(shape, DesignTransition.DISCARD, expected(shape), actor)
        val refusal = shouldThrow<DatapipelinesException> { selection(commands).commit(request) }
        refusal.code shouldBe "shape.conflict"
        snapshot(shape) shouldBe before
        jdbc.update(
            """
            UPDATE shape_versions SET status='DISCARDED', discarded_at=now(), discarded_by=?
            WHERE workspace_id=? AND object_id=? AND version=1 AND status='RELEASED'
            """.trimIndent(),
            actor,
            shape.workspaceId,
            shape.id,
        ) shouldBe 1
        read(shape).status shouldBe DesignStatus.DISCARDED
    }

    private fun discard(
        commands: DesignCommands,
        address: DesignAddress,
    ) {
        selection(commands).commit(SelectionCommand(address, DesignTransition.DISCARD, expected(address), actor))
        read(address).status shouldBe DesignStatus.DISCARDED
    }

    private fun restore(
        commands: DesignCommands,
        address: DesignAddress,
        request: ExpectedDesign = expected(address),
    ) {
        selection(commands).commit(SelectionCommand(address, DesignTransition.RESTORE, request, actor))
        read(address).status shouldBe DesignStatus.RELEASED
    }

    @Test
    fun `restore of a discarded page requires its exact shape to be restored first`() {
        val commands = commands()
        val workspace = workspace()
        val shape = release(commands, workspace, DesignKind.SHAPE, shapeBody)
        val page = release(commands, workspace, DesignKind.PAGE, PagesAuthorityFixtures.FAQ_PAGE)
        discard(commands, page)
        discardPinnedShape(commands, shape)
        val request = expected(page)
        refuse(commands, page, request, "page.incompatible", 409)
        read(page).status shouldBe DesignStatus.DISCARDED
        restore(commands, shape)
        restore(commands, page, request)
    }

    @Test
    fun `idempotent restore of an already released page still checks the shape`() {
        val commands = commands()
        val workspace = workspace()
        val shape = release(commands, workspace, DesignKind.SHAPE, shapeBody)
        val page = release(commands, workspace, DesignKind.PAGE, PagesAuthorityFixtures.FAQ_PAGE)
        val before = snapshot(page)
        restore(commands, page)
        snapshot(page) shouldBe before
        discardPinnedShape(commands, shape)
        refuse(commands, page, expected(page), "page.incompatible", 409)
        read(page).status shouldBe DesignStatus.RELEASED
    }

    @Test
    fun `restore checks the stored byte ceiling for each kind and status`() {
        val ordinary = commands()
        val narrow = commands(limits = DesignLimits(maxDesignBytes = 64))
        for (kind in listOf(DesignKind.SHAPE, DesignKind.PAGE)) {
            for (discarded in listOf(true, false)) {
                withClue("$kind " + if (discarded) "discarded" else "already released") {
                    val bytes = if (kind == DesignKind.PAGE) PagesAuthorityFixtures.staticPage("/test") else shapeBody
                    val address = release(ordinary, workspace(), kind, bytes)
                    if (discarded) discard(ordinary, address)
                    val request = expected(address)
                    refuse(narrow, address, request, "page.limit_exceeded", 413)
                    read(address).status shouldBe if (discarded) DesignStatus.DISCARDED else DesignStatus.RELEASED
                    restore(ordinary, address, request)
                }
            }
        }
    }

    private fun seedPipeline(
        workspace: UUID,
        name: String,
        initial: CreateLifecycle = CreateLifecycle.RELEASED,
    ): UUID {
        val template = "$name.sql"
        val id = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by)
            VALUES (?, ?, 'Restore', '', 1, ?, ?)
            """.trimIndent(),
            id,
            template,
            workspace,
            actor,
        ) shouldBe 1
        jdbc.update(
            """
            INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json,
                body, body_hash, status, created_by, released_by, released_at)
            VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, 'SELECT 1', 'restore-hash', 'RELEASED', ?, ?, NOW())
            """.trimIndent(),
            id,
            actor,
            actor,
        ) shouldBe 1
        val pipeline = NewPipeline(UUID.randomUUID(), name, "Read", "", actor)
        val body =
            """
            {"schema_version":1,"name":"$name","display_name":"Read","description":"",
             "nodes":[{"id":"n1","type":"DQL","source":"tempdb","template":{"id":"$template","version":1}}]}
            """.trimIndent()
        context
            .getBean(
                PipelineRepository::class.java,
            ).create(workspace, pipeline, body, actor, initial, WriteSurface.SESSION)
        return pipeline.id
    }

    private enum class Removal { DISCARD, VERSION, ENTITY, BY_HASH, DIRECT_HASH }

    @Nested
    inner class PrivateLifecycle {
        private fun remove(
            mode: Removal,
            scope: UUID,
            id: UUID,
        ) {
            val draft = context.getBean(PipelineRepository::class.java).findDraftDetail(scope, id)
            when (mode) {
                Removal.DISCARD -> lifecycle.discardVersion(scope, id, 1, actor)
                Removal.VERSION -> lifecycle.purgeVersion(scope, id, 1)
                Removal.ENTITY -> lifecycle.purgeEntity(scope, id)
                Removal.BY_HASH -> lifecycle.purge(scope, id, checkNotNull(draft).bodyHash)
                Removal.DIRECT_HASH -> context.getBean(PipelineReleaseService::class.java).purge(scope, id, checkNotNull(draft).bodyHash)
            }
        }

        private fun dialogBlocked(
            mode: Removal,
            scope: UUID,
            id: UUID,
        ): Boolean {
            val model = context.getBean(PipelineLifecycleDialogModel::class.java)
            return when (mode) {
                Removal.DISCARD -> {
                    val method = model.javaClass.methods.single { it.name == "discard" }
                    val viewer = method.parameterTypes.single { it.name == "co.datapipelines.scheduler.TargetViewer" }
                    val companion = viewer.getField("Companion").get(null)
                    val all = companion.javaClass.getMethod("getEVERYONE").invoke(companion)
                    (method.invoke(model, scope, id, 1, all, false) as PipelineLifecycleDialogModel.DiscardDialog).blocked
                }

                Removal.ENTITY -> {
                    model.purgeEntity(scope, id).blocked
                }

                else -> {
                    model.purge(scope, id, 1).blocked
                }
            }
        }

        private fun asAuthor(
            scope: UUID,
            block: () -> Unit,
        ) {
            // Security and scheduler types are runtime dependencies of the assembled web peer.
            val holder = Class.forName("org.springframework.security.core.context.SecurityContextHolder")
            val security = Class.forName("org.springframework.security.core.context.SecurityContext")
            val token = Class.forName("org.springframework.security.authentication.UsernamePasswordAuthenticationToken")
            val previous = holder.getMethod("getContext").invoke(null)
            val principal =
                AuthenticatedPrincipal(
                    actor,
                    "$actor@example.invalid",
                    "Restore",
                    AuthMethod.OIDC,
                    workspace = WorkspaceContext(scope, "restore-$scope", superAdmin = true),
                    superAdmin = true,
                )
            val active = holder.getMethod("createEmptyContext").invoke(null)
            val auth =
                token
                    .getConstructor(
                        Any::class.java,
                        Any::class.java,
                        Collection::class.java,
                    ).newInstance(principal, null, emptyList<Any>())
            security.getMethod("setAuthentication", Class.forName("org.springframework.security.core.Authentication")).invoke(active, auth)
            val setContext = holder.getMethod("setContext", security)
            try {
                setContext.invoke(null, active)
                block()
            } finally {
                setContext.invoke(null, previous)
            }
        }

        @Test
        fun `both lifecycle services recheck private page pins after a clear dialog and hide concealed addresses`() {
            for (mode in Removal.entries) {
                val scope = workspace()
                val initial = if (mode == Removal.DISCARD) CreateLifecycle.RELEASED else CreateLifecycle.DRAFT
                val id = seedPipeline(scope, "protected", initial)
                val repository = context.getBean(PipelineRepository::class.java)
                val baseline = requireNotNull(repository.findVersionDetail(scope, id, 1))
                asAuthor(scope) { dialogBlocked(mode, scope, id) shouldBe false }
                val page = DesignAddress(scope, DesignKind.PAGE, UUID.randomUUID())
                val editor = commands()
                editor.save(DesignEdit(page, actor, null), PagesAuthorityFixtures.staticPage("/control"))
                // A working draft can outlive the admission rule that originally supplied its pins.
                val pins = """[{"family":"pipeline","name":"protected","version":1}]"""
                jdbc.update("UPDATE page_versions SET pins_json=?::jsonb WHERE object_id=?", pins, page.id) shouldBe 1
                val original = snapshot(page)
                asAuthor(scope) {
                    dialogBlocked(mode, scope, id) shouldBe true
                    val refusal = shouldThrow<DatapipelinesException> { remove(mode, scope, id) }
                    refusal.code shouldBe "pipeline.version.pinned"
                    refusal.details["referencing_pages"] shouldBe listOf(mapOf("page_id" to page.id.toString(), "version" to 1))
                }
                val opaque = shouldThrow<DatapipelinesException> { remove(mode, scope, id) }
                opaque.code shouldBe "pipeline.version.pinned"
                opaque.details.containsKey("referencing_pages") shouldBe false
                opaque.message?.contains("a protected reference") shouldBe true
                snapshot(page) shouldBe original
                repository.findVersionDetail(scope, id, 1) shouldBe baseline
                jdbc.update("UPDATE page_versions SET pins_json='[]' WHERE object_id=?", page.id) shouldBe 1
                remove(mode, scope, id)
                val after = repository.findVersionDetail(scope, id, 1)
                if (mode == Removal.DISCARD) after?.status?.name shouldBe "DISCARDED" else after shouldBe null
            }
        }

        @Test
        fun `a staged page protects the entire entity without disclosing its address`() {
            val scope = workspace()
            val id = seedPipeline(scope, "private", CreateLifecycle.DRAFT)
            stage(jdbc, scope, "page", "Restricted", 1)
            val pins = """[{"family":"pipeline","name":"private","version":7}]"""
            jdbc.update("UPDATE promotion_staged_version SET pins_json=?::jsonb WHERE workspace_id=?", pins, scope) shouldBe 1
            asAuthor(scope) {
                val dialog = context.getBean(PipelineLifecycleDialogModel::class.java).purgeEntity(scope, id)
                dialog.blocked shouldBe true
                dialog.pageBlockers.visible shouldBe emptyList()
                dialog.toString().contains("Restricted") shouldBe false
                val refusal = shouldThrow<DatapipelinesException> { lifecycle.purgeEntity(scope, id) }
                refusal.code shouldBe "pipeline.version.pinned"
                refusal.details.containsKey("referencing_pages") shouldBe false
                refusal.toString().contains("Restricted") shouldBe false
            }
            jdbc.update("DELETE FROM promotion_staged_version WHERE workspace_id=?", scope) shouldBe 1
            lifecycle.purgeEntity(scope, id)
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

        @Test
        fun `draft shape purge sees private page pins and the exact same command succeeds after unpinning`() {
            val scope = workspace()
            val editor = commands()
            val shape = DesignAddress(scope, DesignKind.SHAPE, UUID.randomUUID())
            editor.save(DesignEdit(shape, actor, null), shapeBody)
            val page = DesignAddress(scope, DesignKind.PAGE, UUID.randomUUID())
            editor.save(DesignEdit(page, actor, null), PagesAuthorityFixtures.staticPage("/retained"))
            val command = SelectionCommand(shape, DesignTransition.PURGE, expected(shape), actor)
            val operations = selection(editor)
            operations.plan(command)
            val pins = """[{"family":"shape","name":"FaqEntry","version":1}]"""
            jdbc.update("UPDATE page_versions SET pins_json=?::jsonb WHERE object_id=?", pins, page.id) shouldBe 1
            val before = snapshot(shape)
            val owner = snapshot(page)
            shouldThrow<DatapipelinesException> { operations.commit(command) }.code shouldBe "shape.conflict"
            snapshot(shape) shouldBe before
            snapshot(page) shouldBe owner
            jdbc.update("UPDATE page_versions SET pins_json='[]' WHERE object_id=?", page.id) shouldBe 1
            operations.commit(command)
            source.connection.use { PostgresDesignRepository(it, admission, true).find(shape, 1) } shouldBe null
        }

        @Test
        fun `dependency removal and new private pins resolve in both commit orders for shapes and pipelines`() {
            for (kind in listOf("shape", "pipeline")) {
                for (pinFirst in listOf(true, false)) {
                    checkRemovalOrder(kind, pinFirst)
                }
            }
        }

        private fun checkRemovalOrder(
            kind: String,
            pinFirst: Boolean,
        ) {
            val scope = workspace()
            val pipeline = seedPipeline(scope, "restore/one")
            val editor = commands(ObservedReader(false, preparing = true))
            val shape = release(editor, scope, DesignKind.SHAPE, shapeBody)
            val page = DesignAddress(scope, DesignKind.PAGE, UUID.randomUUID())
            val body = directory(mapOf("aa" to ("restore/one" to "FaqEntry")), false)
            val request = SelectionCommand(shape, DesignTransition.DISCARD, expected(shape), actor)

            fun remove() {
                if (kind == "pipeline") lifecycle.discardVersion(scope, pipeline, 1, actor) else selection(editor).commit(request)
            }
            val pending =
                context.getBean(DesignWriter::class.java).locked(page) { db ->
                    if (pinFirst) editor.save(DesignEdit(page, actor, null), body) else remove()
                    val owner =
                        db.createStatement().use {
                            it.executeQuery("SELECT pg_backend_pid()").use { row ->
                                check(row.next())
                                row.getInt(1)
                            }
                        }
                    val peer =
                        CompletableFuture.supplyAsync {
                            shouldThrow<DatapipelinesException> {
                                if (pinFirst) remove() else editor.save(DesignEdit(page, actor, null), body)
                            }
                        }
                    awaitDependencyWait(owner)
                    peer
                }
            val refusal = pending.get(15, TimeUnit.SECONDS)
            if (pinFirst) {
                refusal.code shouldBe if (kind == "shape") "shape.conflict" else "pipeline.version.pinned"
                read(page).pins.map { it.family }.toSet() shouldBe setOf("shape", "pipeline")
                read(shape).status shouldBe DesignStatus.RELEASED
                context
                    .getBean(PipelineRepository::class.java)
                    .findVersionDetail(scope, pipeline, 1)
                    ?.status
                    ?.name shouldBe "RELEASED"
            } else {
                refusal.code shouldBe "page.invalid_design"
                if (kind == "pipeline") {
                    val version = context.getBean(PipelineRepository::class.java).findVersionDetail(scope, pipeline, 1)
                    version?.status?.name shouldBe "DISCARDED"
                } else {
                    read(shape).status shouldBe DesignStatus.DISCARDED
                }
                jdbc.queryForObject("SELECT count(*) FROM page_versions WHERE workspace_id=?", Int::class.java, scope) shouldBe 0
            }
        }

        private fun awaitDependencyWait(owner: Int) {
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            val query = "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))"
            while (System.nanoTime() < limit) {
                if (jdbc.queryForObject(query, Boolean::class.java, owner) == true) return
                Thread.sleep(20)
            }
            error("Dependency edit did not wait for the first transaction")
        }
    }

    private class MoneyReader : SourceReader {
        val descriptions = AtomicInteger()
        val reads = AtomicInteger()

        override fun describe(request: DescribeRequest): DescribeOutcome {
            descriptions.incrementAndGet()
            return DescribeOutcome.Described(CallerKind.SQL, emptyList(), emptySet(), columns = null)
        }

        override fun read(request: ReadRequest): ReadOutcome {
            reads.incrementAndGet()
            return ClosedDesignReader().read(request)
        }
    }

    @Nested
    inner class SavedMoneyViews {
        @LocalServerPort
        private var moneyPort: Int = 0

        @Test
        fun `an empty domestic money sample survives authoring and direct ingress before presentation is configured`() {
            val origin = workspace()
            val destination = workspace()
            val reader = MoneyReader()
            val editor = commands(reader)
            val gateway = commands(reader)
            val pipeline = seedPipeline(origin, "shop/prices")
            seedPipeline(destination, "shop/prices")
            val shape = release(editor, origin, DesignKind.SHAPE, pricesShape)
            val pinnedShape = editor.portable(shape, 1)
            acceptDesign(gateway, destination, pinnedShape)
            val page = DesignAddress(origin, DesignKind.PAGE, UUID.randomUUID())
            val saved = editor.save(DesignEdit(page, actor, null), pricesPage)
            val draft = read(page)
            val expectedPins = mapOf("shape" to pinnedShape.digest, "pipeline" to pipelineDigest(origin, pipeline))
            checkMoney(draft, expectedPins, DesignStatus.DRAFT)
            PageReleaseService(editor).release(origin, page.id, ExpectedDesign(1, draft.digest, saved.revision), actor)
            val portable = editor.portable(page, 1)
            checkMoney(read(page), expectedPins, DesignStatus.RELEASED)
            reader.descriptions.get().let { it > 0 } shouldBe true
            reader.reads.get() shouldBe 0
            reader.descriptions.set(0)
            acceptDesign(gateway, destination, portable)
            val id = jdbc.queryForObject("SELECT id FROM pages WHERE workspace_id=? AND name='PriceList'", UUID::class.java, destination)
            val received = DesignAddress(destination, DesignKind.PAGE, requireNotNull(id))
            val landed = read(received)
            checkMoney(landed, expectedPins, DesignStatus.RELEASED)
            landed.digest shouldBe draft.digest
            landed.canonical.contentEquals(draft.canonical) shouldBe true
            reader.descriptions.get().let { it > 0 } shouldBe true
            reader.reads.get() shouldBe 0
            sampleMoney(received, landed.digest, reader)
        }

        private fun pipelineDigest(
            scope: UUID,
            id: UUID,
        ) = requireNotNull(context.getBean(PipelineRepository::class.java).findVersionDetail(scope, id, 1)).bodyHash

        private fun checkMoney(
            stored: DesignVersion,
            digests: Map<String, String>,
            status: DesignStatus,
        ) {
            stored.status shouldBe status
            val mapper = ObjectMapper()
            val body = mapper.readTree(stored.canonical)
            body shouldBe mapper.readTree(pricesPage)
            body.at("/demo/rows/prices").isArray shouldBe true
            body.at("/demo/rows/prices").size() shouldBe 0
            stored.pins.size shouldBe 2
            stored.pins.associate { it.family to it.digest } shouldBe digests
            stored.pins.map { it.version to it.released }.distinct() shouldBe listOf(1 to true)
            stored.requirements.single().path shouldBe "/slots/main/0/props/columns/1/field"
            stored.requirements.single().setting shouldBe "datapipelines.org.currency.code"
        }

        private fun acceptDesign(
            receiver: DesignCommands,
            scope: UUID,
            release: PortableDesign,
        ) {
            val port =
                DesignTransferStorage(
                    release.kind,
                    jdbc,
                    receiver,
                    context.getBean(DesignWriter::class.java),
                    admission,
                ).port
            val owner = OwnerScope.Workspace(scope)
            val request = SaveContext(owner, actor)
            val outcome = port.saveRelease(request, release, release.digest)
            (outcome is SaveOutcome.Added) shouldBe true
            port.setPointerIfNone(owner, requireNotNull(port.resolvePinTarget(owner, release.name)), release.version) shouldBe true
        }

        private fun sampleMoney(
            address: DesignAddress,
            digest: String,
            reader: MoneyReader,
        ) {
            val scope = address.workspaceId
            val viewer = UUID.randomUUID()
            val email = "$viewer@private.test"
            SharedE2e.insertHumanUser(
                jdbc = jdbc,
                id = viewer,
                email = email,
                displayName = "Viewer",
                provider = "test",
                providerSubject = viewer.toString(),
                isActive = true,
                isAdmin = false,
            )
            jdbc.update("INSERT INTO workspace_members (workspace_id,user_id,role) VALUES (?,?,'viewer')", scope, viewer)
            val token = E2eSession.jwt(SharedApp.jwtSecret, viewer.toString(), email, workspace = "restore-$scope")
            val path = "/pages-admin/$scope/pages/${address.id}/sample?version=1&hash=$digest"

            fun get() =
                given()
                    .port(moneyPort)
                    .cookie(E2eSession.COOKIE, token)
                    .redirects()
                    .follow(false)
                    .accept("text/html")
                    .get(path)
            val documents = context.getBean(SampleDocuments::class.java)
            val compilation = context.getBean(DesignCompilation::class.java)
            // One HTTP session, store, authorization and deployment. Replace only the calibration
            // reader and the display setting under test, restoring both before another case runs.
            val live = DesignCompilation::class.java.getDeclaredField("reader").apply { isAccessible = true }
            val setting = SampleDocuments::class.java.getDeclaredField("presentation").apply { isAccessible = true }
            val original = live.get(compilation)
            val saved = documents.presentation
            try {
                reader.descriptions.set(0)
                reader.reads.set(0)
                live.set(compilation, reader)
                setting.set(documents, PagesPresentations.productionDefault(null))
                val refused = get()
                refused.statusCode() shouldBe 409
                refused.asString() shouldContain "This page shows local amounts, and the deployment has no currency configured."
                refused.getHeader("Location") shouldBe null
                reader.reads.get() shouldBe 0
                setting.set(documents, PagesPresentations.productionDefault("USD"))
                val rendered = get()
                rendered.statusCode() shouldBe 200
                rendered.asString() shouldContain "Nothing to show yet."
                rendered.asString() shouldContain "Prices"
                // Validation describes the pinned output on each read and disclosure pass.
                // Only SourceReader.read opens a row stream, including for a release probe.
                (reader.descriptions.get() > 0) shouldBe true
                reader.reads.get() shouldBe 0
            } finally {
                setting.set(documents, saved)
                live.set(compilation, original)
            }
        }

        private val pricesShape =
            """
            {"name":"Prices","fields":[
              {"id":"item","label":"Item","type":"STRING","nullable":false},
              {"id":"amount","label":"Amount","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":0},
              {"id":"fee","label":"Fee","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":0},
              {"id":"cur","label":"Currency","type":"STRING","nullable":true},
              {"id":"hidden","label":"Hidden","type":"BIGDECIMAL","nullable":true,"display":{"money":"local"},"display_scale":0}],
             "projections":{"public":["item","amount","fee","cur"],"editor":["item","amount","fee","cur","hidden"]}}
            """.trimIndent().toByteArray()

        private val pricesPage =
            """
            {"name":"PriceList","site":"shop","route":"/prices","title":"Prices",
             "metadata":{"description":"Our prices","index":true},"layout":"single-column@1","theme":{"preset":"dark"},
             "access_policy":"public-prices",
             "slots":{"main":[{"id":"list","component":"table@1","binding":"prices","props":{"caption":"Prices","columns":[{"field":"item","label":"Item"},{"field":"amount","label":"Amount"}]}}]},
             "parameters":{},
             "bindings":{"prices":{"pipeline":"shop/prices@1","shape":"Prices@1/public","cardinality":"many","required":true,
               "inputs":{},"fields":{"item":"item","amount":"amount","fee":"fee","cur":"cur"}}},"demo":{"inputs":{},"rows":{"prices":[]}}}
            """.trimIndent().toByteArray()
    }

    private val lifecycle get() = context.getBean(PipelineService::class.java)

    private fun discardPipeline(
        workspace: UUID,
        pipeline: UUID,
    ) {
        val outcome =
            shouldThrow<DatapipelinesException> {
                lifecycle.discardVersion(workspace, pipeline, 1, actor)
            }
        outcome.code shouldBe "pipeline.version.pinned"
        jdbc.update(
            """
            UPDATE pipeline_versions SET status='DISCARDED', discarded_at=now(), discarded_by=?
            WHERE pipeline_id=? AND version=1 AND status='RELEASED'
            """.trimIndent(),
            actor,
            pipeline,
        ) shouldBe 1
    }

    private fun directory(
        bindings: Map<String, Pair<String, String>>,
        paged: Boolean,
    ): ByteArray {
        val paging = if (paged) ""","paging":{"size":3,"offset_input":"start","limit_input":"take","order":["rank"]}""" else ""
        val tables =
            bindings.keys.joinToString(",") {
                """{"id":"table_$it","component":"table@1","binding":"$it",
                    "props":{"caption":"Rows","columns":[{"field":"question","label":"Question"}]}}"""
            }
        val definitions =
            bindings.entries.joinToString(",") { (id, pins) ->
                """"$id":{"pipeline":"${pins.first}@1","shape":"${pins.second}@1/public","fields":{"question":"q","answer":"a"},
                    "inputs":{},"cardinality":"many","required":true$paging}"""
            }
        return """
            {"name":"Directory","site":"community","route":"/directory","title":"Directory",
            "metadata":{"description":"Directory","index":true},"layout":"single-column@1",
            "theme":{"preset":"light"},"access_policy":"public-directory","slots":{"main":[$tables]},
            "parameters":{},"bindings":{$definitions}}
            """.trimIndent().toByteArray()
    }

    private class ObservedReader(
        private val closed: Boolean,
        private val preparing: Boolean = false,
    ) : SourceReader {
        var descriptions = 0
            private set
        val offsets = mutableListOf<Long>()

        override fun describe(request: DescribeRequest): DescribeOutcome {
            descriptions++
            if (closed) return ClosedDesignReader().describe(request)
            return DescribeOutcome.Described(
                CallerKind.SQL,
                listOf(PipelineParameter("start", PagesType.INTEGER, false), PipelineParameter("take", PagesType.INTEGER, false)),
                setOf("start", "take"),
                listOf(
                    ColumnFact("q", PagesType.STRING, false),
                    ColumnFact("a", PagesType.STRING, false),
                    ColumnFact("rank", PagesType.INTEGER, false),
                ),
            )
        }

        override fun read(request: ReadRequest): ReadOutcome {
            offsets.add(request.offset)
            check(preparing) { "Restore executed a pipeline" }
            request.purpose shouldBe ReadPurpose.PROBE
            request.rowBound shouldBe 2
            request.order shouldBe listOf("rank")
            request.binds["start"] shouldBe PagesValue.Integral(request.offset)
            request.binds["take"] shouldBe PagesValue.Integral(2)
            val schema =
                listOf(
                    ColumnFact("q", PagesType.STRING, false),
                    ColumnFact("a", PagesType.STRING, false),
                    ColumnFact("rank", PagesType.INTEGER, false),
                )
            return ReadOutcome.Rows(
                schema,
                object : ProjectedRows {
                    private var rank = request.offset

                    override fun next(): Map<String, PagesValue?>? {
                        if (rank >= request.offset + 2) return null
                        rank++
                        return mapOf(
                            "rank" to PagesValue.Integral(rank),
                            "question" to PagesValue.Text("Q"),
                            "answer" to PagesValue.Text("A"),
                        )
                    }

                    override fun close() = Unit
                },
            )
        }
    }

    private fun checkRestore(
        page: DesignAddress,
        expected: ExpectedDesign,
        describes: Int,
        closed: Boolean = false,
        refusal: String? = null,
    ) {
        val reader = ObservedReader(closed)
        val observing = commands(reader)
        if (refusal == null) {
            restore(observing, page, expected)
        } else {
            refuse(observing, page, expected, refusal, if (refusal == "page.unavailable") 503 else 409)
            read(page).status shouldBe DesignStatus.DISCARDED
        }
        reader.descriptions shouldBe describes
        reader.offsets shouldBe emptyList<Long>()
    }

    @Test
    fun `a single discarded pipeline is refused before describing it under either reader`() {
        val workspace = workspace()
        val setup = commands(ObservedReader(false, preparing = true))
        val pipeline = seedPipeline(workspace, "restore/one")
        release(setup, workspace, DesignKind.SHAPE, shapeBody)
        val page = release(setup, workspace, DesignKind.PAGE, directory(mapOf("aa" to ("restore/one" to "FaqEntry")), false))
        discard(setup, page)
        discardPipeline(workspace, pipeline)
        val request = expected(page)
        for (closed in listOf(true, false)) {
            checkRestore(page, request, 0, closed, "page.incompatible")
        }
    }

    @Test
    fun `restored pipeline permits a fresh retry with describe alone even when release probed two slices`() {
        for (paged in listOf(false, true)) {
            withClue("paging=$paged") {
                val workspace = workspace()
                val reader = ObservedReader(false, preparing = true)
                val setup = commands(reader)
                val pipeline = seedPipeline(workspace, "restore/one")
                release(setup, workspace, DesignKind.SHAPE, shapeBody)
                val page = release(setup, workspace, DesignKind.PAGE, directory(mapOf("aa" to ("restore/one" to "FaqEntry")), paged))
                reader.offsets shouldBe if (paged) listOf(0L, 1L) else emptyList()
                discard(setup, page)
                discardPipeline(workspace, pipeline)
                val request = expected(page)
                checkRestore(page, request, 0, refusal = "page.incompatible")
                lifecycle.restoreVersion(workspace, pipeline, 1)
                checkRestore(page, request, 1, closed = true, refusal = "page.unavailable")
                checkRestore(page, request, 1)
            }
        }
    }

    @Test
    fun `each resolvable sibling is described in either order despite another binding losing its pin`() {
        val live = "restore/one" to "FaqEntry"
        val lost = "restore/two" to "FaqEntry"
        val other = "restore/one" to "OtherEntry"
        val rows = mapOf("first pipeline" to (lost to live), "last pipeline" to (live to lost), "last shape" to (live to other))
        for ((row, pair) in rows) {
            withClue(row) {
                val workspace = workspace()
                val setup = commands(ObservedReader(false, preparing = true))
                seedPipeline(workspace, live.first)
                release(setup, workspace, DesignKind.SHAPE, shapeBody)
                val missing: (Boolean) -> Unit =
                    if (pair.second == other) {
                        val body = shapeBody.decodeToString().replace("FaqEntry", other.second)
                        val shape = release(setup, workspace, DesignKind.SHAPE, body.toByteArray())
                        val setMissing: (
                            Boolean,
                        ) -> Unit = { discarded -> if (discarded) discardPinnedShape(setup, shape) else restore(setup, shape) }
                        setMissing
                    } else {
                        val id = seedPipeline(workspace, lost.first)
                        val setMissing: (Boolean) -> Unit = { discarded ->
                            if (discarded) discardPipeline(workspace, id) else lifecycle.restoreVersion(workspace, id, 1)
                        }
                        setMissing
                    }
                val page = release(setup, workspace, DesignKind.PAGE, directory(mapOf("aa" to pair.first, "zz" to pair.second), false))
                discard(setup, page)
                missing(true)
                val request = expected(page)
                checkRestore(page, request, 1, closed = true, refusal = "page.unavailable")
                checkRestore(page, request, 1, refusal = "page.incompatible")
                missing(false)
                checkRestore(page, request, 2)
            }
        }
    }

    @Test
    fun `even optional paging needs an available probe while a static page can release`() {
        val workspace = workspace()
        val reader = ObservedReader(false, preparing = true)
        val setup = commands(reader)
        seedPipeline(workspace, "restore/one")
        release(setup, workspace, DesignKind.SHAPE, shapeBody)
        for (required in listOf(false, true)) {
            val address = DesignAddress(workspace, DesignKind.PAGE, UUID.randomUUID())
            val text =
                directory(mapOf("aa" to ("restore/one" to "FaqEntry")), true)
                    .decodeToString()
                    .replace("\"required\":true", "\"required\":$required")
                    .replace("Directory", "Probe$required")
                    .replace("/directory", "/probe-$required")
            val body = text.toByteArray()
            val edit = DesignEdit(address, actor, null)
            setup.save(edit, body)
            val request = expected(address)
            val before = snapshot(address)
            val refused = mutableListOf<Long>()
            val isolated =
                commands(
                    object : SourceReader by reader {
                        override fun read(request: ReadRequest): ReadOutcome {
                            refused.add(request.offset)
                            return ClosedDesignReader().read(request)
                        }
                    },
                )
            val failure =
                shouldThrow<DatapipelinesException> {
                    PageReleaseService(isolated).release(workspace, address.id, request, actor)
                }
            failure.code shouldBe "page.unavailable"
            PagesErrorCodes.status(failure.code) shouldBe 503
            snapshot(address) shouldBe before
            read(address).status shouldBe DesignStatus.DRAFT
            reader.offsets shouldBe emptyList<Long>()
            refused shouldBe listOf(0L)
        }
        release(setup, workspace, DesignKind.PAGE, PagesAuthorityFixtures.staticPage("/ok"))
    }

    private fun selection(commands: DesignCommands): SelectionService =
        SelectionService(commands, PageReleaseService(commands), ShapeReleaseService(commands))

    @Nested
    inner class SelectionDispatchAndPreconditions {
        @Test
        fun `commit releases a page through its own service only`() {
            proveDispatch(DesignKind.PAGE, PagesAuthorityFixtures.staticPage("/selection"))
        }

        @Test
        fun `commit releases a shape through its own service only`() {
            proveDispatch(DesignKind.SHAPE, shapeBody)
        }

        private fun proveDispatch(
            kind: DesignKind,
            bytes: ByteArray,
        ) {
            val setup = commands()
            val address = DesignAddress(workspace(), kind, UUID.randomUUID())
            val pages = spyk(PageReleaseService(setup))
            val shapes = spyk(ShapeReleaseService(setup))
            val operations = SelectionService(setup, pages, shapes)
            val current = setup.save(DesignEdit(address, actor, null), bytes)
            val request = SelectionCommand(address, DesignTransition.RELEASE, expected(address), actor)
            val before = snapshot(address)
            val other = if (kind == DesignKind.PAGE) DesignKind.SHAPE else DesignKind.PAGE

            fun otherEmpty() {
                val peer = address.copy(kind = other)
                source.connection.use {
                    PostgresDesignRepository(it, admission, true).find(peer, 1) shouldBe null
                }
                val table = if (other == DesignKind.PAGE) "page" else "shape"
                jdbc.queryForObject("SELECT COUNT(*) FROM ${table}s WHERE id=?", Long::class.java, address.id) shouldBe 0L
                jdbc.queryForObject("SELECT COUNT(*) FROM ${table}_versions WHERE object_id=?", Long::class.java, address.id) shouldBe 0L
            }
            otherEmpty()
            val preview = operations.plan(request)
            preview.designRevision shouldBe current.revision + 1
            preview.currentVersion shouldBe 1
            snapshot(address) shouldBe before
            operations.commit(request) shouldBe preview
            otherEmpty()
            read(address).status shouldBe DesignStatus.RELEASED
            val pageCalls = if (kind == DesignKind.PAGE) 1 else 0
            verify(exactly = pageCalls) { pages.release(address.workspaceId, address.id, request.expected, actor) }
            verify(exactly = 1 - pageCalls) { shapes.release(address.workspaceId, address.id, request.expected, actor) }
        }

        @Test
        fun `a missing release target refuses both families without changing the existing draft`() {
            val service = selection(commands())
            for (kind in DesignKind.entries) {
                val address = DesignAddress(workspace(), kind, UUID.randomUUID())
                val body = if (kind == DesignKind.PAGE) PagesAuthorityFixtures.staticPage("/missing") else shapeBody
                commands().save(DesignEdit(address, actor, null), body)
                val original = snapshot(address)
                val release = SelectionCommand(address, DesignTransition.RELEASE, expected(address), actor)
                val missing = release.copy(expected = release.expected.copy(version = 2))
                val refusal = shouldThrow<DatapipelinesException> { service.commit(missing) }
                refusal.code shouldBe if (kind == DesignKind.PAGE) "page.not_found" else "shape.not_found"
                PagesErrorCodes.status(refusal.code) shouldBe 404
                snapshot(address) shouldBe original
                service.commit(release).currentVersion shouldBe 1
            }
        }

        @Test
        fun `the two preconditions precede a no-op and releasing a second version serializes competing plans`() {
            for (kind in listOf(DesignKind.SHAPE, DesignKind.PAGE)) {
                val commands = commands()
                val service = selection(commands)
                val body = if (kind == DesignKind.PAGE) PagesAuthorityFixtures.staticPage("/release") else shapeBody
                val address = release(commands, workspace(), kind, body)
                val current = expected(address)
                val command = SelectionCommand(address, DesignTransition.RESTORE, current, actor)
                val before = snapshot(address)
                for (stale in listOf(current.copy(digest = "0".repeat(64)), current.copy(revision = current.revision - 1))) {
                    val refusal = shouldThrow<DatapipelinesException> { service.commit(command.copy(expected = stale)) }
                    refusal.code shouldBe if (kind == DesignKind.PAGE) "page.conflict" else "shape.conflict"
                    snapshot(address) shouldBe before
                }
                service.commit(command).designRevision shouldBe current.revision
                snapshot(address) shouldBe before
                val draft = commands.save(DesignEdit(address, actor, null), body)
                val target = requireNotNull(source.connection.use { PostgresDesignRepository(it, admission, true).find(address, 2) })
                val request =
                    command.copy(
                        operation = DesignTransition.RELEASE,
                        expected = ExpectedDesign(2, target.digest, draft.revision),
                    )
                val uncertain = service.plan(request)
                val refusal = service.commit(request.copy(operation = DesignTransition.PURGE))
                refusal.currentVersion shouldBe 1
                refusal.designRevision shouldBe uncertain.designRevision
                val baseline = snapshot(address)
                shouldThrow<DatapipelinesException> { service.commit(request) }
                snapshot(address) shouldBe baseline
            }
        }

        @Test
        fun `all five operations check digest and revision before changing the selection`() {
            for (kind in listOf(DesignKind.PAGE, DesignKind.SHAPE)) {
                val editor = commands()
                val service = selection(editor)
                val address = DesignAddress(workspace(), kind, UUID.randomUUID())
                val body = if (kind == DesignKind.PAGE) PagesAuthorityFixtures.staticPage("/state") else shapeBody
                val draft = editor.save(DesignEdit(address, actor, null), body)
                val before = snapshot(address)
                val baseline = expected(address)
                for (action in listOf(DesignTransition.RELEASE, DesignTransition.PURGE)) {
                    val request = SelectionCommand(address, action, baseline, actor)
                    stale(service, request)
                    val plan = service.plan(request)
                    plan.id shouldBe address.id
                    plan.designRevision shouldBe draft.revision + 1
                    snapshot(address) shouldBe before
                }
                val live = service.commit(SelectionCommand(address, DesignTransition.RELEASE, baseline, actor))
                live.currentVersion shouldBe 1
                live.designRevision shouldBe draft.revision + 1
                val next = editor.save(DesignEdit(address, actor, null), body)
                val version = requireNotNull(source.connection.use { PostgresDesignRepository(it, admission, true).find(address, 2) })
                val precondition = ExpectedDesign(2, version.digest, next.revision)
                val second = service.commit(SelectionCommand(address, DesignTransition.RELEASE, precondition, actor))
                second.currentVersion shouldBe 2
                for ((operation, selected) in listOf(
                    (DesignTransition.SWITCH to 1),
                    (DesignTransition.DISCARD to 2),
                    (DesignTransition.RESTORE to 2),
                )) {
                    val current = read(address).head
                    val target = SelectionCommand(address, operation, baseline.copy(revision = current.revision), actor)
                    stale(service, target)
                    val state = snapshot(address)
                    val view = service.plan(target)
                    snapshot(address) shouldBe state
                    service.commit(target) shouldBe view
                    view.currentVersion shouldBe selected
                    view.designRevision shouldBe current.revision + 1
                    val committed = read(address).head
                    committed.currentVersion shouldBe selected
                    committed.revision shouldBe view.designRevision
                }
                val uncommitted = DesignAddress(workspace(), kind, UUID.randomUUID())
                editor.save(DesignEdit(uncommitted, actor, null), body)
                val removal = SelectionCommand(uncommitted, DesignTransition.PURGE, expected(uncommitted), actor)
                stale(service, removal)
                val finalReceipt = service.commit(removal)
                finalReceipt.designRevision shouldBe removal.expected.revision + 1
                finalReceipt.currentVersion shouldBe null
                source.connection.use { PostgresDesignRepository(it, admission, true).find(uncommitted, 1) } shouldBe null
            }
        }

        private fun stale(
            service: SelectionService,
            request: SelectionCommand,
        ) {
            val target = request.address
            val baseline = snapshot(target)
            val expected = request.expected
            for (bad in listOf(expected.copy(digest = "0".repeat(64)), expected.copy(revision = expected.revision - 1))) {
                val stale = request.copy(expected = bad)
                val code = if (target.kind == DesignKind.PAGE) "page.conflict" else "shape.conflict"
                shouldThrow<DatapipelinesException> { service.plan(stale) }.code shouldBe code
                shouldThrow<DatapipelinesException> { service.commit(stale) }.code shouldBe code
                snapshot(target) shouldBe baseline
            }
        }
    }

    @Test
    fun `stock sender refuses pageable metadata before encoding and accepts a static release`() {
        val scope = workspace()
        val preparation = commands(ObservedReader(false, preparing = true))
        seedPipeline(scope, "restore/one")
        release(preparation, scope, DesignKind.SHAPE, shapeBody)
        val sourcePage = directory(mapOf("aa" to ("restore/one" to "FaqEntry")), true)
        val address = release(preparation, scope, DesignKind.PAGE, sourcePage)
        val row = read(address)
        val before = snapshot(address)
        val payloads = PromotionStepPayloads(context.getBean(PromotableFamilyRegistry::class.java))
        val family = FamilyKey("page")
        val name = row.head.name
        val planned = PlannedRelease(name, row.version, row.digest, name, emptyList())
        val closedTransfer =
            DesignTransferStorage(DesignKind.PAGE, jdbc, commands(), context.getBean(DesignWriter::class.java), admission)
        val closedFamily =
            DesignPromotableFamily(BuiltInPromotableFamilies.PAGE, closedTransfer, context.getBean(PipelineRepository::class.java))
        val unavailable =
            PromotionStepPayloads(
                context.getBean(PromotableFamilyRegistry::class.java).let { stock ->
                    PromotableFamilyRegistry.assemble(
                        stock.all.map { it.descriptor },
                        stock.all.map { if (it.descriptor.key == family) closedFamily else it },
                        requireBuiltIns = false,
                    )
                },
            )
        val answer = shouldThrow<DatapipelinesException> { unavailable.stepEntryOf(scope, family, planned, row.schemaFormat) }
        answer.code shouldBe "page.unavailable"
        snapshot(address) shouldBe before
        val control = read(release(preparation, scope, DesignKind.PAGE, PagesAuthorityFixtures.staticPage("/plain")))
        val current = PlannedRelease(control.head.name, 1, control.digest, control.head.name, emptyList())
        payloads.stepEntryOf(scope, family, current, 1).bodyHash shouldBe control.digest
        unavailable.stepEntryOf(scope, family, current, 1).bodyHash shouldBe control.digest
    }

    private data class Mutation(
        val kind: DesignKind,
        val before: String,
        val after: String,
        val pointer: String,
        val expectedCode: String,
    )

    @Nested
    inner class CompilerBoundaryDiagnostics {
        // P1 PagesValidationCasesTest: one independent mutation per control, plus the shape's closed field dictionary.
        private fun variations() =
            listOf(
                Mutation(
                    DesignKind.PAGE,
                    """"text":"Welcome"""",
                    """"text":"Welcome","color":"red"""",
                    "/slots/main/0/props/color",
                    PagesErrorCodes.PAGE_INVALID_DESIGN,
                ),
                Mutation(
                    DesignKind.PAGE,
                    html,
                    "<p>Hi</p><script>alert(1)</script>",
                    "/slots/main/2/props/html",
                    PagesErrorCodes.PAGE_UNSAFE_HTML,
                ),
                Mutation(
                    DesignKind.PAGE,
                    html,
                    """<p style=\"color:red\">Hi</p>""",
                    "/slots/main/2/props/html",
                    PagesErrorCodes.PAGE_UNSAFE_HTML,
                ),
                Mutation(
                    DesignKind.PAGE,
                    """"inputs":{"job":""",
                    """"inputs":{"workspace_id":""",
                    "/bindings/people/inputs/workspace_id",
                    PagesErrorCodes.PAGE_RESERVED_SELECTOR,
                ),
                Mutation(
                    DesignKind.SHAPE,
                    """"label":"Question"""",
                    """"label":"Question","extra":true""",
                    "/fields/0/extra",
                    PagesErrorCodes.SHAPE_INVALID_DESIGN,
                ),
            )

        @Test
        fun `saved and received bytes retain the exact diagnostic and release cannot rewrite an invalid stored candidate`() {
            for (case in variations()) {
                withClue(case) {
                    val address = DesignAddress(workspace(), case.kind, UUID.randomUUID())
                    val editor = diagnosticCommands(address.workspaceId, case)
                    val valid =
                        when {
                            case.kind == DesignKind.SHAPE -> shapeBody.decodeToString()
                            case.expectedCode == PagesErrorCodes.PAGE_RESERVED_SELECTOR -> listing
                            else -> content
                        }
                    valid.indexOf(case.before) shouldBe valid.lastIndexOf(case.before)
                    val changed = valid.replace(case.before, case.after)
                    (changed != valid) shouldBe true
                    val edit = DesignEdit(address, actor, null)
                    val draft = editor.save(edit, valid.toByteArray())
                    draft.address shouldBe address
                    val held = snapshot(address)
                    val revised = edit.copy(expectedDigest = read(address).digest)
                    checkIssue(case) { editor.save(revised, changed.toByteArray()) }
                    snapshot(address) shouldBe held
                    checkIssue(case) { editor.receive(address, changed.toByteArray()) { _, _ -> error("Inserted an invalid design") } }
                    snapshot(address) shouldBe held
                    checkRelease(editor, address, case, changed)
                    receiveCase(case, changed, read(address))
                }
            }
        }

        private fun diagnosticCommands(
            workspace: UUID,
            case: Mutation,
        ): DesignCommands {
            if (case.expectedCode != PagesErrorCodes.PAGE_RESERVED_SELECTOR) return commands()
            val reader =
                object : SourceReader by ClosedDesignReader() {
                    override fun describe(request: DescribeRequest) =
                        DescribeOutcome.Described(
                            CallerKind.SQL,
                            listOf(PipelineParameter("job", PagesType.STRING, true)),
                            setOf("job"),
                            listOf(ColumnFact("display_name", PagesType.STRING, false), ColumnFact("job_title", PagesType.STRING, false)),
                        )
                }
            val editor = commands(reader)
            seedPipeline(workspace, "people/staff-directory")
            release(editor, workspace, DesignKind.SHAPE, staffShape)
            return editor
        }

        // Stock has no describe provider. Both ends of the directory control use the same isolated metadata reader.
        private fun receiver(
            target: UUID,
            case: Mutation,
        ): PromotionStepPort {
            val editor = diagnosticCommands(target, case)
            if (case.expectedCode != PagesErrorCodes.PAGE_RESERVED_SELECTOR) {
                return context.getBean(PromotionStepFamilies::class.java).of(FamilyKey(case.kind.name.lowercase()))
            }
            val transfer = DesignTransferStorage(case.kind, jdbc, editor, context.getBean(DesignWriter::class.java), admission)
            val registry = context.getBean(PipelineRepository::class.java)
            return PromotableFamilyStepPort(DesignPromotableFamily(BuiltInPromotableFamilies.PAGE, transfer, registry))
        }

        private fun receiveCase(
            case: Mutation,
            changed: String,
            valid: DesignVersion,
        ) {
            val staging = context.getBean(PromotionStagingValidation::class.java)
            val target = workspace()
            val family = receiver(target, case)
            val control = incoming(PortableDesign.released(valid))
            family.validateForStaging(target, control, stagingValidation = staging)
            family.land(target, control, actor)
            val table = if (case.kind == DesignKind.PAGE) "page_versions" else "shape_versions"
            val ordinary = "SELECT body_hash FROM $table WHERE workspace_id=? ORDER BY version"
            val held = "SELECT count(*) FROM promotion_staged_version WHERE workspace_id=?"

            fun checkTables() =
                listOf("pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version").map { relation ->
                    val query = "SELECT to_jsonb(t)::text FROM $relation t WHERE workspace_id=? ORDER BY 1"
                    jdbc.queryForList(query, String::class.java, target)
                }

            val baseline = checkTables()
            jdbc.queryForList(ordinary, String::class.java, target) shouldBe listOf(valid.digest)
            jdbc.queryForObject(held, Int::class.java, target) shouldBe 0
            val offer = ObjectMapper().readTree((control.read as PortableDesign).encode(1)) as ObjectNode
            offer.put("version", 2)
            offer.set<ObjectNode>("definition", ObjectMapper().readTree(changed))
            val raw = offer.toString().toByteArray()
            val step = incoming(PortableDesign.decode(case.kind, raw, 1, raw.size, 64))
            checkIssue(case) { family.validateForStaging(target, step, stagingValidation = staging) }
            checkTables() shouldBe baseline
            checkIssue(case) { family.land(target, step, actor) }
            checkTables() shouldBe baseline
            jdbc.queryForList(ordinary, String::class.java, target) shouldBe listOf(valid.digest)
            jdbc.queryForObject(held, Int::class.java, target) shouldBe 0
        }

        private fun incoming(release: PortableDesign): StepItem {
            val key = LogicalObjectKey.of(release.name)
            val body = ObjectMapper().readTree(release.encode(1)) as ObjectNode
            val requirements = release.pins.map { StepPinKey(FamilyKey(it.family), it.name, it.version) }.toSet()
            val metadata = PromotionStepShape.Entry(0, key, key.encode(), release.version, release.digest, emptyList(), body)
            return StepItem(metadata, release.digest, release.name, requirements, release)
        }

        private fun checkRelease(
            editor: DesignCommands,
            address: DesignAddress,
            case: Mutation,
            changed: String,
        ) {
            val original = read(address)
            val kind = address.kind
            val table = if (kind == DesignKind.PAGE) "page_versions" else "shape_versions"
            val raw = """{"definition":$changed,"pins":[],"version":1}""".toByteArray()
            val offered = PortableDesign.decode(kind, raw, 1, raw.size, 64)

            fun install(
                body: String,
                digest: String,
            ) {
                jdbc.update(
                    "UPDATE $table SET body_json=?::jsonb, body_hash=? " +
                        "WHERE workspace_id=? AND object_id=? AND version=1 AND status='DRAFT'",
                    body,
                    digest,
                    address.workspaceId,
                    address.id,
                ) shouldBe 1
            }
            install(changed, offered.digest)
            val before = snapshot(address)
            val corrupted = expected(address)
            checkIssue(case, stored = true) { releaseDraft(editor, address, corrupted) }
            snapshot(address) shouldBe before
            install(original.canonical.decodeToString(), original.digest)
            releaseDraft(editor, address, expected(address))
            val landed = read(address)
            landed.status shouldBe DesignStatus.RELEASED
            landed.digest shouldBe original.digest
            landed.head.currentVersion shouldBe 1
        }

        private fun releaseDraft(
            commands: DesignCommands,
            address: DesignAddress,
            revision: ExpectedDesign,
        ) {
            when (address.kind) {
                DesignKind.PAGE -> PageReleaseService(commands).release(address.workspaceId, address.id, revision, actor)
                DesignKind.SHAPE -> ShapeReleaseService(commands).release(address.workspaceId, address.id, revision, actor)
            }
        }

        private fun checkIssue(
            case: Mutation,
            stored: Boolean = false,
            operation: () -> Unit,
        ) {
            val problem = shouldThrow<DesignRefusal> { operation() }
            val wrapper =
                if (stored && case.expectedCode != PagesErrorCodes.PAGE_RESERVED_SELECTOR) {
                    PagesErrorCodes.PAGE_INCOMPATIBLE
                } else {
                    case.expectedCode
                }
            problem.code shouldBe wrapper
            problem.issues.map { it.path to it.code } shouldBe listOf(case.pointer to case.expectedCode)
            problem.details shouldBe
                mapOf(
                    "issues" to
                        problem.issues.map { issue ->
                            buildMap<String, Any?> {
                                put("code", issue.code)
                                put("path", issue.path)
                                put("message", issue.message)
                                issue.instance?.let { put("component_id", it) }
                            }
                        },
                )
        }

        private val html = """<p>Read <a href=\"/faq\">the FAQ</a></p>"""
        private val content =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[
               {"id":"intro","component":"heading@1","props":{"text":"Welcome"}},
               {"id":"body","component":"text@1","props":{"text":"Use {{ x }} and <b>literal</b>"}},
               {"id":"block","component":"passive-html@1","props":{"html":"$html"}},
               {"id":"nav","component":"navigation@1","props":{"links":[{"label":"Home","path":"/"}]}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent()

        private val listing =
            """
            {"name":"Directory","site":"community","route":"/directory","title":"Directory",
             "metadata":{"description":"People","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"staff","component":"table@1","binding":"people",
               "props":{"caption":"Staff","columns":[{"field":"name","label":"Name"},{"field":"title","label":"Title"}]}}]},
             "parameters":{"title_filter":{"from":"query","type":"STRING","label":"Title","nullable":true}},
             "bindings":{"people":{"pipeline":"people/staff-directory@1","shape":"StaffSummary@1/public",
               "cardinality":"many","required":true,"inputs":{"job":{"parameter":"title_filter"}},
               "fields":{"name":"display_name","title":"job_title"}}}}
            """.trimIndent()

        private val staffShape =
            """
            {"name":"StaffSummary","fields":[
              {"id":"name","label":"Name","type":"STRING","nullable":false},
              {"id":"title","label":"Title","type":"STRING","nullable":false}],
             "projections":{"public":["name","title"],"editor":["name","title"]}}
            """.trimIndent().toByteArray()
    }

    private val shapeBody =
        """
        {"name":"FaqEntry","fields":[
          {"id":"question","label":"Question","type":"STRING","nullable":false},
          {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
         "projections":{"public":["question","answer"],"editor":["question","answer"]}}
        """.trimIndent().toByteArray()
}
