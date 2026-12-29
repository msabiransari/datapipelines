package co.datapipelines.integration

import co.datapipelines.application.pages.EditorMappingHooks
import co.datapipelines.application.pages.EditorialHooks
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object PagesEditorialMappingRaces {
    fun runPostReservationLosersAndTwoOrderMappingRaces(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("races")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerA, store, site)
            val faqV1 = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val faqV2 = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV2LabelOnlyJson(), faqV1.shapeId)
            val incompat = c.releaseShape(peerA, author.userId, "Incompatible", PagesEditorialCoreScenarios.incompatibleShapeJson())
            val revMap = peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqV1, principal = c.mappingAdmin)

            verifyPostReservationLoserAndPrePinZeroOps(c, peerA, peerB, store, author, site.id, faqV1, incompat)
            verifyCompetingPublishedSlugPostReservationLoser(c, peerA, peerB, store, author, site.id, faqV1)
            val revArt = peerA.mapping.setMapping(c.workspaceId, site.id, "articles", revMap, faqV1, principal = c.mappingAdmin)
            val revSwitched = verifyMappingOrder1(c, peerA, peerB, author, site.id, revArt, faqV1, faqV2)
            verifyMappingOrder2(c, peerA, peerB, author, site.id, revSwitched, faqV2, incompat)
            val revLiveTo =
                verifyLiveMappingOwnerThroughCreateDeadline(c, peerA, peerB, store, author, site.id, revSwitched, faqV1, incompat)
            verifyDeployedRecoveryLimits(c, peerA, peerB, store, author, site.id, revLiveTo, faqV1)
            verifyMetadataFirstMappingSweep(c, peerA, peerB, store, site.id, revLiveTo, incompat)
            verifyMappingPostCommitAndCancelInterrupts(c, peerA, peerB, store, site.id, revLiveTo, faqV1, incompat)
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyCompetingPublishedSlugPostReservationLoser(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqV1: RecordShapePin,
    ) {
        val r1 =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("slug-race", faqV1, mapOf("question" to "SR1", "answer" to "SR1"), "k-sr1"),
            )
        val r2 =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("slug-race", faqV1, mapOf("question" to "SR2", "answer" to "SR2"), "k-sr2"),
            )
        val beforeSlug = checkNotNull(c.prefix().markers).metadata.committedSequence
        val bothPinned = java.util.concurrent.CyclicBarrier(2)
        val pinned =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<Thread>()
        val contender =
            EditorialHooks(beforeContentReservation = {
                if (pinned.add(Thread.currentThread())) bothPinned.await(5, TimeUnit.SECONDS)
            })
        val op1 = UUID.randomUUID()
        val op2 = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val f1 =
                pool.submit<Result<co.datapipelines.pages.RecordMutationReceipt>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerA.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            RecordCommand.Publish(r1.id, 1L),
                            deadlineMs = 4000L,
                            hooks = contender,
                            operationId = op1,
                        )
                    }
                }
            val f2 =
                pool.submit<Result<co.datapipelines.pages.RecordMutationReceipt>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerB.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            RecordCommand.Publish(r2.id, 1L),
                            deadlineMs = 4000L,
                            hooks = contender,
                            operationId = op2,
                        )
                    }
                }
            start.countDown()
            val res1 = f1.get(10, TimeUnit.SECONDS)
            val res2 = f2.get(10, TimeUnit.SECONDS)
            (res1.isSuccess != res2.isSuccess) shouldBe true
            val (winOp, loseOp) = if (res1.isSuccess) op1 to op2 else op2 to op1
            val (winId, loseId) = if (res1.isSuccess) r1.id to r2.id else r2.id to r1.id
            val loserEx = (if (res1.isFailure) res1 else res2).exceptionOrNull() as DatapipelinesException
            loserEx.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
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
                val wOp = j.readOperation(winOp).shouldNotBeNull()
                val lOp = j.readOperation(loseOp).shouldNotBeNull()
                wOp.outcome shouldBe OperationOutcome.COMMITTED
                lOp.outcome shouldBe OperationOutcome.CANCELLED
                pinned.size shouldBe 2
                readySeq shouldBe beforeSlug + 2L
                setOf(wOp.reservedSequence, lOp.reservedSequence) shouldBe setOf(beforeSlug + 1L, beforeSlug + 2L)
                wOp.recordId shouldBe winId
                wOp.resultRevision shouldBe 2L
                lOp.recordId shouldBe null
                lOp.resultRevision shouldBe null
            }
            PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, winOp) shouldBe "COMMITTED"
            PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, loseOp) shouldBe "CANCELLED"
            peerB.editorial
                .getOperator(author, c.workspaceId, siteId, "faq", winId)
                .published
                .shouldNotBeNull()
                .slug shouldBe "slug-race"
            peerB.editorial
                .getOperator(author, c.workspaceId, siteId, "faq", loseId)
                .published
                .shouldBeNull()
        } finally {
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyLiveMappingOwnerThroughCreateDeadline(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        revSite: Long,
        faqV1: RecordShapePin,
        incompat: RecordShapePin,
    ): Long {
        // Separate live-owner deadline run (1351:137): periodic sweep paused, NO recoverReservation call;
        // mapping writer stays live paused after checking live revisions through Create's entire deadline ->
        // Create returns 503 page.unavailable with 0 cancellations while mapping reservation stays PENDING,
        // then mapping finishes cleanly with 0 metadata connections held during remote boundaries.
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val createWaiting = CountDownLatch(1)
        val mapOp = UUID.randomUUID()
        val createOp = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fMap =
                pool.submit<Long> {
                    val hook =
                        EditorMappingHooks(
                            afterContentInspection = {
                                EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                                paused.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            },
                        )
                    peerA.mapping.setMapping(
                        c.workspaceId,
                        siteId,
                        "live-dl-type",
                        revSite,
                        incompat,
                        principal = c.mappingAdmin,
                        deadlineMs = 4000L,
                        hooks = hook,
                        operationId = mapOp,
                    )
                }
            check(paused.await(5, TimeUnit.SECONDS))
            val fCreate =
                pool.submit<Result<Any>> {
                    runCatching {
                        val cmd = RecordCommand.Create("dl-rec", faqV1, mapOf("question" to "Q", "answer" to "A"), "k-dl")
                        val hook = EditorialHooks(onPendingWait = { createWaiting.countDown() })
                        peerB.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            cmd,
                            deadlineMs = 150L,
                            hooks = hook,
                            operationId = createOp,
                        )
                    }
                }
            check(createWaiting.await(5, TimeUnit.SECONDS))
            (fCreate.get(5, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            // Mapping reservation is still live PENDING with 0 cancellations!
            c.prefix().state shouldBe WorkspacePrefix.State.PENDING
            c.prefix().pending?.operationId shouldBe mapOp
            PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, createOp).shouldBeNull()

            release.countDown()
            val newRev = fMap.get(10, TimeUnit.SECONDS)
            newRev shouldBe revSite + 1L
            c.prefix().state shouldBe WorkspacePrefix.State.READY
            peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
                ContentStoreJournal(db, store.schema).readOperation(mapOp).shouldNotBeNull().outcome shouldBe OperationOutcome.COMMITTED
                ContentStoreJournal(db, store.schema).readOperation(createOp).shouldBeNull()
            }
            PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, mapOp) shouldBe "COMMITTED"
            return newRev
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyMappingPostCommitAndCancelInterrupts(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        siteId: UUID,
        revSite: Long,
        faqV1: RecordShapePin,
        incompat: RecordShapePin,
    ) {
        lateinit var interrupted: co.datapipelines.pages.WorkspaceReservation
        // 1. Mapping mutation interrupt afterMetadataCommit -> Peer B recovers & finishes content peer + READY.
        val opMeta = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            peerA.mapping.setMapping(
                c.workspaceId,
                siteId,
                "int-meta",
                revSite,
                faqV1,
                principal = c.mappingAdmin,
                hooks =
                    EditorMappingHooks(
                        afterMetadataCommit = {
                            interrupted = it
                            EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                            error("Interrupt after metadata commit")
                        },
                    ),
                operationId = opMeta,
            )
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opMeta
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.COMMITTED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            ContentStoreJournal(db, store.schema).readOperation(opMeta).shouldNotBeNull().outcome shouldBe OperationOutcome.COMMITTED
        }
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, opMeta) shouldBe "COMMITTED"

        // 2. Mapping mutation interrupt afterContentCommit -> Peer B settles witness READY.
        val opContent = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            peerA.mapping.setMapping(
                c.workspaceId,
                siteId,
                "int-content",
                revSite + 1L,
                faqV1,
                principal = c.mappingAdmin,
                hooks =
                    EditorMappingHooks(
                        afterContentCommit = {
                            interrupted = it
                            EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                            error("Interrupt after content commit")
                        },
                    ),
                operationId = opContent,
            )
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opContent
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.COMMITTED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            ContentStoreJournal(db, store.schema).readOperation(opContent).shouldNotBeNull().outcome shouldBe OperationOutcome.COMMITTED
        }

        // 3. Mapping mutation lost reply (afterWitnessReady): witness is already READY with COMMITTED receipts on both stores.
        val opReady = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            peerA.mapping.setMapping(
                c.workspaceId,
                siteId,
                "int-ready",
                revSite + 2L,
                faqV1,
                principal = c.mappingAdmin,
                hooks =
                    EditorMappingHooks(afterWitnessReady = {
                        interrupted = it
                        EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                        error("Lost reply after READY")
                    }),
                operationId = opReady,
            )
        }
        interrupted.operationId shouldBe opReady
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.COMMITTED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, opReady) shouldBe "COMMITTED"

        // 4. Mapping cancellation interrupt afterMetadataCommit (removing mapping on articles while live record exists).
        val opCancel = UUID.randomUUID()
        val capturedRes = AtomicReference<co.datapipelines.pages.WorkspaceReservation>()
        shouldThrow<IllegalStateException> {
            peerA.mapping.setMapping(
                c.workspaceId,
                siteId,
                "articles",
                revSite + 3L,
                null,
                principal = c.mappingAdmin,
                hooks =
                    EditorMappingHooks(
                        afterMetadataCommit = { res ->
                            interrupted = res
                            capturedRes.set(res)
                            EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                            error("Interrupt during mapping cancellation")
                        },
                    ),
                operationId = opCancel,
            )
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opCancel
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.CANCELLED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            ContentStoreJournal(db, store.schema).readOperation(opCancel).shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
        }
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, opCancel) shouldBe "CANCELLED"
        for (atReady in listOf(false, true)) {
            val op = UUID.randomUUID()
            val stop: (co.datapipelines.pages.WorkspaceReservation) -> Unit = {
                interrupted = it
                EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                error("Mapping cancellation interrupted at ready=$atReady")
            }
            val hook = if (atReady) EditorMappingHooks(afterWitnessReady = stop) else EditorMappingHooks(afterContentCommit = stop)
            shouldThrow<IllegalStateException> {
                peerA.mapping.setMapping(
                    c.workspaceId,
                    siteId,
                    "articles",
                    revSite + 3L,
                    null,
                    principal = c.mappingAdmin,
                    hooks = hook,
                    operationId = op,
                )
            }
            interrupted.operationId shouldBe op
            if (!atReady) peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
            verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.CANCELLED)
        }
        incompat.shapeVersion shouldBe 1
    }

    @Suppress("LongParameterList")
    private fun verifyPostReservationLoserAndPrePinZeroOps(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqV1: RecordShapePin,
        incompat: RecordShapePin,
    ) {
        val vals = mapOf("question" to "Q", "answer" to "A")
        val rec =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("loser-target", faqV1, vals, "kl"),
            )
        val loserOp = UUID.randomUUID()
        val staleReplace = RecordCommand.Replace(rec.id, 99L, "loser-target", faqV1, mapOf("question" to "Bad", "answer" to "Bad"))
        shouldThrow<DatapipelinesException> {
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", staleReplace, operationId = loserOp)
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT

        c.prefix().state shouldBe WorkspacePrefix.State.READY
        val seqAfterLoser =
            checkNotNull(
                c
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )
        peerB.contentStores.activeBinding(c.workspaceId).shouldNotBeNull()
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            val op = ContentStoreJournal(db, store.schema).readOperation(loserOp)
            op.shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
            op.reservedSequence shouldBe seqAfterLoser
        }
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, loserOp) shouldBe "CANCELLED"
        peerB.editorial.listOperator(author, c.workspaceId, siteId, "faq").items shouldHaveSize 1

        val prePinOp = UUID.randomUUID()
        val stalePinCmd = RecordCommand.Create("stale", incompat, mapOf("question" to "Q", "required_extra" to "X"), "k-sp")
        shouldThrow<DatapipelinesException> {
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", stalePinCmd, operationId = prePinOp)
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            ContentStoreJournal(db, store.schema).readOperation(prePinOp).shouldBeNull()
        }
        PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, prePinOp).shouldBeNull()
    }

    @Suppress("LongParameterList")
    private fun verifyMappingOrder1(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        revArt: Long,
        faqV1: RecordShapePin,
        incompat: RecordShapePin,
    ): Long {
        val mapPaused = CountDownLatch(1)
        val releaseMap = CountDownLatch(1)
        val createWaiting = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fMap =
                pool.submit<Long> {
                    val hook =
                        EditorMappingHooks(
                            afterContentInspection = {
                                EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                                mapPaused.countDown()
                                check(releaseMap.await(5, TimeUnit.SECONDS))
                            },
                        )
                    peerA.mapping.setMapping(
                        c.workspaceId,
                        siteId,
                        "articles",
                        revArt,
                        incompat,
                        principal = c.mappingAdmin,
                        deadlineMs = 4000L,
                        hooks = hook,
                    )
                }
            check(mapPaused.await(5, TimeUnit.SECONDS))
            val fCreate =
                pool.submit<Result<Any>> {
                    runCatching {
                        val cmd = RecordCommand.Create("old-pin", faqV1, mapOf("question" to "Q", "answer" to "A"), "km1")
                        val hook = EditorialHooks(onPendingWait = { createWaiting.countDown() })
                        peerB.editorial.executeSession(author, c.workspaceId, siteId, "articles", cmd, deadlineMs = 4000L, hooks = hook)
                    }
                }
            check(createWaiting.await(5, TimeUnit.SECONDS))
            releaseMap.countDown()
            val revSwitched = fMap.get(10, TimeUnit.SECONDS)
            (fCreate.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.CONTENT_CONFLICT
            return revSwitched
        } finally {
            releaseMap.countDown()
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList")
    private fun verifyMappingOrder2(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        revSwitched: Long,
        activePin: RecordShapePin,
        incompat: RecordShapePin,
    ) {
        val lockHeld = CountDownLatch(1)
        val releaseCreate = CountDownLatch(1)
        val mapWaiting = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fCreate =
                pool.submit<UUID> {
                    val vals = mapOf("question" to "Q", "answer" to "A")
                    val cmd = RecordCommand.Create("new-rec", activePin, vals, "km2")
                    val hook =
                        EditorialHooks(
                            afterContentLockBeforeCommit = {
                                EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                                lockHeld.countDown()
                                check(releaseCreate.await(5, TimeUnit.SECONDS))
                            },
                        )
                    peerA.editorial.executeSession(author, c.workspaceId, siteId, "articles", cmd, deadlineMs = 4000L, hooks = hook).id
                }
            check(lockHeld.await(5, TimeUnit.SECONDS))
            val fMap =
                pool.submit<Result<Long>> {
                    runCatching {
                        val hook = EditorMappingHooks(onPendingWait = { mapWaiting.countDown() })
                        peerB.mapping.setMapping(
                            c.workspaceId,
                            siteId,
                            "articles",
                            revSwitched,
                            incompat,
                            principal = c.mappingAdmin,
                            deadlineMs = 4000L,
                            hooks = hook,
                        )
                    }
                }
            check(mapWaiting.await(5, TimeUnit.SECONDS))
            releaseCreate.countDown()
            fCreate.get(10, TimeUnit.SECONDS).shouldNotBeNull()
            (fMap.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_CONFLICT
        } finally {
            releaseCreate.countDown()
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList")
    private fun verifyMetadataFirstMappingSweep(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        siteId: UUID,
        revSite: Long,
        targetPin: RecordShapePin,
    ) {
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opId = UUID.randomUUID()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val fMap =
                pool.submit<Result<Long>> {
                    runCatching {
                        val hook =
                            EditorMappingHooks(
                                beforeMetadataLock = {
                                    EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                                    paused.countDown()
                                    check(release.await(5, TimeUnit.SECONDS))
                                },
                            )
                        peerA.mapping.setMapping(
                            c.workspaceId,
                            siteId,
                            "other-type",
                            revSite,
                            targetPin,
                            150L,
                            hook,
                            opId,
                            principal = c.mappingAdmin,
                        )
                    }
                }
            check(paused.await(5, TimeUnit.SECONDS))
            peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
            c.prefix().state shouldBe WorkspacePrefix.State.READY
            Thread.sleep(180L)
            release.countDown()
            (fMap.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_CONFLICT
            peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
                ContentStoreJournal(db, store.schema).readOperation(opId).shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
            }
            PagesEditorialRaceScenarios.readSiteOperationOutcome(c.workspaceId, opId) shouldBe "CANCELLED"
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    fun runWriterPoolBusyAndWorkspaceDeactivation(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("busy")
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peer, store, site)
            val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)

            val initVals = mapOf("question" to "Q", "answer" to "A")
            val rec =
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("b1", faqPin, initVals, "kb1"),
                    deadlineMs = 3000L,
                )
            peer.editorial.listOperator(author, c.workspaceId, site.id, "faq", deadlineMs = 3000L).items shouldHaveSize 1

            verifyWriterPoolBusyAndRecovery(c, peer, store, author, site.id, rec.id, faqPin)
            verifyWorkspaceDeactivationOpaque404(c, peer, author, site.id, rec.id, faqPin)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyWriterPoolBusyAndRecovery(
        c: EditorialCluster,
        peer: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        recordId: UUID,
        faqPin: RecordShapePin,
    ) {
        val held = CountDownLatch(2)
        val releaseHolders = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(2) {
                pool.submit {
                    peer.pools.withConnection(store.bindingId, StoreRole.WRITER, 5000L) {
                        held.countDown()
                        releaseHolders.await(10, TimeUnit.SECONDS)
                    }
                }
            }
            check(held.await(5, TimeUnit.SECONDS))
            val readBusy =
                shouldThrow<ContentStoreBusyException> {
                    peer.editorial.listOperator(author, c.workspaceId, siteId, "faq", deadlineMs = 120L)
                }
            readBusy.code shouldBe PagesErrorCodes.PAGE_BUSY
            readBusy.retryAfterSeconds shouldBe 1L

            val editBusy =
                shouldThrow<ContentStoreBusyException> {
                    val busyVals = mapOf("question" to "Busy", "answer" to "Busy")
                    val cmd = RecordCommand.Replace(recordId, 1L, "b1", faqPin, busyVals)
                    peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd, deadlineMs = 120L)
                }
            editBusy.code shouldBe PagesErrorCodes.PAGE_BUSY
            editBusy.retryAfterSeconds shouldBe 1L
        } finally {
            releaseHolders.countDown()
            pool.shutdownNow()
        }
        c.prefix().pending?.let { peer.sweep().recoverReservation(it) }
        val okVals = mapOf("question" to "Recovered", "answer" to "Recovered")
        val okCmd = RecordCommand.Replace(recordId, 1L, "b1", faqPin, okVals)
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", okCmd).editRevision shouldBe 2L
        peer.editorial
            .getOperator(author, c.workspaceId, siteId, "faq", recordId)
            .working.values["question"] shouldBe
            PagesValue.Text("Recovered")
    }

    @Suppress("LongParameterList")
    private fun verifyWorkspaceDeactivationOpaque404(
        c: EditorialCluster,
        warmPeerA: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        recordId: UUID,
        faqPin: RecordShapePin,
    ) {
        // Deactivate workspace and evict warmPeerA's AuthCache (as WorkspaceService.deactivate does),
        // then verify opaque 404 workspace.not_found on BOTH warmPeerA AND Peer B vs matched unknown workspace!
        val wsRow =
            co.datapipelines.auth
                .WorkspaceRepository(EditorialMetaDb.runtimeNamed)
                .findById(c.workspaceId)!!
        EditorialMetaDb.runtimeJdbc.update("UPDATE workspaces SET deactivated_at = NOW() WHERE id = ?", c.workspaceId)
        warmPeerA.authCache.invalidateWorkspace(wsRow)
        val peerB = c.startPeer("b")
        val unknownWs = UUID.randomUUID()
        val matchedUnknownPrincipal =
            author.copy(workspace = WorkspaceContext(unknownWs, "unknown-ws", WorkspaceRole.AUTHOR, false))
        for (p in listOf(warmPeerA, peerB)) {
            shouldThrow<DatapipelinesException> { p.editorial.listOperator(author, c.workspaceId, siteId, "faq") }.code shouldBe
                EditorialSessionAuthority.WORKSPACE_NOT_FOUND
            shouldThrow<DatapipelinesException> {
                p.editorial.listOperator(
                    matchedUnknownPrincipal,
                    unknownWs,
                    siteId,
                    "faq",
                )
            }.code shouldBe
                EditorialSessionAuthority.WORKSPACE_NOT_FOUND
            shouldThrow<DatapipelinesException> {
                val vals = mapOf("question" to "X", "answer" to "X")
                p.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Replace(recordId, 2L, "b1", faqPin, vals))
            }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND
            shouldThrow<DatapipelinesException> {
                val vals = mapOf("question" to "X", "answer" to "X")
                p.editorial.executeSession(
                    matchedUnknownPrincipal,
                    unknownWs,
                    siteId,
                    "faq",
                    RecordCommand.Replace(recordId, 2L, "b1", faqPin, vals),
                )
            }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND
        }
    }
}

@Suppress("LongParameterList")
private fun verifyDeployedRecoveryLimits(
    c: EditorialCluster,
    peerA: PeerNode,
    peerB: PeerNode,
    store: ProvisionedContentStore,
    author: AuthenticatedPrincipal,
    siteId: UUID,
    revSite: Long,
    pin: RecordShapePin,
) {
    for (mapping in listOf(false, true)) {
        for (holdMetadata in listOf(false, true)) {
            val operation = UUID.randomUUID()
            val stop: (co.datapipelines.pages.WorkspaceReservation) -> Unit = {
                EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                error("Crash before owner acquires lock")
            }
            shouldThrow<IllegalStateException> {
                if (mapping) {
                    peerA.mapping.setMapping(
                        c.workspaceId,
                        siteId,
                        "recovery-budget",
                        revSite,
                        pin,
                        hooks = EditorMappingHooks(beforeMetadataLock = stop),
                        operationId = operation,
                        principal = c.mappingAdmin,
                    )
                } else {
                    val cmd = RecordCommand.Create("pending-budget", pin, mapOf("question" to "Q", "answer" to "A"), "recovery")
                    peerA.editorial.executeSession(
                        author,
                        c.workspaceId,
                        siteId,
                        "faq",
                        cmd,
                        hooks = EditorialHooks(afterReservationBeforeContentLock = stop),
                        operationId = operation,
                    )
                }
            }
            val pending = checkNotNull(c.prefix().pending)
            pending.operationId shouldBe operation
            verifyLockedTick(c, peerB, store, pending, holdMetadata)
            verifySettledOperation(c, peerB, store, pending, OperationOutcome.CANCELLED)
        }
    }
}

private fun verifyLockedTick(
    c: EditorialCluster,
    peerB: PeerNode,
    store: ProvisionedContentStore,
    pending: co.datapipelines.pages.WorkspaceReservation,
    holdMetadata: Boolean,
) {
    var time = 0L
    val reports = mutableListOf<co.datapipelines.application.pages.PagesRecoveryReport>()
    val scheduler =
        co.datapipelines.web.config.PagesRecoverySchedulingConfiguration.scheduler(
            peerB.compat,
            checkNotNull(EditorialMetaDb.runtimeTx.transactionManager),
            EditorialMetaDb.runtimeNamed,
            ReleaseBounds(),
            clock = { time },
            onReport = { reports.add(it) },
            recoveryDeadlineMs = 180L,
        )
    val lock =
        if (holdMetadata) {
            checkNotNull(EditorialMetaDb.runtimeDataSource.connection)
        } else {
            store.openWriterConnection()
        }
    lock.use { db ->
        db.autoCommit = false
        val state = ContentStoreContract.qualified(store.schema, "content_store_state")
        val sql =
            if (holdMetadata) {
                "SELECT 1 FROM site_continuity WHERE workspace_id = ? FOR UPDATE"
            } else {
                "SELECT 1 FROM $state WHERE singleton FOR UPDATE"
            }
        db.prepareStatement(sql).use { st ->
            if (holdMetadata) st.setObject(1, c.workspaceId)
            st.executeQuery().use { it.next() shouldBe true }
        }
        scheduler.sweep()
        time += TimeUnit.DAYS.toNanos(1L)
        val started = System.nanoTime()
        scheduler.sweep()
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        (elapsed in 100L..1500L) shouldBe true
        reports.last().deferred shouldBe 1
        c.prefix().pending shouldBe pending
        db.rollback()
    }
    // A failed visit drops its prior sighting so the next successful scan starts a fresh minimum-age interval.
    scheduler.sweep()
    time += TimeUnit.DAYS.toNanos(1L)
    scheduler.sweep()
    reports.last().recovered shouldBe 1
}
