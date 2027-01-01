package co.datapipelines.integration

import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorialHooks
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PublicWideningApproval
import co.datapipelines.application.pages.SelectionCommand
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.EditorialBindingReader
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Suppress("TooManyFunctions", "LargeClass")
internal object PagesEditorialPolicyScenarios {
    fun runIncompatibleReaderAndRestrictedSql(tempDir: Path) {
        // Three independent resettable fixtures over a pre-existing @1 published record:
        // (1) Create, (2) changed Replace, (3) Publish of changed working revision — comparing compatible vs incompatible reader.
        verifyMatchedReaderFixtureCreate(tempDir.resolve("fx-create"))
        verifyMatchedReaderFixtureReplace(tempDir.resolve("fx-replace"))
        verifyMatchedReaderFixturePublishAndRestrictedSql(tempDir.resolve("fx-publish"))
    }

    private fun verifyMatchedReaderFixtureCreate(dir: Path) {
        for (compatible in listOf(true, false)) {
            EditorialCluster(dir.resolve(if (compatible) "compat" else "incompat")).use { c ->
                val store = c.provisionAndRegisterStore("fxcr")
                val peer = c.startPeer("a")
                val author = c.seedUser(WorkspaceRole.AUTHOR)
                val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
                val rev1 = c.attachSite(peer, store, site)
                val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
                val incompatPin = c.releaseShape(peer, author.userId, "Incompat", PagesEditorialCoreScenarios.incompatibleShapeJson())
                peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)
                val seed =
                    peer.editorial.executeSession(
                        author,
                        c.workspaceId,
                        site.id,
                        "faq",
                        RecordCommand.Create("seed-pub", faqPin, mapOf("question" to "PQ", "answer" to "PA"), "k-seed"),
                    )
                peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(seed.id, 1L))
                val readerPin = if (compatible) faqPin else incompatPin
                val readerFields = if (compatible) listOf("question", "answer") else listOf("question", "required_extra")
                c.insertPublicGrant(site.id, store.bindingId, "faq", readerPin, readerFields)

                val created =
                    peer.editorial.executeSession(
                        author,
                        c.workspaceId,
                        site.id,
                        "faq",
                        RecordCommand.Create("fresh-rec", faqPin, mapOf("question" to "FQ", "answer" to "FA"), "k-fresh"),
                    )
                created.created shouldBe true
                created.editRevision shouldBe 1L
                created.publishedRevision.shouldBeNull()
                countCreateReceipts(store, site.id) shouldBe 2
            }
        }
    }

    private fun verifyMatchedReaderFixtureReplace(dir: Path) {
        for (compatible in listOf(true, false)) {
            EditorialCluster(dir.resolve(if (compatible) "compat" else "incompat")).use { c ->
                val store = c.provisionAndRegisterStore("fxrp")
                val peer = c.startPeer("a")
                val author = c.seedUser(WorkspaceRole.AUTHOR)
                val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
                val rev1 = c.attachSite(peer, store, site)
                val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
                val incompatPin = c.releaseShape(peer, author.userId, "Incompat", PagesEditorialCoreScenarios.incompatibleShapeJson())
                peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)
                val seed =
                    peer.editorial.executeSession(
                        author,
                        c.workspaceId,
                        site.id,
                        "faq",
                        RecordCommand.Create("seed-pub", faqPin, mapOf("question" to "PQ", "answer" to "PA"), "k-seed"),
                    )
                peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(seed.id, 1L))
                val readerPin = if (compatible) faqPin else incompatPin
                val readerFields = if (compatible) listOf("question", "answer") else listOf("question", "required_extra")
                c.insertPublicGrant(site.id, store.bindingId, "faq", readerPin, readerFields)

                val before = peer.editorial.getOperator(author, c.workspaceId, site.id, "faq", seed.id)
                val receiptsBefore = countCreateReceipts(store, site.id)
                val repl =
                    peer.editorial.executeSession(
                        author,
                        c.workspaceId,
                        site.id,
                        "faq",
                        RecordCommand.Replace(seed.id, 2L, "draft-slug", faqPin, mapOf("question" to "DQ", "answer" to "DA")),
                    )
                repl.editRevision shouldBe 3L
                val after = peer.editorial.getOperator(author, c.workspaceId, site.id, "faq", seed.id)
                after.working.revision shouldBe 2L
                after.createdAt shouldBe before.createdAt
                after.createdBy shouldBe before.createdBy
                after.updatedBy shouldBe author.userId.toString()
                after.published shouldBe before.published
                countCreateReceipts(store, site.id) shouldBe receiptsBefore
            }
        }
    }

    private fun verifyMatchedReaderFixturePublishAndRestrictedSql(dir: Path) {
        val canary = "LIVE-CANARY-EDITOR-ONLY-7741"
        val draftValue = "UNPUBLISHED-DRAFT-VALUE-8812"
        for (compatible in listOf(true, false)) {
            EditorialCluster(dir.resolve(if (compatible) "compat" else "incompat")).use { c ->
                val store = c.provisionAndRegisterStore("fxpb")
                val ws2Store = c.provisionForeignWorkspaceStore("ws2")
                val peer = c.startPeer("a")
                val author = c.seedUser(WorkspaceRole.AUTHOR)
                val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
                val rev1 = c.attachSite(peer, store, site)
                val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
                val incompatPin = c.releaseShape(peer, author.userId, "Incompat", PagesEditorialCoreScenarios.incompatibleShapeJson())
                peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)

                val vals1 = mapOf("question" to "PubQ1", "answer" to "PubA1", "editor_note" to canary)
                val rec =
                    peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Create("r1", faqPin, vals1, "k1"))
                peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 1L))
                val draftVals = mapOf("question" to draftValue, "answer" to "DraftA", "editor_note" to canary)
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Replace(rec.id, 2L, "r1", faqPin, draftVals),
                )

                // Restricted reader SQL while live published record holds BOTH non-null editor_note canary AND distinct working draft!
                if (compatible) {
                    verifyRestrictedReaderSqlLiveCanaryAndForeignSchema(store, ws2Store, site.id, faqPin, canary, draftValue, c)
                }

                val readerPin = if (compatible) faqPin else incompatPin
                val readerFields = if (compatible) listOf("question", "answer") else listOf("question", "required_extra")
                c.insertPublicGrant(site.id, store.bindingId, "faq", readerPin, readerFields)

                val before = peer.editorial.getOperator(author, c.workspaceId, site.id, "faq", rec.id)
                val receiptsBefore = countCreateReceipts(store, site.id)
                if (compatible) {
                    val pub = peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 3L))
                    pub.publishedRevision shouldBe 2L
                } else {
                    shouldThrow<DatapipelinesException> {
                        peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 3L))
                    }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
                    val after = peer.editorial.getOperator(author, c.workspaceId, site.id, "faq", rec.id)
                    after.published shouldBe before.published
                    after.editRevision shouldBe before.editRevision
                    after.createdAt shouldBe before.createdAt
                    after.createdBy shouldBe before.createdBy
                    after.updatedAt shouldBe before.updatedAt
                    after.updatedBy shouldBe before.updatedBy
                    countCreateReceipts(store, site.id) shouldBe receiptsBefore
                    // Withdraw and Archive still remove publication under incompatible reader.
                    peer.editorial
                        .executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Withdraw(rec.id, 3L))
                        .publishedRevision
                        .shouldBeNull()
                    peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Archive(rec.id, 4L))
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private fun verifyRestrictedReaderSqlLiveCanaryAndForeignSchema(
        store: ProvisionedContentStore,
        ws2Store: ProvisionedContentStore,
        siteId: UUID,
        faqPin: RecordShapePin,
        canary: String,
        draftValue: String,
        c: EditorialCluster,
    ) {
        val faqShape = EditorialValidation.decodeShape(faqPin, PagesEditorialCoreScenarios.faqV1Json(), c.presentation)
        store.openReaderConnection().use { db ->
            val markerView = ContentStoreContract.qualified(store.schema, ContentStoreContract.MARKER_VIEW)
            val pubView = ContentStoreContract.qualified(store.schema, ContentStoreContract.PUBLISHED_VIEW)
            db.createStatement().use { st ->
                st.executeQuery("SELECT committed_sequence FROM $markerView").use { it.next() shouldBe true }
                st.executeQuery("SELECT published_slug, public_payload_json::text FROM $pubView").use { rs ->
                    rs.next() shouldBe true
                    val body = rs.getString("public_payload_json")
                    body.contains("PubQ1") shouldBe true
                    body.contains("editor_note") shouldBe false
                    body.contains(canary) shouldBe false
                    body.contains(draftValue) shouldBe false
                }
            }
            // All 6 base tables (including published_content_records) denied.
            ContentStoreContract.tables.forEach { table ->
                val fq = ContentStoreContract.qualified(store.schema, table)
                shouldThrow<SQLException> { db.createStatement().use { it.executeQuery("SELECT 1 FROM $fq LIMIT 1") } }.sqlState shouldBe
                    "42501"
            }
            // Real seeded second workspace content schema denied on both published_content_view and content_records.
            val ws2View = ContentStoreContract.qualified(ws2Store.schema, ContentStoreContract.PUBLISHED_VIEW)
            val ws2Records = ContentStoreContract.qualified(ws2Store.schema, "content_records")
            shouldThrow<SQLException> { db.createStatement().use { it.executeQuery("SELECT 1 FROM $ws2View LIMIT 1") } }.sqlState shouldBe
                "42501"
            shouldThrow<SQLException> {
                db.createStatement().use {
                    it.executeQuery(
                        "SELECT 1 FROM $ws2Records LIMIT 1",
                    )
                }
            }.sqlState shouldBe
                "42501"

            // Through EditorialBindingReader: field naming ws2Schema.published_content_view refused by field validation,
            // followed by admitted released field returning expected value.
            val queries = AtomicInteger()
            val observer = countingReader(db, queries)
            val reader = EditorialBindingReader(observer, store.schema)
            shouldThrow<DatapipelinesException> {
                reader.readPublishedBindingRows(
                    RecordBindingQuery(
                        siteId,
                        "faq",
                        faqShape,
                        listOf("${ws2Store.schema}.published_content_view"),
                        many = true,
                        required = true,
                    ),
                    c.presentation,
                )
            }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
            queries.get() shouldBe 0
            val admitted =
                reader.readPublishedBindingRows(
                    RecordBindingQuery(siteId, "faq", faqShape, listOf("question"), many = true, required = true),
                    c.presentation,
                )
            (queries.get() > 0) shouldBe true
            admitted.rows.single().values["question"] shouldBe PagesValue.Text("PubQ1")
        }
    }

    private fun editorialState(
        c: EditorialCluster,
        store: ProvisionedContentStore,
    ): List<Any?> {
        val state = mutableListOf<Any?>(c.prefix().position, c.prefix().markers)
        state.add(
            EditorialMetaDb.runtimeJdbc.queryForObject(
                "SELECT jsonb_agg(to_jsonb(m) ORDER BY operation_id)::text FROM site_operations m WHERE workspace_id = ?",
                String::class.java,
                c.workspaceId,
            ),
        )
        listOf("content_records", "content_record_revisions", "content_create_requests", "content_operations").forEach { table ->
            val relation = ContentStoreContract.qualified(store.schema, table)
            val sql = "SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t))::text FROM $relation t"
            state.add(EditorialMetaDb.adminJdbc.queryForObject(sql, String::class.java))
        }
        return state
    }

    private fun countingReader(
        db: java.sql.Connection,
        queries: AtomicInteger,
    ): java.sql.Connection =
        java.lang.reflect.Proxy.newProxyInstance(
            java.sql.Connection::class.java.classLoader,
            arrayOf(java.sql.Connection::class.java),
        ) { _, method, args ->
            if (method.name in setOf("prepareStatement", "createStatement", "prepareCall")) queries.incrementAndGet()
            method.invoke(db, *(args ?: emptyArray()))
        } as java.sql.Connection

    private fun countCreateReceipts(
        store: ProvisionedContentStore,
        siteId: UUID,
    ): Int {
        val tbl = ContentStoreContract.qualified(store.schema, "content_create_requests")
        return EditorialMetaDb.adminJdbc.queryForObject("SELECT count(*) FROM $tbl WHERE site_id = ?", Int::class.java, siteId)!!
    }

    fun runQuotasAtCeilings(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("quota")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site1 = peerA.siteCommands.createDisabled(c.workspaceId, "q-records")
            val site2 = peerA.siteCommands.createDisabled(c.workspaceId, "q-revisions")
            val rev1 = c.attachSite(peerA, store, site1)
            val rev2 = c.attachSite(peerA, store, site2)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val rev1b = peerA.mapping.setMapping(c.workspaceId, site1.id, "type-a", rev1, faqPin, principal = c.mappingAdmin)
            peerA.mapping.setMapping(c.workspaceId, site1.id, "type-b", rev1b, faqPin, principal = c.mappingAdmin)
            val rev2b = peerA.mapping.setMapping(c.workspaceId, site2.id, "type-a", rev2, faqPin, principal = c.mappingAdmin)
            peerA.mapping.setMapping(c.workspaceId, site2.id, "type-b", rev2b, faqPin, principal = c.mappingAdmin)
            verifyCrossTypeRecordCeilingRace(c, peerA, peerB, store, author, site1.id, faqPin)
            verifyCrossTypeRevisionCeilingRace(c, peerA, peerB, store, author, site2.id, faqPin)
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyCrossTypeRecordCeilingRace(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        seedBulkRecords(store, siteId, faqPin, count = 9_999)
        val initial = checkNotNull(c.prefix().markers).metadata.committedSequence
        val reservations = java.util.concurrent.ConcurrentHashMap<UUID, co.datapipelines.pages.WorkspaceReservation>()
        val captured = EditorialHooks(afterReservationBeforeContentLock = { reservations[it.operationId] = it })
        val opA = UUID.randomUUID()
        val opB = UUID.randomUUID()
        val vals = mapOf("question" to "Last", "answer" to "Slot")
        val pool = Executors.newFixedThreadPool(2)
        val winType: String
        val winId: UUID
        try {
            val start = CountDownLatch(1)
            val fA =
                pool.submit<Result<co.datapipelines.pages.RecordMutationReceipt>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerA.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "type-a",
                            RecordCommand.Create("last-a", faqPin, vals, "k-10k-a"),
                            deadlineMs = 10_000L,
                            hooks = captured,
                            operationId = opA,
                        )
                    }
                }
            val fB =
                pool.submit<Result<co.datapipelines.pages.RecordMutationReceipt>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerB.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "type-b",
                            RecordCommand.Create("last-b", faqPin, vals, "k-10k-b"),
                            deadlineMs = 10_000L,
                            hooks = captured,
                            operationId = opB,
                        )
                    }
                }
            start.countDown()
            val rA = fA.get(20, TimeUnit.SECONDS)
            val rB = fB.get(20, TimeUnit.SECONDS)
            (rA.isSuccess != rB.isSuccess) shouldBe true
            val (winOp, loseOp) = if (rA.isSuccess) opA to opB else opB to opA
            winType = if (rA.isSuccess) "type-a" else "type-b"
            winId = (if (rA.isSuccess) rA else rB).getOrThrow().id
            val loserEx = (if (rA.isFailure) rA else rB).exceptionOrNull() as DatapipelinesException
            io.kotest.assertions.withClue("loser=${loserEx.message}\n${loserEx.stackTraceToString()}") {
                loserEx.code shouldBe PagesErrorCodes.CONTENT_QUOTA
            }

            reservations.keys.toSet() shouldBe setOf(winOp, loseOp)
            checkNotNull(c.prefix().markers).metadata.committedSequence shouldBe initial + 2L
            val win = reservations.getValue(winOp)
            val loss = reservations.getValue(loseOp)
            verifySettledOperation(c, peerB, store, win, OperationOutcome.COMMITTED)
            verifySettledOperation(c, peerB, store, loss, OperationOutcome.CANCELLED)
            verifyQuotaRaceParticipantReceipts(c, peerB, store, winOp, loseOp)
            peerB.editorial.getOperator(author, c.workspaceId, siteId, winType, winId).editRevision shouldBe 1L
        } finally {
            pool.shutdownNow()
        }
        // Lifecycle transitions + replay stay available at 10,000 ceiling while new create refuses 409 content.quota.
        peerA.editorial.executeSession(author, c.workspaceId, siteId, winType, RecordCommand.Publish(winId, 1L))
        peerA.editorial.executeSession(author, c.workspaceId, siteId, winType, RecordCommand.Withdraw(winId, 2L))
        shouldThrow<DatapipelinesException> {
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "type-a",
                RecordCommand.Create("over-10k", faqPin, vals, "k-over"),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_QUOTA
        peerA.editorial.executeSession(author, c.workspaceId, siteId, winType, RecordCommand.Archive(winId, 3L))
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyCrossTypeRevisionCeilingRace(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        val initVals = mapOf("question" to "R1", "answer" to "R1")
        val recA =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "type-a",
                RecordCommand.Create("ra", faqPin, initVals, "k-ra"),
            )
        val recB =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "type-b",
                RecordCommand.Create("rb", faqPin, initVals, "k-rb"),
            )
        seedBulkRevisions(store, recA.id, faqPin, startRev = 2, count = 99_997) // 2 initial + 99,997 = 99,999 total!

        val initial = checkNotNull(c.prefix().markers).metadata.committedSequence
        val reservations = java.util.concurrent.ConcurrentHashMap<UUID, co.datapipelines.pages.WorkspaceReservation>()
        val captured = EditorialHooks(afterReservationBeforeContentLock = { reservations[it.operationId] = it })
        val opA = UUID.randomUUID()
        val opB = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(2)
        val winType: String
        val winId: UUID
        try {
            val start = CountDownLatch(1)
            val fA =
                pool.submit<Result<co.datapipelines.pages.RecordMutationReceipt>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerA.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "type-a",
                            RecordCommand.Replace(recA.id, 1L, "ra", faqPin, mapOf("question" to "W100kA", "answer" to "A")),
                            deadlineMs = 10_000L,
                            hooks = captured,
                            operationId = opA,
                        )
                    }
                }
            val fB =
                pool.submit<Result<co.datapipelines.pages.RecordMutationReceipt>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerB.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "type-b",
                            RecordCommand.Replace(recB.id, 1L, "rb", faqPin, mapOf("question" to "W100kB", "answer" to "B")),
                            deadlineMs = 10_000L,
                            hooks = captured,
                            operationId = opB,
                        )
                    }
                }
            start.countDown()
            val rA = fA.get(20, TimeUnit.SECONDS)
            val rB = fB.get(20, TimeUnit.SECONDS)
            (rA.isSuccess != rB.isSuccess) shouldBe true
            val (winOp, loseOp) = if (rA.isSuccess) opA to opB else opB to opA
            winType = if (rA.isSuccess) "type-a" else "type-b"
            winId = if (rA.isSuccess) recA.id else recB.id
            val loserEx = (if (rA.isFailure) rA else rB).exceptionOrNull() as DatapipelinesException
            io.kotest.assertions.withClue("loser=${loserEx.message}\n${loserEx.stackTraceToString()}") {
                loserEx.code shouldBe PagesErrorCodes.CONTENT_QUOTA
            }

            reservations.keys.toSet() shouldBe setOf(winOp, loseOp)
            checkNotNull(c.prefix().markers).metadata.committedSequence shouldBe initial + 2L
            val win = reservations.getValue(winOp)
            val loss = reservations.getValue(loseOp)
            verifySettledOperation(c, peerB, store, win, OperationOutcome.COMMITTED)
            verifySettledOperation(c, peerB, store, loss, OperationOutcome.CANCELLED)
            verifyQuotaRaceParticipantReceipts(c, peerB, store, winOp, loseOp)
            peerB.editorial.getOperator(author, c.workspaceId, siteId, winType, winId).editRevision shouldBe 2L
        } finally {
            pool.shutdownNow()
        }
        // Further changed replace refuses 409 content.quota; archive still succeeds.
        shouldThrow<DatapipelinesException> {
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                winType,
                RecordCommand.Replace(winId, 2L, "over-rev", faqPin, mapOf("question" to "Over", "answer" to "Over")),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_QUOTA
        peerA.editorial.executeSession(author, c.workspaceId, siteId, winType, RecordCommand.Archive(winId, 2L))
    }

    private fun verifyQuotaRaceParticipantReceipts(
        c: EditorialCluster,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        winOp: UUID,
        loseOp: UUID,
    ) {
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        val readySeq =
            checkNotNull(
                c
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            val j = ContentStoreJournal(db, store.schema)
            val w = j.readOperation(winOp).shouldNotBeNull()
            val l = j.readOperation(loseOp).shouldNotBeNull()
            w.outcome shouldBe OperationOutcome.COMMITTED
            l.outcome shouldBe OperationOutcome.CANCELLED
            setOf(w.reservedSequence, l.reservedSequence) shouldBe setOf(readySeq - 1L, readySeq)
            w.recordId.shouldNotBeNull()
            l.recordId.shouldBeNull()
            l.resultRevision.shouldBeNull()
        }
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, winOp) shouldBe "COMMITTED"
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, loseOp) shouldBe "CANCELLED"
    }

    private fun seedBulkRecords(
        store: ProvisionedContentStore,
        siteId: UUID,
        pin: RecordShapePin,
        count: Int,
    ) {
        val recTbl = ContentStoreContract.qualified(store.schema, "content_records")
        val revTbl = ContentStoreContract.qualified(store.schema, "content_record_revisions")
        store.openWriterConnection().use { db ->
            db.autoCommit = false
            val sql =
                "WITH ids AS (SELECT gen_random_uuid() AS id FROM generate_series(1, ?)), " +
                    "ins AS (INSERT INTO $recTbl (id, site_id, record_type, working_revision, published_revision, " +
                    "edit_revision, archived, created_by, created_at, updated_by, updated_at) " +
                    "SELECT id, ?, 'seed', 1, NULL, 1, FALSE, 'seed', NOW(), 'seed', NOW() FROM ids RETURNING id) " +
                    "INSERT INTO $revTbl (record_id, revision, shape_id, shape_version, working_slug, payload_json, " +
                    "author, created_at) " +
                    "SELECT id, 1, ?, ?, 's-' || row_number() OVER (), '{\"question\":\"q\",\"answer\":\"a\"}'::jsonb, " +
                    "'seed', NOW() FROM ins"
            db.prepareStatement(sql).use { st ->
                st.setInt(1, count)
                st.setObject(2, siteId)
                st.setObject(3, pin.shapeId)
                st.setInt(4, pin.shapeVersion)
                st.executeUpdate()
            }
            db.commit()
        }
    }

    private fun seedBulkRevisions(
        store: ProvisionedContentStore,
        recordId: UUID,
        pin: RecordShapePin,
        startRev: Int,
        count: Int,
    ) {
        val revTbl = ContentStoreContract.qualified(store.schema, "content_record_revisions")
        store.openWriterConnection().use { db ->
            db.autoCommit = false
            val sql =
                "INSERT INTO $revTbl (record_id, revision, shape_id, shape_version, working_slug, payload_json, author, created_at) " +
                    "SELECT ?, g, ?, ?, 'rev-host', '{\"question\":\"q\",\"answer\":\"a\"}'::jsonb, 'seed', NOW() " +
                    "FROM generate_series(?, ?) AS g"
            db.prepareStatement(sql).use { st ->
                st.setObject(1, recordId)
                st.setObject(2, pin.shapeId)
                st.setInt(3, pin.shapeVersion)
                st.setInt(4, startRev)
                st.setInt(5, startRev + count - 1)
                st.executeUpdate()
            }
            db.commit()
        }
    }

    fun runLabelOnlySwitchAndChannelIsolation(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("lbl")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerA, store, site)
            val v1 = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val v2 = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV2LabelOnlyJson(), v1.shapeId)
            val revMap = peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, v1, principal = c.mappingAdmin)
            c.insertPublicGrant(site.id, store.bindingId, "faq", v1, listOf("question", "answer"))

            val createV1 = RecordCommand.Create("orig", v1, mapOf("question" to "Q1", "answer" to "A1"), "k-orig")
            val recV1 = peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", createV1)
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", revMap, v2, principal = c.mappingAdmin)
            verifyPostSwitchReplaysAndFirstPublish(c, peerA, author, site.id, v1, v2, createV1, recV1.id)
            verifyRevokedReplaySameAndSecondPeerAndConstantChannelIsolation(c, peerA, peerB, author, site.id, v2, createV1, recV1.id)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyPostSwitchReplaysAndFirstPublish(
        c: EditorialCluster,
        peer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        v1: RecordShapePin,
        v2: RecordShapePin,
        createV1: RecordCommand.Create,
        recV1Id: UUID,
    ) {
        val seqBefore =
            checkNotNull(
                c
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", createV1).let {
            it.replayed shouldBe true
            it.id shouldBe recV1Id
        }
        shouldThrow<DatapipelinesException> {
            val changed = RecordCommand.Create("orig", v1, mapOf("question" to "CHANGED", "answer" to "A1"), "k-orig")
            peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", changed)
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        shouldThrow<DatapipelinesException> {
            val oldPinFresh = RecordCommand.Create("new-old-pin", v1, mapOf("question" to "Q", "answer" to "A"), "k-fresh")
            peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", oldPinFresh)
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        c
            .prefix()
            .markers
            ?.metadata
            ?.committedSequence shouldBe seqBefore

        val v2Cmd = RecordCommand.Create("v2-slug", v2, mapOf("question" to "Q2", "answer" to "A2"), "k-v2")
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", v2Cmd).created shouldBe true
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(recV1Id, 1L))
        peer.editorial
            .getOperator(author, c.workspaceId, siteId, "faq", recV1Id)
            .published
            .shouldNotBeNull()
            .shapeVersion shouldBe 1
    }

    @Suppress("LongParameterList")
    private fun verifyRevokedReplaySameAndSecondPeerAndConstantChannelIsolation(
        c: EditorialCluster,
        warmPeerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        v2: RecordShapePin,
        createV1: RecordCommand.Create,
        recV1Id: UUID,
    ) {
        val v2Shape = EditorialValidation.decodeShape(v2, PagesEditorialCoreScenarios.faqV2LabelOnlyJson(), c.presentation)
        // Warm cache on Peer A, then demote role + invalidate Peer A cache (as WorkspaceService.setMemberRole does).
        warmPeerA.editorial.listOperator(author, c.workspaceId, siteId, "faq").items shouldHaveSize 2
        EditorialMetaDb.runtimeJdbc.update("UPDATE workspace_members SET role = 'viewer' WHERE user_id = ?", author.userId)
        warmPeerA.authCache.invalidateMemberships(author.userId)
        for (p in listOf(warmPeerA, peerB)) {
            shouldThrow<DatapipelinesException> { p.editorial.executeSession(author, c.workspaceId, siteId, "faq", createV1) }.code shouldBe
                EditorialSessionAuthority.AUTH_FORBIDDEN
            shouldThrow<DatapipelinesException> { p.editorial.listOperator(author, c.workspaceId, siteId, "faq") }.code shouldBe
                EditorialSessionAuthority.AUTH_FORBIDDEN
            shouldThrow<DatapipelinesException> { p.editorial.getOperator(author, c.workspaceId, siteId, "faq", recV1Id) }.code shouldBe
                EditorialSessionAuthority.AUTH_FORBIDDEN
            shouldThrow<DatapipelinesException> {
                p.editorial.readWorkingPreview(
                    author,
                    c.workspaceId,
                    RecordBindingQuery(siteId, "faq", v2Shape, listOf("question", "answer"), many = true, required = true),
                    { true },
                    { true },
                )
            }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
        }

        // Constant-command channel isolation: IDENTICAL canonical command (same slug, shapeVersion, values, stableActor, idempotencyKey)
        // across consent:<id>:1, consent:<id>:2, and service:<id>:1 yields 3 distinct record IDs & create receipts!
        val caps = setOf(EditorialCapability.READ, EditorialCapability.EDIT)
        val constantCmd = RecordCommand.Create("const-ch-slug", v2, mapOf("question" to "ConstQ", "answer" to "ConstA"), "k-const-ch")
        val aConsent1 = ScopedActor(c.workspaceId, siteId, "faq", "shared-actor", "consent:c1:1", caps, false)
        val aConsent2 = ScopedActor(c.workspaceId, siteId, "faq", "shared-actor", "consent:c1:2", caps, false)
        val aService1 = ScopedActor(c.workspaceId, siteId, "faq", "shared-actor", "service:s1:1", caps, false)
        val d1 = peerB.editorial.executeDirect(aConsent1, constantCmd)
        val d2 = peerB.editorial.executeDirect(aConsent2, constantCmd)
        val d3 = peerB.editorial.executeDirect(aService1, constantCmd)
        setOf(d1.id, d2.id, d3.id) shouldHaveSize 3
        peerB.editorial.executeDirect(aConsent1, constantCmd).id shouldBe d1.id
        peerB.editorial.executeDirect(aConsent2, constantCmd).id shouldBe d2.id
        peerB.editorial.executeDirect(aService1, constantCmd).id shouldBe d3.id
    }

    fun runRolesGrantRevocationAndTwoPeerAdapterRemoval(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("roles")
            val eligible = PolicyPort { PolicyDecision.Approved }

            // Piece 5 (1351-r2.8): omitting real EditorialRecordService OR wrong protocol 2 fails enrolled startup.
            shouldThrow<DatapipelinesException> {
                c.startPeer("a", installEditorialWriter = false, verifyWriterInventoryOnStartup = true, policyPort = eligible)
            }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
            shouldThrow<DatapipelinesException> {
                c.startPeer("a", editorialProtocolVersion = 2, verifyWriterInventoryOnStartup = true, policyPort = eligible)
            }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING

            // Two enrolled peers without real EditorialRecordService (and with wrong protocol 2)
            // refuse enableSite before sites.enabled write.
            val peerAMissing =
                c.startPeer(
                    "a",
                    installEditorialWriter = false,
                    verifyWriterInventoryOnStartup = false,
                    policyPort = eligible,
                )
            val peerBMissing =
                c.startPeer(
                    "b",
                    installEditorialWriter = false,
                    verifyWriterInventoryOnStartup = false,
                    policyPort = eligible,
                )

            fun wrongProtocol(name: String) =
                c.startPeer(name, editorialProtocolVersion = 2, verifyWriterInventoryOnStartup = false, policyPort = eligible)
            val peerAWrongProto = wrongProtocol("a")
            val peerBWrongProto = wrongProtocol("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerAMissing.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerAMissing, store, site)

            listOf(peerAMissing, peerBMissing, peerAWrongProto, peerBWrongProto).forEach { p ->
                shouldThrow<DatapipelinesException> { p.siteCommands.enableSite(c.workspaceId, site.id, rev1) }.code shouldBe
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING
                val unchanged = "SELECT NOT enabled AND revision = ? FROM sites WHERE id = ?"
                EditorialMetaDb.runtimeJdbc.queryForObject(unchanged, Boolean::class.java, rev1, site.id) shouldBe true
            }

            // Restoring real EditorialRecordService on both peers admits startup, enableSite,
            // and a real persisted Create read back on Peer B.
            val peerA = c.startPeer("a", installEditorialWriter = true, policyPort = eligible)
            val peerB = c.startPeer("b", installEditorialWriter = true, policyPort = eligible)
            val revEnabled = peerA.siteCommands.enableSite(c.workspaceId, site.id, rev1)
            val enabled = "SELECT enabled FROM sites WHERE id = ?"
            EditorialMetaDb.runtimeJdbc.queryForObject(enabled, Boolean::class.java, site.id) shouldBe true
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", revEnabled, faqPin, principal = c.mappingAdmin)
            val grantId = c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))
            verifyFullRolesMatrixAndGrantRevocation(c, peerA, peerB, author, site.id, faqPin, grantId, store)
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyFullRolesMatrixAndGrantRevocation(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        grantId: UUID,
        store: ProvisionedContentStore,
    ) {
        val faqShape = EditorialValidation.decodeShape(faqPin, PagesEditorialCoreScenarios.faqV1Json(), c.presentation)
        val previewQ = RecordBindingQuery(siteId, "faq", faqShape, listOf("question", "answer"), many = true, required = true)
        val wsAdmin = c.seedUser(WorkspaceRole.WORKSPACE_ADMIN)
        val superAdmin = c.seedUser(role = null, superAdmin = true)
        val viewer = c.seedUser(WorkspaceRole.VIEWER)
        val promoter = c.seedUser(WorkspaceRole.PROMOTER)

        // Walk every allowed role (author, workspace_admin, super_admin) across ALL action rows:
        // Create, Replace, listOperator, getOperator, readWorkingPreview, Publish, Withdraw, Archive.
        for ((idx, principal) in listOf(author, wsAdmin, superAdmin).withIndex()) {
            val created =
                peerA.editorial.executeSession(
                    principal,
                    c.workspaceId,
                    siteId,
                    "faq",
                    RecordCommand.Create("role-$idx", faqPin, mapOf("question" to "Q$idx", "answer" to "A$idx"), "kr-$idx"),
                )

            fun snapshot() = peerB.editorial.getOperator(principal, c.workspaceId, siteId, "faq", created.id)
            val initial = snapshot()
            initial.createdBy shouldBe principal.userId.toString()
            initial.updatedBy shouldBe initial.createdBy
            initial.createdAt shouldBe initial.updatedAt
            peerB.editorial
                .listOperator(principal, c.workspaceId, siteId, "faq")
                .items
                .any { it.id == created.id } shouldBe true
            snapshot() shouldBe initial
            peerB.editorial.readWorkingPreview(principal, c.workspaceId, previewQ, { true }, { true }).rows.any {
                it.recordId == created.id
            } shouldBe true
            snapshot() shouldBe initial
            val edits =
                listOf(
                    RecordCommand.Replace(created.id, 1L, "role-$idx", faqPin, mapOf("question" to "Q${idx}b", "answer" to "A${idx}b")),
                    RecordCommand.Publish(created.id, 2L),
                    RecordCommand.Withdraw(created.id, 3L),
                    RecordCommand.Archive(created.id, 4L),
                )
            var previous = initial
            for ((index, command) in edits.withIndex()) {
                val receipt = peerA.editorial.executeSession(principal, c.workspaceId, siteId, "faq", command)
                receipt.editRevision shouldBe index + 2L
                receipt.publishedRevision shouldBe if (command is RecordCommand.Publish) 2L else null
                val next = snapshot()
                next.createdAt shouldBe initial.createdAt
                next.createdBy shouldBe initial.createdBy
                next.updatedBy shouldBe principal.userId.toString()
                (next.updatedAt > previous.updatedAt) shouldBe true
                previous = next
            }
            previous.archived shouldBe true
            val revisions = ContentStoreContract.qualified(store.schema, "content_record_revisions")
            val creators =
                EditorialMetaDb.adminJdbc.queryForList(
                    "SELECT author FROM $revisions WHERE record_id = ? ORDER BY revision",
                    String::class.java,
                    created.id,
                )
            creators shouldBe listOf(initial.createdBy, initial.createdBy)
        }

        // Keep one live published record for denied-role/channel checks and grant revocation.
        val live =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("live-role", faqPin, mapOf("question" to "QL", "answer" to "AL"), "kr-live"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(live.id, 1L))
        val seqBeforeDenied =
            checkNotNull(
                c
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )

        val completeState = editorialState(c, store)
        val unchanged: () -> Unit = { editorialState(c, store) shouldBe completeState }
        // Denied member roles (viewer, promoter) fail across ALL rows with 0 effects & 0 operation rows.
        for (denied in listOf(viewer, promoter)) {
            assertAllActionsDenied(
                peerA,
                denied,
                c.workspaceId,
                siteId,
                live.id,
                faqPin,
                previewQ,
                EditorialSessionAuthority.AUTH_FORBIDDEN,
                unchanged,
            )
        }
        // Denied non-session channels & kinds fail across ALL rows with 0 effects & 0 operation rows.
        val deniedChannels =
            listOf(
                author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.ENDPOINT, keyRole = KeyRole.API_CALLER),
                author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.SERVER, keyRole = KeyRole.PROMOTION_RECEIVER),
                author.copy(authMethod = AuthMethod.PROMOTION, keyKind = ApiKeyKind.SERVER, keyRole = KeyRole.PROMOTION_RECEIVER),
                author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.MCP, keyRole = KeyRole.AUTHOR),
                author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.MCP, keyRole = KeyRole.PROMOTER),
                author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.MCP, keyRole = KeyRole.WORKSPACE_ADMIN),
                author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.DASHBOARD, keyRole = KeyRole.DASHBOARD_VIEWER),
                author.copy(authMethod = AuthMethod.SYSTEM, keyKind = null, keyRole = null),
            )
        for (channelPrincipal in deniedChannels) {
            assertAllActionsDenied(
                peerA,
                channelPrincipal,
                c.workspaceId,
                siteId,
                live.id,
                faqPin,
                previewQ,
                EditorialSessionAuthority.AUTH_SESSION_REQUIRED,
                unchanged,
            )
        }
        c
            .prefix()
            .markers
            ?.metadata
            ?.committedSequence shouldBe seqBeforeDenied

        val revoked = AtomicBoolean(false)
        shouldThrow<DatapipelinesException> {
            peerA.editorial.readPublicBinding(
                c.workspaceId,
                previewQ,
                requireSiteEnabled = true,
                deadlineMs = 150L,
                hooks =
                    EditorialHooks(
                        beforePublicDisclosure = {
                            EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                            if (revoked.compareAndSet(false, true)) {
                                EditorialMetaDb.runtimeJdbc.update(
                                    "UPDATE site_exposure_grants SET enabled = FALSE WHERE grant_id = ?",
                                    grantId,
                                )
                            }
                        },
                    ),
            )
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
    }

    @Suppress("LongParameterList")
    private fun assertAllActionsDenied(
        peer: PeerNode,
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        siteId: UUID,
        liveId: UUID,
        faqPin: RecordShapePin,
        previewQ: RecordBindingQuery,
        expectedCode: String,
        unchanged: () -> Unit,
    ) {
        shouldThrow<DatapipelinesException> { peer.editorial.listOperator(principal, workspaceId, siteId, "faq") }.code shouldBe
            expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> { peer.editorial.getOperator(principal, workspaceId, siteId, "faq", liveId) }.code shouldBe
            expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> {
            peer.editorial.readWorkingPreview(principal, workspaceId, previewQ, { true }, { true })
        }.code shouldBe expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(
                principal,
                workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("denied-c", faqPin, mapOf("question" to "Q", "answer" to "A"), "k-den-${UUID.randomUUID()}"),
            )
        }.code shouldBe expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(
                principal,
                workspaceId,
                siteId,
                "faq",
                RecordCommand.Replace(liveId, 2L, "denied-r", faqPin, mapOf("question" to "Q", "answer" to "A")),
            )
        }.code shouldBe expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(principal, workspaceId, siteId, "faq", RecordCommand.Publish(liveId, 2L))
        }.code shouldBe expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(principal, workspaceId, siteId, "faq", RecordCommand.Withdraw(liveId, 2L))
        }.code shouldBe expectedCode
        unchanged()
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(principal, workspaceId, siteId, "faq", RecordCommand.Archive(liveId, 2L))
        }.code shouldBe expectedCode
        unchanged()
    }

    fun runSelectionServiceRetainedPinsAndStockControls(tempDir: Path) {
        listOf(false, true).forEach { archiveSecond ->
            verifyBoundShapeDiscardHistory(tempDir.resolve(if (archiveSecond) "arc" else "wd"), archiveSecond)
        }
        verifyUnhealthyStoreAndZeroMemberWitnessRefusal(tempDir.resolve("unhealthy"))
        verifyNeverEnrolledStockDiscardAndPurgeWithPinRaces()
    }

    private fun verifyBoundShapeDiscardHistory(
        dir: Path,
        archiveSecond: Boolean,
    ) {
        EditorialCluster(dir).use { c ->
            val store = c.provisionAndRegisterStore(if (archiveSecond) "pin_a" else "pin_w")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerA, store, site)
            val v1 = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val v2 = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV2OptionalFieldJson(), v1.shapeId)
            val unused = c.releaseShape(peerA, author.userId, "Unused", PagesEditorialCoreScenarios.faqV1Json("Unused"))
            val revMap = peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, v1, principal = c.mappingAdmin)
            val v1Vals = mapOf("question" to "Q1", "answer" to "A1")
            val rec = peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Create("p1", v1, v1Vals, "k1"))
            peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 1L))
            peerA.mapping.setMapping(
                c.workspaceId,
                site.id,
                "faq",
                revMap,
                v2,
                principal = c.mappingAdmin,
                approval = PublicWideningApproval(c.workspaceId, site.id, "faq", v2, setOf("summary")),
            )
            val v2Vals = mapOf("question" to "Q2", "answer" to "A2")
            peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Replace(rec.id, 2L, "p1", v2, v2Vals))
            val endCmd = if (archiveSecond) RecordCommand.Archive(rec.id, 3L) else RecordCommand.Withdraw(rec.id, 3L)
            peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", endCmd)

            val v1Addr = DesignAddress(c.workspaceId, DesignKind.SHAPE, v1.shapeId)
            shouldThrow<DatapipelinesException> {
                peerA.selection.commit(SelectionCommand(v1Addr, DesignTransition.DISCARD, expectedOf(peerA, v1Addr, 1), author.userId))
            }.code shouldBe PagesErrorCodes.SHAPE_CONFLICT
            peerB.designWriter.locked(v1Addr) { db ->
                PostgresDesignRepository(db, peerB.compat, true).find(v1Addr, 1)?.status?.name shouldBe "RELEASED"
                Unit
            }
            peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
                EditorialRecordRepository(db, store.schema).hasRetainedShapePin(v1.shapeId, 1) shouldBe true
            }
            val unusedAddr = DesignAddress(c.workspaceId, DesignKind.SHAPE, unused.shapeId)
            peerA.selection.commit(SelectionCommand(unusedAddr, DesignTransition.DISCARD, expectedOf(peerA, unusedAddr, 1), author.userId))
            peerB.designWriter.locked(unusedAddr) { db ->
                PostgresDesignRepository(db, peerB.compat, true).find(unusedAddr, 1)?.status?.name shouldBe "DISCARDED"
                Unit
            }
        }
    }

    @Suppress("LongMethod")
    private fun verifyUnhealthyStoreAndZeroMemberWitnessRefusal(dir: Path) {
        // (i) Unhealthy/disposed content store refuses bound shape discard and purge (503),
        // keeping the shape RELEASED on Peer B.
        EditorialCluster(dir.resolve("disposed")).use { c ->
            val store = c.provisionAndRegisterStore("unhlth")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            c.attachSite(peerA, store, site)
            val sPin = c.releaseShape(peerA, author.userId, "UnhealthyShape", PagesEditorialCoreScenarios.faqV1Json("UnhealthyShape"))
            val addr = DesignAddress(c.workspaceId, DesignKind.SHAPE, sPin.shapeId)
            val exp = expectedOf(peerA, addr, 1)

            peerA.pools.dispose(store.bindingId)
            for (op in listOf(DesignTransition.DISCARD, DesignTransition.PURGE)) {
                shouldThrow<DatapipelinesException> {
                    peerA.selection.commit(SelectionCommand(addr, op, exp, author.userId))
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            }
            peerB.designWriter.locked(addr) { db ->
                PostgresDesignRepository(db, peerB.compat, true).find(addr, 1)?.status?.name shouldBe "RELEASED"
                Unit
            }
        }

        // (ii) Enrolled deployment with zero operational members refuses removal when witness membership verification fails (503).
        EditorialCluster(dir.resolve("zeromem")).use { c ->
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val shapeId = UUID.randomUUID()
            val addr = DesignAddress(c.workspaceId, DesignKind.SHAPE, shapeId)
            peer.designCommands.save(DesignEdit(addr, author.userId, null), PagesEditorialCoreScenarios.faqV1Json("ZeroMemShape"))
            val expDraft = expectedOf(peer, addr, 1)
            peer.selection.commit(SelectionCommand(addr, DesignTransition.RELEASE, expDraft, author.userId))
            val expRel = expectedOf(peer, addr, 1)

            // Build a peer whose witness observe fails verification on an enrolled deployment with zero operational members.
            val failingContinuity =
                WorkspaceContinuity(
                    c.installation,
                    { throw IllegalStateException("Witness unreachable") },
                    { emptyMap() },
                )
            val failCompat = DesignCompatibility(c.fleet, failingContinuity, c.authority)
            val failWriter =
                DesignWriter(
                    MetadataWriterGuard.NONE,
                    EditorialMetaDb.runtimeTx,
                    EditorialMetaDb.runtimeJdbc,
                    DesignFleetFence(EditorialMetaDb.runtimeJdbc, 4),
                    failCompat,
                )
            val comp =
                DesignCompilation(
                    Pages.compiler(),
                    mockk<PipelineRepository>(),
                    ClosedDesignReader(),
                    DesignLimits(),
                    PagesPresentations.productionDefault(null),
                )
            val failCmds = DesignCommands(failWriter, comp, failCompat, true, RefusingProtectedSelectionPort(), null)
            val failSel = SelectionService(failCmds, PageReleaseService(failCmds), ShapeReleaseService(failCmds))
            for (op in listOf(DesignTransition.DISCARD, DesignTransition.PURGE)) {
                shouldThrow<DatapipelinesException> {
                    failSel.commit(SelectionCommand(addr, op, expRel, author.userId))
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            }
            peer.designWriter.locked(addr) { db ->
                PostgresDesignRepository(db, peer.compat, true).find(addr, 1)?.status?.name shouldBe "RELEASED"
                Unit
            }
        }
    }

    @Suppress("LongMethod")
    private fun verifyNeverEnrolledStockDiscardAndPurgeWithPinRaces() {
        val stockWs = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Stock')",
            stockWs,
            "stock-$stockWs",
        )
        SharedE2e.insertHumanUser(
            jdbc = EditorialMetaDb.runtimeJdbc,
            id = actorId,
            email = "stock-$actorId@example.invalid",
            displayName = "U",
            provider = "oidc",
            providerSubject = actorId.toString(),
            isActive = true,
            isAdmin = false,
        )
        val buildBytes = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
        val compat = DesignCompatibility(PagesCapabilities.verifyBuild(buildBytes))
        compat.continuity.shouldBeNull()
        compat.contentStores.shouldBeNull()

        fun stockPeer(): Triple<DesignWriter, DesignCommands, SelectionService> {
            val w =
                DesignWriter(
                    MetadataWriterGuard.NONE,
                    EditorialMetaDb.runtimeTx,
                    EditorialMetaDb.runtimeJdbc,
                    DesignFleetFence(EditorialMetaDb.runtimeJdbc, 4),
                    compat,
                )
            val comp =
                DesignCompilation(
                    Pages.compiler(),
                    mockk<PipelineRepository>(),
                    ClosedDesignReader(),
                    DesignLimits(),
                    PagesPresentations.productionDefault(null),
                )
            val cmds = DesignCommands(w, comp, compat, true, RefusingProtectedSelectionPort(), null)
            return Triple(w, cmds, SelectionService(cmds, PageReleaseService(cmds), ShapeReleaseService(cmds)))
        }
        val (writerA, cmdsA, selA) = stockPeer()
        val (writerB, cmdsB, selB) = stockPeer()

        fun expOf(
            w: DesignWriter,
            addr: DesignAddress,
            ver: Int,
        ): ExpectedDesign =
            w.locked(addr) { db ->
                val f = requireNotNull(PostgresDesignRepository(db, compat, true).find(addr, ver))
                ExpectedDesign(f.version, f.digest, f.head.revision)
            }

        // 1. Eligible discard (RELEASED -> DISCARDED) & eligible purge (DRAFT -> removed) with Peer B readback, 0 ops.
        for (op in listOf(DesignTransition.DISCARD, DesignTransition.PURGE)) {
            val addr = DesignAddress(stockWs, DesignKind.SHAPE, UUID.randomUUID())
            cmdsA.save(DesignEdit(addr, actorId, null), PagesEditorialCoreScenarios.faqV1Json("Stock_${op.name}"))
            if (op == DesignTransition.DISCARD) {
                selA.commit(SelectionCommand(addr, DesignTransition.RELEASE, expOf(writerA, addr, 1), actorId))
            }
            selA.commit(SelectionCommand(addr, op, expOf(writerA, addr, 1), actorId)).currentVersion.shouldBeNull()
            writerB.locked(addr) { db ->
                val found = PostgresDesignRepository(db, compat, true).find(addr, 1)
                if (op == DesignTransition.DISCARD) found?.status?.name shouldBe "DISCARDED" else found.shouldBeNull()
                Unit
            }
        }

        // 2. Private pin writer racing removal in BOTH orders (pin first -> removal 409; removal first -> pin writer fails).
        for (op in listOf(DesignTransition.DISCARD, DesignTransition.PURGE)) {
            val shapeName = "RaceShape_${op.name}"
            val shapeAddr = DesignAddress(stockWs, DesignKind.SHAPE, UUID.randomUUID())
            cmdsA.save(DesignEdit(shapeAddr, actorId, null), PagesEditorialCoreScenarios.faqV1Json(shapeName))
            if (op == DesignTransition.DISCARD) {
                selA.commit(SelectionCommand(shapeAddr, DesignTransition.RELEASE, expOf(writerA, shapeAddr, 1), actorId))
            }
            val shapeExp = expOf(writerA, shapeAddr, 1)
            val expectedStatus = if (op == DesignTransition.DISCARD) "RELEASED" else "DRAFT"

            // Order 1: private page pins shape first -> removal refuses 409 shape.conflict, shape stays intact on Peer B.
            val pageAddr = DesignAddress(stockWs, DesignKind.PAGE, UUID.randomUUID())
            val pageBody =
                """{"access_policy":"public-directory","bindings":{"faq":{"cardinality":"many","records":"$shapeName@1/public",""" +
                    """"required":true,"type":"faq"}},"demo":{"inputs":{},"rows":{"faq":[{"answer":"A","question":"Q"}]}},""" +
                    """"layout":"single-column@1","metadata":{"description":"D","index":true},"name":"PinPage_${op.name}", """ +
                    """"parameters":{},"route":"/pin-${op.name.lowercase()}","site":"community","slots":{"main":[{"binding":"faq",""" +
                    """"component":"table@1","id":"entries","props":{"caption":"C","columns":[{"field":"question","label":"Q"}]}}]},""" +
                    """"theme":{"preset":"light"},"title":"Pin"}"""
            cmdsB.save(DesignEdit(pageAddr, actorId, null), pageBody.toByteArray())
            shouldThrow<DatapipelinesException> {
                selA.commit(SelectionCommand(shapeAddr, op, shapeExp, actorId))
            }.code shouldBe PagesErrorCodes.SHAPE_CONFLICT
            writerB.locked(shapeAddr) { db ->
                PostgresDesignRepository(db, compat, true).find(shapeAddr, 1)?.status?.name shouldBe expectedStatus
                Unit
            }

            // Order 2: removal wins first on a fresh shape -> subsequent page save pinning it fails!
            val shape2Name = "RaceShape2_${op.name}"
            val shape2Addr = DesignAddress(stockWs, DesignKind.SHAPE, UUID.randomUUID())
            cmdsA.save(DesignEdit(shape2Addr, actorId, null), PagesEditorialCoreScenarios.faqV1Json(shape2Name))
            if (op == DesignTransition.DISCARD) {
                selA.commit(SelectionCommand(shape2Addr, DesignTransition.RELEASE, expOf(writerA, shape2Addr, 1), actorId))
            }
            selA.commit(SelectionCommand(shape2Addr, op, expOf(writerA, shape2Addr, 1), actorId))
            val page2Addr = DesignAddress(stockWs, DesignKind.PAGE, UUID.randomUUID())
            val page2Body = pageBody.replace(shapeName, shape2Name).replace("PinPage_", "PinPage2_")
            shouldThrow<DatapipelinesException> {
                cmdsB.save(DesignEdit(page2Addr, actorId, null), page2Body.toByteArray())
            }
        }
        // Zero site_operations rows written for never-enrolled stock workspace.
        try {
            EditorialMetaDb.runtimeJdbc.queryForObject(
                "SELECT count(*) FROM site_operations WHERE workspace_id = ?",
                Int::class.java,
                stockWs,
            ) shouldBe 0
        } finally {
            EditorialMetaDb.adminJdbc.update("UPDATE public.pages SET current_version = NULL WHERE workspace_id = ?", stockWs)
            EditorialMetaDb.adminJdbc.update("UPDATE public.shapes SET current_version = NULL WHERE workspace_id = ?", stockWs)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.page_versions WHERE workspace_id = ?", stockWs)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.pages WHERE workspace_id = ?", stockWs)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.shape_versions WHERE workspace_id = ?", stockWs)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.shapes WHERE workspace_id = ?", stockWs)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.workspaces WHERE id = ?", stockWs)
        }
    }

    private fun expectedOf(
        peer: PeerNode,
        addr: DesignAddress,
        version: Int,
    ): ExpectedDesign =
        peer.designWriter.locked(addr) { db ->
            val found = requireNotNull(PostgresDesignRepository(db, peer.compat, true).find(addr, version))
            ExpectedDesign(found.version, found.digest, found.head.revision)
        }
}
