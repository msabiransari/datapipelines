package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID

/**
 * Direct `:modules:pages` PostgreSQL verification of `RecordService`, `EditorialRecordRepository`,
 * `EditorialBindingReader`, and `ContentStoreJournal.settlePeer` against P4's shipped `content-store/v1/install.sql`.
 */
@Suppress("LargeClass")
class EditorialRecordRepositoryPostgresTest {
    private val presentation = PagesPresentations.productionDefault(null)
    private val faqPinV1 = RecordShapePin(UUID.randomUUID(), 1, "FaqEntry", "a".repeat(64))
    private val faqPinV2 = RecordShapePin(faqPinV1.shapeId, 2, "FaqEntry", "b".repeat(64))
    private val faqV1 =
        EditorialValidation.decodeShape(
            faqPinV1,
            shapeJson(
                "FaqEntry",
                """{"id":"question","label":"Question","type":"STRING","nullable":false},""" +
                    """{"id":"answer","label":"Answer","type":"STRING","nullable":false},""" +
                    """{"id":"editor_note","label":"Editor note","type":"STRING","nullable":true}""",
                publicIds = listOf("question", "answer"),
                editorIds = listOf("question", "answer", "editor_note"),
            ),
            presentation,
        )
    private val faqV2 =
        EditorialValidation.decodeShape(
            faqPinV2,
            shapeJson(
                "FaqEntry",
                """{"id":"question","label":"Question text","type":"STRING","nullable":false},""" +
                    """{"id":"answer","label":"Answer text","type":"STRING","nullable":false},""" +
                    """{"id":"summary","label":"Summary","type":"STRING","nullable":true},""" +
                    """{"id":"editor_note","label":"Note","type":"STRING","nullable":true}""",
                publicIds = listOf("question", "answer", "summary"),
                editorIds = listOf("question", "answer", "summary", "editor_note"),
            ),
            presentation,
        )
    private val shapes: (UUID, Int) -> EditorialShape = { id, version ->
        when {
            id == faqPinV1.shapeId && version == 1 -> faqV1
            id == faqPinV2.shapeId && version == 2 -> faqV2
            else -> error("Unknown shape $id@$version")
        }
    }

    @Test
    fun `RecordService exercises create replay, replace, publish, withdraw, archive, pins and operator views`() {
        val store = provisionStore()
        val service = RecordService()
        val siteId = UUID.randomUUID()
        val actor1 = fullActor(store.workspaceId, siteId, "actor-1", EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION)
        val actor2 = fullActor(store.workspaceId, siteId, "actor-2", EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION)

        store.withWriter { db ->
            val ctx = writeCtx(db, store, faqV1)
            val created = createFaq(service, actor1, ctx, "k1", "q-one", "Q1?", "A1", "canary-note")
            created.created shouldBe true
            created.replayed shouldBe false
            created.editRevision shouldBe 1L
            created.publishedRevision.shouldBeNull()
            service.counters.writes.get() shouldBe 1L

            // Concurrent replay with equivalent canonical body returns ConcurrentCreateReplay matching digest.
            val replayCmd =
                RecordCommand.Create(
                    slug = "q-one",
                    shapeVersion = faqPinV1,
                    values = mapOf("answer" to "A1", "question" to "Q1?", "editor_note" to "canary-note"),
                    idempotencyKey = "k1",
                )
            val replayOutcome = service.execute(actor1, replayCmd, ctx) as RecordService.ExecutionOutcome.ConcurrentCreateReplay
            replayOutcome.existing.recordId shouldBe created.id
            replayOutcome.existing.commandDigest shouldBe replayOutcome.submittedDigest

            // Distinct channelActorRevision creates a second distinct record with same actor/key/body.
            val consentActor = fullActor(store.workspaceId, siteId, "actor-1", "consent:c1:1")
            val created2 = createFaq(service, consentActor, ctx, "k1", "q-two", "Q1?", "A1", "canary-note")
            created2.created shouldBe true
            (created2.id != created.id) shouldBe true

            verifyReplacePublishWithdrawArchive(service, actor1, actor2, ctx, store, siteId, created.id)
            verifyOperatorListAndDetail(service, db, store.schema, actor1, created.id, created2.id)
            verifyRetainedPinAndUnsettledChecks(db, store.schema, siteId)
        }
    }

    @Test
    fun `EditorialBindingReader exercises working preview, published reader, lookahead, byte caps and sitemap`() {
        val store = provisionStore()
        val service = RecordService()
        val siteId = UUID.randomUUID()
        val actor = fullActor(store.workspaceId, siteId, "actor-1", EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION)

        val ids =
            store.withWriter { db ->
                val ctx = writeCtx(db, store, faqV1)
                val r1 = createFaq(service, actor, ctx, "k1", "alpha", "Q-alpha", "A-alpha", "secret-alpha")
                val r2 = createFaq(service, actor, ctx, "k2", "beta", "Q-beta", "A-beta", "secret-beta")
                val r3 = createFaq(service, actor, ctx, "k3", "gamma", "Q-gamma", "A-gamma", "secret-gamma")
                service.execute(actor, RecordCommand.Publish(r1.id, 1L), ctx)
                service.execute(actor, RecordCommand.Publish(r2.id, 1L), ctx)
                service.execute(
                    actor,
                    RecordCommand.Replace(
                        r1.id,
                        2L,
                        "gamma",
                        faqPinV1,
                        mapOf("question" to "Q-alpha-working", "answer" to "A-alpha-working", "editor_note" to "draft-canary"),
                    ),
                    ctx,
                )
                Triple(r1.id, r2.id, r3.id)
            }

        verifyWorkingPreview(service, store, actor, siteId, ids.first)
        verifyPublishedBindingAndErrors(service, store, siteId)
        verifySitemapAndSettlePeer(service, store, siteId)
        verifyStreamingOptionalOverflow(service, store, actor, siteId)
        verifyCompactUtf8Lookahead(service, store, siteId)
        verifySitemapOverflowAndStatementTimeout(service, store, siteId)
    }

    private fun verifyStreamingOptionalOverflow(
        service: RecordService,
        store: ProvisionedStore,
        actor: ScopedActor,
        siteId: UUID,
    ) {
        val largeType = "big"
        val bigActor = actor.copy(recordType = largeType)
        store.withWriter { db ->
            val ctx = writeCtx(db, store, faqV1)
            val created = createFaq(service, bigActor, ctx, "k-big", "huge-row", "L".repeat(3_500), "A".repeat(3_500), null)
            service.execute(bigActor, RecordCommand.Publish(created.id, 1L), ctx)
        }
        store.withReader { db ->
            val reqQ = RecordBindingQuery(siteId, largeType, faqV1, listOf("question"), many = true, required = true, maxSourceBytes = 128L)
            shouldThrow<DatapipelinesException> { service.readPublished(db, store.schema, reqQ, presentation) }.code shouldBe
                PagesErrorCodes.PAGE_BINDING_INVALID
            val optRes = service.readPublished(db, store.schema, reqQ.copy(required = false), presentation)
            optRes.optionalBindingFailed shouldBe true
            optRes.optionalFailureCode shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
            optRes.rows.shouldBeEmpty()
            val projOver =
                RecordBindingQuery(
                    siteId,
                    largeType,
                    faqV1,
                    listOf("question"),
                    many = true,
                    required = false,
                    maxSourceBytes = 100_000L,
                    maxProjectedBytes = 128L,
                )
            shouldThrow<DatapipelinesException> { service.readPublished(db, store.schema, projOver, presentation) }.code shouldBe
                PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        }
        verifyBoundedTransfer(service, store, siteId, bigActor)
    }

    private fun verifyBoundedTransfer(
        service: RecordService,
        store: ProvisionedStore,
        siteId: UUID,
        actor: ScopedActor,
    ) {
        val query =
            RecordBindingQuery(siteId, actor.recordType, faqV1, listOf("question"), many = true, required = true, maxSourceBytes = 128L)
        val revisions = ContentStoreContract.qualified(store.schema, "content_record_revisions")
        val published = ContentStoreContract.qualified(store.schema, "published_content_records")
        val records = ContentStoreContract.qualified(store.schema, "content_records")
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
            val ids = "SELECT id FROM $records WHERE record_type = 'big'"
            val body = "jsonb_build_object('question', repeat('x', 65536), 'answer', 'a')"
            db.createStatement().use {
                it.executeUpdate("UPDATE $revisions SET payload_json = $body WHERE record_id IN ($ids)") shouldBe 1
                it.executeUpdate("UPDATE $published SET public_payload_json = $body WHERE record_id IN ($ids)") shouldBe 1
            }
        }
        store.withWriter { db ->
            verifyObservedPayload(db, query) { conn, q ->
                service.readWorkingPreview(
                    actor = actor.copy(recordType = q.recordType),
                    db = conn,
                    schema = store.schema,
                    query = q,
                    presentation = presentation,
                    activeShape = faqV1,
                    shapeLoader = { _, _ -> faqV1 },
                )
            }
        }
        store.withReader { db ->
            verifyObservedPayload(db, query) { conn, q -> service.readPublished(conn, store.schema, q, presentation) }
        }
    }

    private fun verifyObservedPayload(
        db: Connection,
        query: RecordBindingQuery,
        read: (Connection, RecordBindingQuery) -> RecordBindingResult,
    ) {
        val lengths = mutableListOf<Int?>()
        val observed = observeJdbc(db) { lengths += it.getBytes("payload")?.size }
        shouldThrow<DatapipelinesException> { read(observed, query) }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        val optional = read(observed, query.copy(required = false))
        optional.optionalBindingFailed shouldBe true
        optional.rows.shouldBeEmpty()
        lengths shouldBe listOf(null, null)
        val control = read(observed, query.copy(recordType = "faq", maxSourceBytes = 65536L))
        control.rows.isNotEmpty() shouldBe true
        lengths.drop(2).any { it != null && it > 0 } shouldBe true
    }

    private inline fun <reified T> observeJdbc(
        target: T,
        noinline observe: (java.sql.ResultSet) -> Unit,
    ): T =
        java.lang.reflect.Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            val result =
                try {
                    method.invoke(target, *(args ?: emptyArray()))
                } catch (wrapped: java.lang.reflect.InvocationTargetException) {
                    throw wrapped.targetException
                }
            when {
                result is java.sql.PreparedStatement && args?.firstOrNull().toString().contains(" AS payload,") -> {
                    observeStatement(result, observe)
                }

                result is java.sql.ResultSet -> {
                    observeRows(result, observe)
                }

                target is java.sql.ResultSet && method.name == "next" && result == true -> {
                    observe(target)
                    result
                }

                else -> {
                    result
                }
            }
        } as T

    private fun observeStatement(
        st: java.sql.PreparedStatement,
        observe: (java.sql.ResultSet) -> Unit,
    ) = observeJdbc(st, observe)

    private fun observeRows(
        rs: java.sql.ResultSet,
        observe: (java.sql.ResultSet) -> Unit,
    ) = observeJdbc(rs, observe)

    private fun verifyCompactUtf8Lookahead(
        service: RecordService,
        store: ProvisionedStore,
        siteId: UUID,
    ) {
        val independentSourceBytes =
            """{"answer":"A-alpha","question":"Q-alpha"}""".toByteArray(Charsets.UTF_8).size.toLong() +
                """{"answer":"A-beta","question":"Q-beta"}""".toByteArray(Charsets.UTF_8).size.toLong()
        val independentProjectedBytes =
            """{"answer":"A-alpha","question":"Q-alpha","summary":null}""".toByteArray(Charsets.UTF_8).size.toLong() +
                """{"answer":"A-beta","question":"Q-beta","summary":null}""".toByteArray(Charsets.UTF_8).size.toLong()
        store.withReader { db ->
            val fitQ =
                RecordBindingQuery(
                    siteId = siteId,
                    recordType = "faq",
                    shape = faqV2,
                    fields = listOf("question", "answer", "summary"),
                    many = true,
                    required = true,
                    pageSize = 1,
                    page = 1,
                    maxSourceBytes = independentSourceBytes,
                    maxProjectedBytes = independentProjectedBytes,
                )
            val fit = service.readPublished(db, store.schema, fitQ, presentation)
            fit.rows shouldHaveSize 1
            fit.hasNext shouldBe true
            fit.sourceBytes shouldBe independentSourceBytes
            fit.projectedBytes shouldBe independentProjectedBytes
            shouldThrow<DatapipelinesException> {
                service.readPublished(db, store.schema, fitQ.copy(maxSourceBytes = independentSourceBytes - 1L), presentation)
            }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
            shouldThrow<DatapipelinesException> {
                service.readPublished(db, store.schema, fitQ.copy(maxProjectedBytes = independentProjectedBytes - 1L), presentation)
            }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        }
    }

    private fun verifySitemapOverflowAndStatementTimeout(
        service: RecordService,
        store: ProvisionedStore,
        siteId: UUID,
    ) {
        store.withReader { db ->
            val urlOver =
                service.readPublishedSitemap(
                    db,
                    store.schema,
                    siteId,
                    "faq",
                    "/faq/",
                    emptySet(),
                    maxUrls = 1,
                    maxBytes = 1024L,
                    deadlineNanos = System.nanoTime() + 5_000_000_000L,
                )
            urlOver.complete shouldBe false
            urlOver.entries.shouldBeEmpty()
            urlOver.byteCount shouldBe 0L

            val exactAlphaBytes = "/faq/alpha".toByteArray(Charsets.UTF_8).size.toLong()
            val byteOver =
                service.readPublishedSitemap(
                    db,
                    store.schema,
                    siteId,
                    "faq",
                    "/faq/",
                    emptySet(),
                    maxUrls = 10,
                    maxBytes = exactAlphaBytes,
                    deadlineNanos = System.nanoTime() + 5_000_000_000L,
                )
            byteOver.complete shouldBe false
            byteOver.entries.shouldBeEmpty()
            byteOver.byteCount shouldBe 0L
        }

        // Delayed SQL statement timeout (PostgreSQL 57014) under ACCESS EXCLUSIVE table lock returns 503 page.unavailable.
        val pubTbl = ContentStoreContract.qualified(store.schema, "published_content_records")
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { locker ->
            locker.autoCommit = false
            locker.createStatement().use { it.execute("LOCK TABLE $pubTbl IN ACCESS EXCLUSIVE MODE") }
            try {
                store.withReader { db ->
                    EditorialSqlDeadlines.applyStatementTimeout(db, 80L)
                    val deadline = System.nanoTime() + 5_000_000_000L
                    shouldThrow<DatapipelinesException> {
                        service.readPublished(
                            db,
                            store.schema,
                            RecordBindingQuery(siteId, "faq", faqV1, listOf("question"), many = true, required = true),
                            presentation,
                            deadlineNanos = deadline,
                        )
                    }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                }
            } finally {
                locker.rollback()
            }
        }
    }

    @Suppress("LongParameterList")
    private fun verifyReplacePublishWithdrawArchive(
        service: RecordService,
        actor1: ScopedActor,
        actor2: ScopedActor,
        ctx: RecordService.WriteContext,
        store: ProvisionedStore,
        siteId: UUID,
        recordId: UUID,
    ) {
        // Identical replace is a no-op; changed replace increments editRevision & allocates revision 2.
        val noop =
            service.execute(
                actor2,
                RecordCommand.Replace(
                    recordId,
                    1L,
                    "q-one",
                    faqPinV1,
                    mapOf(
                        "question" to "Q1?",
                        "answer" to "A1",
                        "editor_note" to "canary-note",
                    ),
                ),
                ctx,
            ) as RecordService.ExecutionOutcome.Applied
        noop.noOp shouldBe true
        noop.receipt.editRevision shouldBe 1L
        val replaced =
            service.execute(
                actor2,
                RecordCommand.Replace(recordId, 1L, "q-one-v2", faqPinV1, mapOf("question" to "Q1 v2?", "answer" to "A1 v2")),
                ctx,
            ) as RecordService.ExecutionOutcome.Applied
        replaced.noOp shouldBe false
        replaced.receipt.editRevision shouldBe 2L

        // Publish with incompatible exposed reader refuses with 409 content.conflict.
        val badShape =
            EditorialValidation.decodeShape(
                RecordShapePin(UUID.randomUUID(), 1, "BadReader", "c".repeat(64)),
                shapeJson(
                    "BadReader",
                    """{"id":"must_exist","label":"Must","type":"STRING","nullable":false}""",
                    listOf("must_exist"),
                    listOf("must_exist"),
                ),
                presentation,
            )
        val badCtx = ctx.copy(exposedReaders = listOf(ExposedReaderRequirement(UUID.randomUUID(), badShape, listOf("must_exist"))))
        shouldThrow<DatapipelinesException> {
            service.execute(actor1, RecordCommand.Publish(recordId, 2L), badCtx)
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT

        // Publish with compatible V2 reader (optional summary filled null) succeeds without allocating a new revision.
        val compatCtx =
            ctx.copy(exposedReaders = listOf(ExposedReaderRequirement(UUID.randomUUID(), faqV2, listOf("question", "answer", "summary"))))
        val published =
            service.execute(actor1, RecordCommand.Publish(recordId, 2L), compatCtx) as RecordService.ExecutionOutcome.Applied
        published.noOp shouldBe false
        published.receipt.publishedRevision shouldBe 2L
        published.receipt.editRevision shouldBe 3L
        EditorialRecordRepository(ctx.db, store.schema).countSiteRevisions(siteId) shouldBe 3L
        verifyWithdrawAndArchive(service, actor1, actor2, ctx, compatCtx, store, siteId, recordId)
    }

    @Suppress("LongParameterList")
    private fun verifyWithdrawAndArchive(
        service: RecordService,
        actor1: ScopedActor,
        actor2: ScopedActor,
        ctx: RecordService.WriteContext,
        compatCtx: RecordService.WriteContext,
        store: ProvisionedStore,
        siteId: UUID,
        recordId: UUID,
    ) {
        // Repeated publish is a no-op; withdraw clears publication; repeated withdraw is a no-op.
        (service.execute(actor1, RecordCommand.Publish(recordId, 3L), compatCtx) as RecordService.ExecutionOutcome.Applied).noOp shouldBe
            true
        val withdrawn = service.execute(actor2, RecordCommand.Withdraw(recordId, 3L), ctx) as RecordService.ExecutionOutcome.Applied
        withdrawn.noOp shouldBe false
        withdrawn.receipt.publishedRevision.shouldBeNull()
        (service.execute(actor2, RecordCommand.Withdraw(recordId, 4L), ctx) as RecordService.ExecutionOutcome.Applied).noOp shouldBe true

        // Archive transitions to terminal; repeated archive is no-op; subsequent publish refuses with content.archived.
        val archived = service.execute(actor1, RecordCommand.Archive(recordId, 4L), ctx) as RecordService.ExecutionOutcome.Applied
        archived.noOp shouldBe false
        (service.execute(actor1, RecordCommand.Archive(recordId, 5L), ctx) as RecordService.ExecutionOutcome.Applied).noOp shouldBe true
        shouldThrow<DatapipelinesException> {
            service.execute(actor1, RecordCommand.Publish(recordId, 5L), ctx)
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        EditorialRecordRepository(ctx.db, store.schema).countSiteRecords(siteId) shouldBe 2L
        EditorialRecordRepository(ctx.db, store.schema).countSiteRevisions(siteId) shouldBe 3L
    }

    @Suppress("LongParameterList")
    private fun verifyOperatorListAndDetail(
        service: RecordService,
        db: Connection,
        schema: String,
        actor: ScopedActor,
        archivedId: UUID,
        liveId: UUID,
    ) {
        val all = service.listOperator(actor, db, schema, RecordListFilter.ALL, 1, null, 1L, "vis-1")
        all.items shouldHaveSize 1
        val next = all.nextCursor.shouldNotBeNull()
        val page2 = service.listOperator(actor, db, schema, RecordListFilter.ALL, 1, next, 1L, "vis-1")
        page2.items shouldHaveSize 1
        page2.nextCursor.shouldBeNull()

        // Stale sequence cursor refuses before rows.
        shouldThrow<DatapipelinesException> {
            service.listOperator(actor, db, schema, RecordListFilter.ALL, 1, next, 2L, "vis-1")
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST

        service.listOperator(actor, db, schema, RecordListFilter.WORKING, 20, null, 1L, "vis-1").items.map { it.id } shouldBe listOf(liveId)
        service.listOperator(actor, db, schema, RecordListFilter.ARCHIVED, 20, null, 1L, "vis-1").items.map { it.id } shouldBe
            listOf(archivedId)
        service
            .listOperator(actor, db, schema, RecordListFilter.PUBLISHED, 20, null, 1L, "vis-1")
            .items
            .shouldBeEmpty()

        val detail = service.getOperator(actor, db, schema, archivedId, shapes, presentation)
        detail.id shouldBe archivedId
        detail.archived shouldBe true
        detail.createdBy shouldBe actor.stableActor
        detail.working.values["question"] shouldBe PagesValue.Text("Q1 v2?")
        detail.published.shouldBeNull()
    }

    private fun verifyRetainedPinAndUnsettledChecks(
        db: Connection,
        schema: String,
        siteId: UUID,
    ) {
        val repo = EditorialRecordRepository(db, schema)
        repo.hasRetainedShapePin(faqPinV1.shapeId, faqPinV1.shapeVersion) shouldBe true
        repo.hasRetainedShapePin(faqPinV2.shapeId, faqPinV2.shapeVersion) shouldBe false
        repo.listLiveRevisionsForType(siteId, "faq") shouldHaveSize 1
        repo.hasUnsettledOperations(0L) shouldBe false
    }

    private fun verifyWorkingPreview(
        service: RecordService,
        store: ProvisionedStore,
        actor: ScopedActor,
        siteId: UUID,
        r1Id: UUID,
    ) {
        val before = service.counters.workingReads.get()
        store.withWriter { db ->
            val many =
                service.readWorkingPreview(
                    actor,
                    db,
                    store.schema,
                    RecordBindingQuery(
                        siteId = siteId,
                        recordType = "faq",
                        shape = faqV1,
                        fields = listOf("question", "answer"),
                        many = true,
                        required = true,
                        pageSize = 2,
                        page = 1,
                        maxRows = 10,
                    ),
                    presentation,
                    activeShape = faqV1,
                    shapeLoader = { _, _ -> faqV1 },
                )
            many.rows shouldHaveSize 2
            many.hasNext shouldBe true
            many.rows.forEach { row -> row.values.containsKey("editor_note") shouldBe false }
            verifyAllWorking(service, db, store.schema, actor, siteId, r1Id)
            verifyForgedPreview(service, db, store.schema, actor, siteId)
            // Equal working slug "gamma" (shared by r1 and r3) gives invalid binding on ONE cardinality.
            shouldThrow<DatapipelinesException> {
                service.readWorkingPreview(
                    actor,
                    db,
                    store.schema,
                    RecordBindingQuery(
                        siteId = siteId,
                        recordType = "faq",
                        shape = faqV1,
                        fields = listOf("question"),
                        many = false,
                        required = true,
                        slug = "gamma",
                    ),
                    presentation,
                    activeShape = faqV1,
                    shapeLoader = { _, _ -> faqV1 },
                )
            }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        }
        service.counters.workingReads.get() shouldBe before + 4L
    }

    private fun verifyAllWorking(
        service: RecordService,
        db: Connection,
        schema: String,
        actor: ScopedActor,
        siteId: UUID,
        r1Id: UUID,
    ) {
        val allWorking =
            service.readWorkingPreview(
                actor,
                db,
                schema,
                RecordBindingQuery(siteId, "faq", faqV1, listOf("question", "answer"), many = true, required = true, maxRows = 10),
                presentation,
                activeShape = faqV1,
                shapeLoader = { _, _ -> faqV1 },
            )
        allWorking.rows shouldHaveSize 3
        allWorking.rows.any { it.recordId == r1Id && it.values["question"] == PagesValue.Text("Q-alpha-working") } shouldBe true
    }

    private fun verifyForgedPreview(
        service: RecordService,
        db: Connection,
        schema: String,
        actor: ScopedActor,
        siteId: UUID,
    ) {
        val forged = faqV1.copy(publicIds = faqV1.publicIds + "editor_note")
        val query = RecordBindingQuery(siteId, "faq", forged, listOf("question", "editor_note"), many = true, required = true)
        val failure =
            shouldThrow<DatapipelinesException> {
                service.readWorkingPreview(actor, db, schema, query, presentation, faqV1, { _, _ -> faqV1 })
            }
        failure.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        failure.message.orEmpty().contains("editor_note") shouldBe false
        failure.message shouldBe "Untrusted working projection"
    }

    private fun verifyPublishedBindingAndErrors(
        service: RecordService,
        store: ProvisionedStore,
        siteId: UUID,
    ) {
        val before = service.counters.publishedReads.get()
        store.withReader { db ->
            val paged = verifyPublishedPagedAndDetail(service, db, store.schema, siteId)
            verifyPublishedLimitsAndInvalidField(service, db, store.schema, siteId, paged)
        }
        (service.counters.publishedReads.get() > before) shouldBe true
    }

    private fun verifyPublishedPagedAndDetail(
        service: RecordService,
        db: Connection,
        schema: String,
        siteId: UUID,
    ): RecordBindingResult {
        val paged =
            service.readPublished(
                db,
                schema,
                RecordBindingQuery(
                    siteId = siteId,
                    recordType = "faq",
                    shape = faqV2,
                    fields = listOf("question", "answer", "summary"),
                    many = true,
                    required = true,
                    pageSize = 1,
                    page = 1,
                    maxRows = 10,
                ),
                presentation,
            )
        paged.rows shouldHaveSize 1
        paged.hasNext shouldBe true
        paged.rows.single().slug shouldBe "alpha"
        paged.rows
            .single()
            .values["summary"]
            .shouldBeNull()

        val detail =
            service.readPublished(
                db,
                schema,
                RecordBindingQuery(siteId, "faq", faqV2, listOf("question"), many = false, required = true, slug = "beta"),
                presentation,
            )
        detail.rows.single().slug shouldBe "beta"
        shouldThrow<DatapipelinesException> {
            service.readPublished(
                db,
                schema,
                RecordBindingQuery(siteId, "faq", faqV2, listOf("question"), many = false, required = true, slug = "absent"),
                presentation,
            )
        }.code shouldBe PagesErrorCodes.CONTENT_NOT_FOUND
        return paged
    }

    private fun verifyPublishedLimitsAndInvalidField(
        service: RecordService,
        db: Connection,
        schema: String,
        siteId: UUID,
        paged: RecordBindingResult,
    ) {
        shouldThrow<DatapipelinesException> {
            service.readPublished(
                db,
                schema,
                RecordBindingQuery(siteId, "faq", faqV2, listOf("question"), many = true, required = true, maxRows = 1),
                presentation,
            )
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        val exactQuery =
            RecordBindingQuery(
                siteId = siteId,
                recordType = "faq",
                shape = faqV2,
                fields = listOf("question", "answer", "summary"),
                many = true,
                required = true,
                pageSize = 1,
                page = 1,
                maxSourceBytes = paged.sourceBytes,
                maxProjectedBytes = paged.projectedBytes,
            )
        service.readPublished(db, schema, exactQuery, presentation).rows shouldHaveSize 1
        val optional = exactQuery.copy(required = false, maxSourceBytes = paged.sourceBytes - 1)
        val degraded = service.readPublished(db, schema, optional, presentation)
        degraded.optionalBindingFailed shouldBe true
        degraded.projectedBytes shouldBe EditorialValidation.canonicalRowBytes(paged.rows.first().values)
        shouldThrow<DatapipelinesException> {
            service.readPublished(db, schema, exactQuery.copy(maxSourceBytes = paged.sourceBytes - 1), presentation)
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        shouldThrow<DatapipelinesException> {
            service.readPublished(db, schema, exactQuery.copy(maxProjectedBytes = paged.projectedBytes - 1), presentation)
        }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        shouldThrow<DatapipelinesException> {
            service.readPublished(
                db,
                schema,
                RecordBindingQuery(
                    siteId,
                    "faq",
                    faqV2,
                    listOf("other_schema.content_records"),
                    many = true,
                    required = true,
                ),
                presentation,
            )
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
    }

    private fun verifySitemapAndSettlePeer(
        service: RecordService,
        store: ProvisionedStore,
        siteId: UUID,
    ) {
        store.withReader { db ->
            val res =
                service.readPublishedSitemap(
                    db = db,
                    schema = store.schema,
                    siteId = siteId,
                    recordType = "faq",
                    pathPrefix = "/faq/",
                    literalPaths = setOf("/faq/alpha"),
                    maxUrls = 10,
                    maxBytes = 1024L,
                    deadlineNanos = System.nanoTime() + 5_000_000_000L,
                )
            res.entries.map { it.path } shouldBe listOf("/faq/beta")
            res.complete shouldBe true
        }

        val scope = ContinuityScope(UUID.randomUUID(), store.workspaceId)
        val part = StoreParticipant(store.bindingId, 1L)
        store.withWriter { db ->
            val journal = ContentStoreJournal(db, store.schema)
            val initTarget = ContentMarker(scope, part, 1L, 1L)
            journal.advanceFirstAttach(scope, part, 1L, 1L, UUID.randomUUID())
            val nextTarget = ContentMarker(scope, part, 2L, 1L)
            val prevMarkers = ParticipantMarkers(MetadataMarker(scope, 1L, 1L, part), initTarget)
            val res =
                WorkspaceReservation(
                    operationId = UUID.randomUUID(),
                    predecessor = ContinuityPin(UUID.randomUUID(), prevMarkers),
                    pendingHead = UUID.randomUUID(),
                    target = ParticipantMarkers(MetadataMarker(scope, 2L, 2L, part), nextTarget),
                )
            val settled = journal.settlePeer(res, OperationOutcome.COMMITTED)
            settled.outcome shouldBe OperationOutcome.COMMITTED
            settled.reservedSequence shouldBe 2L
            journal.observeMarker(scope, part)?.committedSequence shouldBe 2L
        }
        service.counters.reset()
        service.counters.writes.get() shouldBe 0L
        service.counters.workingReads.get() shouldBe 0L
        service.counters.publishedReads.get() shouldBe 0L
    }

    private fun fullActor(
        workspaceId: UUID,
        siteId: UUID,
        stableActor: String,
        channelActorRevision: String,
    ): ScopedActor =
        ScopedActor(
            workspaceId = workspaceId,
            siteId = siteId,
            recordType = "faq",
            stableActor = stableActor,
            channelActorRevision = channelActorRevision,
            capabilities = setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
            interactiveHuman = channelActorRevision == EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION,
        )

    private fun writeCtx(
        db: Connection,
        store: ProvisionedStore,
        shape: EditorialShape,
    ): RecordService.WriteContext =
        RecordService.WriteContext(
            db = db,
            schema = store.schema,
            bindingId = store.bindingId,
            activeShape = shape,
            shapeLoader = shapes,
            exposedReaders = emptyList(),
            presentation = presentation,
        )

    @Suppress("LongParameterList")
    private fun createFaq(
        service: RecordService,
        actor: ScopedActor,
        ctx: RecordService.WriteContext,
        key: String,
        slug: String,
        question: String,
        answer: String,
        note: String?,
    ): RecordMutationReceipt {
        val values =
            buildMap<String, Any?> {
                put("question", question)
                put("answer", answer)
                if (note != null) put("editor_note", note)
            }
        val outcome = service.execute(actor, RecordCommand.Create(slug, faqPinV1, values, key), ctx)
        return (outcome as RecordService.ExecutionOutcome.Applied).receipt
    }

    private fun shapeJson(
        name: String,
        fieldsJson: String,
        publicIds: List<String>,
        editorIds: List<String>,
    ): ByteArray {
        val pub = publicIds.joinToString(",") { "\"$it\"" }
        val ed = editorIds.joinToString(",") { "\"$it\"" }
        return """{"name":"$name","fields":[$fieldsJson],"projections":{"public":[$pub],"editor":[$ed]}}""".toByteArray()
    }

    private data class ProvisionedStore(
        val workspaceId: UUID,
        val bindingId: UUID,
        val schema: String,
        val reader: String,
        val writer: String,
    ) {
        fun <T> withWriter(block: (Connection) -> T): T =
            DriverManager.getConnection(pg.jdbcUrl, writer, "p").use { db ->
                db.autoCommit = false
                try {
                    val result = block(db)
                    db.commit()
                    result
                } catch (e: Exception) {
                    runCatching { db.rollback() }
                    throw e
                }
            }

        fun <T> withReader(block: (Connection) -> T): T =
            DriverManager.getConnection(pg.jdbcUrl, reader, "p").use { db ->
                db.autoCommit = false
                db.isReadOnly = true
                try {
                    val result = block(db)
                    db.rollback()
                    result
                } catch (e: Exception) {
                    runCatching { db.rollback() }
                    throw e
                }
            }
    }

    private fun provisionStore(): ProvisionedStore {
        val workspaceId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(8)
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
        return ProvisionedStore(workspaceId, bindingId, schema, reader, writer)
    }

    private fun repoRoot(): Path {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return checkNotNull(dir) { "Could not locate repository root" }.toPath()
    }

    private companion object {
        val pg: PostgreSQLContainer =
            PostgreSQLContainer("postgres:16-alpine")
                .withDatabaseName("dp_pages_editorial_test")
                .withUsername("dp")
                .withPassword("dp")
                .also { it.start() }
    }
}
