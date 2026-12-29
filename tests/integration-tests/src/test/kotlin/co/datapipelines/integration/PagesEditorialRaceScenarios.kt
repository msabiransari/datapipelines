package co.datapipelines.integration

import co.datapipelines.application.pages.EditorialHooks
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordDetail
import co.datapipelines.pages.RecordListPage
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.cancelledMarker
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object PagesEditorialRaceScenarios {
    fun runDetachBlockersAndContenderRepin(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("b519d")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site1 = peerA.siteCommands.createDisabled(c.workspaceId, "site-one")
            val site2 = peerA.siteCommands.createDisabled(c.workspaceId, "site-two")
            val rev1 = c.attachSite(peerA, store, site1)
            val rev2 = c.attachSite(peerA, store, site2)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val rev1Map = peerA.mapping.setMapping(c.workspaceId, site1.id, "faq", rev1, faqPin, principal = c.mappingAdmin)
            c.insertPublicGrant(site1.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))

            shouldThrow<DatapipelinesException> { peerA.contentStores.detach(c.workspaceId, site1.id, rev1Map) }.code shouldBe
                PagesErrorCodes.PAGE_CONFLICT
            val vals = mapOf("question" to "Q1", "answer" to "A1")
            val rec = peerA.editorial.executeSession(author, c.workspaceId, site1.id, "faq", RecordCommand.Create("r1", faqPin, vals, "k1"))
            peerA.editorial.executeSession(author, c.workspaceId, site1.id, "faq", RecordCommand.Publish(rec.id, 1L))
            peerA.editorial.executeSession(author, c.workspaceId, site1.id, "faq", RecordCommand.Withdraw(rec.id, 2L))
            shouldThrow<DatapipelinesException> { peerA.contentStores.detach(c.workspaceId, site1.id, rev1Map) }.code shouldBe
                PagesErrorCodes.PAGE_CONFLICT
            peerA.editorial.executeSession(author, c.workspaceId, site1.id, "faq", RecordCommand.Archive(rec.id, 3L))
            shouldThrow<DatapipelinesException> { peerA.contentStores.detach(c.workspaceId, site1.id, rev1Map) }.code shouldBe
                PagesErrorCodes.PAGE_CONFLICT

            val admId = insertUnsettledAdmission(c.workspaceId, store.bindingId, site2.id)
            shouldThrow<DatapipelinesException> { peerA.contentStores.detach(c.workspaceId, site2.id, rev2) }.code shouldBe
                PagesErrorCodes.PAGE_CONFLICT
            c.prefix().state shouldBe WorkspacePrefix.State.READY
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.write_admissions WHERE decision_id = ?", admId)

            peerA.contentStores.detach(c.workspaceId, site2.id, rev2) shouldBe rev2 + 1L
            peerB.editorial.getOperator(author, c.workspaceId, site1.id, "faq", rec.id).id shouldBe rec.id
            verifyPausedContenderRepin(c, peerA, peerB, author, site1.id, faqPin)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyPausedContenderRepin(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val contenderWaiting = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fA =
                pool.submit<UUID> {
                    val cmd = RecordCommand.Create("first-w", faqPin, mapOf("question" to "F", "answer" to "F"), "kf")
                    val hook =
                        EditorialHooks(
                            afterReservationBeforeContentLock = {
                                EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                                paused.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            },
                        )
                    peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd, deadlineMs = 4000L, hooks = hook).id
                }
            check(paused.await(5, TimeUnit.SECONDS))
            val fB =
                pool.submit<UUID> {
                    val cmd = RecordCommand.Create("second-w", faqPin, mapOf("question" to "S", "answer" to "S"), "ks")
                    val hook = EditorialHooks(onPendingWait = { contenderWaiting.countDown() })
                    peerB.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd, deadlineMs = 4000L, hooks = hook).id
                }
            check(contenderWaiting.await(5, TimeUnit.SECONDS))
            c.prefix().state shouldBe WorkspacePrefix.State.PENDING
            release.countDown()
            (fA.get(10, TimeUnit.SECONDS) != fB.get(10, TimeUnit.SECONDS)) shouldBe true
            c.prefix().state shouldBe WorkspacePrefix.State.READY
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    fun runPendingWaitBarrier(
        tempDir: Path,
        settleBeforeDeadline: Boolean,
    ) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore(if (settleBeforeDeadline) "pw_ok" else "pw_to")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerA, store, site)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)

            val beforeVals = mapOf("question" to "Before", "answer" to "Before")
            val seed =
                peerA.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("seed", faqPin, beforeVals, "k-seed"),
                )
            peerB.editorial.listOperator(author, c.workspaceId, site.id, "faq").items shouldHaveSize 1
            peerB.editorial
                .getOperator(author, c.workspaceId, site.id, "faq", seed.id)
                .working.values["question"] shouldBe
                PagesValue.Text("Before")
            executePendingWaitBarrier(c, peerA, peerB, author, site.id, seed.id, faqPin, settleBeforeDeadline)
        }
    }

    @Suppress("LongParameterList")
    private fun executePendingWaitBarrier(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        seedId: UUID,
        faqPin: RecordShapePin,
        settleBeforeDeadline: Boolean,
    ) {
        val reserved = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val waitingCount = CountDownLatch(2)
        val disclosedDuringWait = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val writeA =
                pool.submit<Long> {
                    val afterVals = mapOf("question" to "After", "answer" to "After")
                    val cmd = RecordCommand.Replace(seedId, 1L, "seed", faqPin, afterVals)
                    val hook =
                        EditorialHooks(
                            afterReservationBeforeContentLock = {
                                reserved.countDown()
                                check(releaseA.await(5, TimeUnit.SECONDS))
                            },
                        )
                    peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd, deadlineMs = 5000L, hooks = hook).editRevision
                }
            check(reserved.await(5, TimeUnit.SECONDS))
            val readBudget = if (settleBeforeDeadline) 3000L else 120L
            val waitHook = EditorialHooks(onPendingWait = { waitingCount.countDown() })
            val listF =
                pool.submit<Result<RecordListPage>> {
                    runCatching {
                        peerB.editorial.listOperator(author, c.workspaceId, siteId, "faq", deadlineMs = readBudget, hooks = waitHook).also {
                            if (releaseA.count > 0) disclosedDuringWait.incrementAndGet()
                        }
                    }
                }
            val detailF =
                pool.submit<Result<RecordDetail>> {
                    runCatching {
                        peerB.editorial
                            .getOperator(
                                author,
                                c.workspaceId,
                                siteId,
                                "faq",
                                seedId,
                                deadlineMs = readBudget,
                                hooks = waitHook,
                            ).also {
                                if (releaseA.count > 0) disclosedDuringWait.incrementAndGet()
                            }
                    }
                }
            check(waitingCount.await(5, TimeUnit.SECONDS))
            EditorialMetaDb.runtimeDataSource.activeConnections() shouldBe 0
            disclosedDuringWait.get() shouldBe 0
            assertPendingBarrierOutcome(c, peerB, author, siteId, seedId, settleBeforeDeadline, releaseA, writeA, listF, detailF)
        } finally {
            releaseA.countDown()
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList")
    private fun assertPendingBarrierOutcome(
        c: EditorialCluster,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        seedId: UUID,
        settleBeforeDeadline: Boolean,
        releaseA: CountDownLatch,
        writeA: java.util.concurrent.Future<Long>,
        listF: java.util.concurrent.Future<Result<RecordListPage>>,
        detailF: java.util.concurrent.Future<Result<RecordDetail>>,
    ) {
        if (settleBeforeDeadline) {
            releaseA.countDown()
            writeA.get(10, TimeUnit.SECONDS) shouldBe 2L
            val listRes = listF.get(10, TimeUnit.SECONDS).getOrThrow()
            val detailRes = detailF.get(10, TimeUnit.SECONDS).getOrThrow()
            listRes.items.single().editRevision shouldBe 2L
            listRes.items.single().workingRevision shouldBe 2L
            detailRes.editRevision shouldBe 2L
            detailRes.working.values["question"] shouldBe PagesValue.Text("After")
        } else {
            (listF.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            (detailF.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            releaseA.countDown()
            writeA.get(10, TimeUnit.SECONDS) shouldBe 2L
            peerB.editorial
                .listOperator(author, c.workspaceId, siteId, "faq")
                .items
                .single()
                .editRevision shouldBe 2L
            peerB.editorial
                .getOperator(author, c.workspaceId, siteId, "faq", seedId)
                .working.values["question"] shouldBe
                PagesValue.Text("After")
        }
    }

    fun runPreLockSweepRestartAndWriterHoldsLock(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("swp")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerA, store, site)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)

            val peerBRestarted = verifyPreLockSweepWithPeerBRestart(c, peerA, peerB, store, author, site.id, faqPin)
            verifyWriterHoldsLockRecovery(c, peerA, peerBRestarted, store, author, site.id, faqPin)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyPreLockSweepWithPeerBRestart(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ): PeerNode {
        val opId = UUID.randomUUID()
        val pausedA = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val futureA =
                pool.submit<Result<Any>> {
                    runCatching {
                        val cmd = RecordCommand.Create("doomed", faqPin, mapOf("question" to "Q", "answer" to "A"), "k-doomed")
                        val hook =
                            EditorialHooks(
                                afterReservationBeforeContentLock = {
                                    pausedA.countDown()
                                    check(releaseA.await(5, TimeUnit.SECONDS))
                                },
                            )
                        peerA.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            cmd,
                            deadlineMs = 200L,
                            hooks = hook,
                            operationId = opId,
                        )
                    }
                }
            check(pausedA.await(5, TimeUnit.SECONDS))
            val pendingRes = checkNotNull(c.prefix().pending)
            pendingRes.operationId shouldBe opId

            shouldThrow<IllegalStateException> {
                peerB.contentStores.recoverBound(pendingRes, afterContentCommit = { throw IllegalStateException("Simulated peer B crash") })
            }
            c.prefix().state shouldBe WorkspacePrefix.State.PENDING

            val peerBRestarted = c.startPeer("b")
            peerBRestarted.sweep().recoverReservation(pendingRes)
            c.prefix().state shouldBe WorkspacePrefix.State.READY
            val reservedSeq = pendingRes.target.metadata.committedSequence

            peerBRestarted.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
                val contentOp = ContentStoreJournal(db, store.schema).readOperation(opId)
                contentOp.shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
                contentOp.reservedSequence shouldBe reservedSeq
            }
            readSiteOperationOutcome(c.workspaceId, opId) shouldBe "CANCELLED"

            Thread.sleep(220L)
            releaseA.countDown()
            (futureA.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe PagesErrorCodes.CONTENT_CONFLICT
            peerBRestarted.editorial.listOperator(author, c.workspaceId, siteId, "faq").items shouldHaveSize 0
            return peerBRestarted
        } finally {
            releaseA.countDown()
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList")
    private fun verifyWriterHoldsLockRecovery(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        val lockHeld = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val op2 = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fWriter =
                pool.submit<UUID> {
                    val cmd = RecordCommand.Create("winner", faqPin, mapOf("question" to "W", "answer" to "W"), "k-win")
                    val hook =
                        EditorialHooks(
                            afterContentLockBeforeCommit = {
                                lockHeld.countDown()
                                check(releaseWriter.await(5, TimeUnit.SECONDS))
                            },
                        )
                    peerA.editorial
                        .executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            cmd,
                            deadlineMs = 4000L,
                            hooks = hook,
                            operationId = op2,
                        ).id
                }
            check(lockHeld.await(5, TimeUnit.SECONDS))
            val res2 = checkNotNull(c.prefix().pending)
            val fRecovery = pool.submit { peerB.sweep().recoverReservation(res2) }
            Thread.sleep(80L)
            releaseWriter.countDown()
            val winnerId = fWriter.get(10, TimeUnit.SECONDS)
            fRecovery.get(10, TimeUnit.SECONDS)
            c.prefix().state shouldBe WorkspacePrefix.State.READY
            peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
                val op = ContentStoreJournal(db, store.schema).readOperation(op2)
                op.shouldNotBeNull().outcome shouldBe OperationOutcome.COMMITTED
                op.recordId shouldBe winnerId
            }
            peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", winnerId).id shouldBe winnerId
        } finally {
            releaseWriter.countDown()
            pool.shutdownNow()
        }
    }

    fun runTwoPeerInstalledHoldAndPostCommitInterrupts(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("hold")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerA, store, site)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)

            val committedId = verifyAllRecordMutationAndCancelInterrupts(c, peerA, peerB, store, author, site.id, faqPin)
            verifyTwoPeerInstalledHold(c, peerA, peerB, author, site.id, committedId, faqPin)
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyAllRecordMutationAndCancelInterrupts(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ): UUID {
        lateinit var interrupted: WorkspaceReservation
        // 1. Applied record mutation interrupt afterContentCommit -> Peer B recovers & settles metadata + READY.
        val opContent = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            val cmd = RecordCommand.Create("post-int", faqPin, mapOf("question" to "PI", "answer" to "PI"), "k-pi")
            val hook =
                EditorialHooks(
                    afterContentCommit = {
                        interrupted = it
                        EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                        error("Crash after content commit")
                    },
                )
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd, hooks = hook, operationId = opContent)
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opContent
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.COMMITTED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        val committedId =
            peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
                val r = ContentStoreJournal(db, store.schema).readOperation(opContent)
                r.shouldNotBeNull().outcome shouldBe OperationOutcome.COMMITTED
                checkNotNull(r.recordId)
            }
        readSiteOperationOutcome(c.workspaceId, opContent) shouldBe "COMMITTED"

        // 2. Applied record mutation interrupt afterMetadataCommit -> Peer B settles witness READY.
        val opMeta = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            val hook =
                EditorialHooks(
                    afterMetadataCommit = {
                        interrupted = it
                        EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                        error("Crash after metadata commit")
                    },
                )
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Publish(committedId, 1L),
                hooks = hook,
                operationId = opMeta,
            )
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opMeta
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.COMMITTED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        readSiteOperationOutcome(c.workspaceId, opMeta) shouldBe "COMMITTED"
        peerB.editorial
            .getOperator(author, c.workspaceId, siteId, "faq", committedId)
            .published
            .shouldNotBeNull()
            .revision shouldBe 1L

        // 3. Applied record mutation interrupt afterWitnessReady (lost reply): witness already READY & true publishedRevision persisted!
        val opReady = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            val cmd = RecordCommand.Replace(committedId, 2L, "post-int", faqPin, mapOf("question" to "PI2", "answer" to "PI2"))
            val hook =
                EditorialHooks(afterWitnessReady = {
                    interrupted = it
                    EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                    error("Lost reply after READY")
                })
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd, hooks = hook, operationId = opReady)
        }
        interrupted.operationId shouldBe opReady
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.COMMITTED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        readSiteOperationOutcome(c.workspaceId, opReady) shouldBe "COMMITTED"
        val afterReady = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", committedId)
        afterReady.editRevision shouldBe 3L
        afterReady.published.shouldNotBeNull().revision shouldBe 1L

        // 4. Post-reservation cancellation interrupt afterOwningCancelCommit -> Peer B settles metadata & READY.
        val opCancel1 = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            val staleCmd = RecordCommand.Replace(committedId, 999L, "post-int", faqPin, mapOf("question" to "Bad", "answer" to "Bad"))
            val hook =
                EditorialHooks(
                    afterOwningCancelCommit = {
                        interrupted = it
                        EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                        error("Crash after owning cancel commit")
                    },
                )
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", staleCmd, hooks = hook, operationId = opCancel1)
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opCancel1
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.CANCELLED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            ContentStoreJournal(db, store.schema).readOperation(opCancel1).shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
        }
        readSiteOperationOutcome(c.workspaceId, opCancel1) shouldBe "CANCELLED"

        // 5. Post-reservation cancellation interrupt afterPeerCancelCommit -> Peer B settles witness READY.
        val opCancel2 = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            val staleCmd = RecordCommand.Replace(committedId, 999L, "post-int", faqPin, mapOf("question" to "Bad", "answer" to "Bad"))
            val hook =
                EditorialHooks(
                    afterPeerCancelCommit = {
                        interrupted = it
                        EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                        error("Crash after peer cancel commit")
                    },
                )
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", staleCmd, hooks = hook, operationId = opCancel2)
        }
        peerB.sweep().recoverReservation(checkNotNull(c.prefix().pending))
        interrupted.operationId shouldBe opCancel2
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.CANCELLED)
        c.prefix().state shouldBe WorkspacePrefix.State.READY
        peerB.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
            ContentStoreJournal(db, store.schema).readOperation(opCancel2).shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
        }
        readSiteOperationOutcome(c.workspaceId, opCancel2) shouldBe "CANCELLED"
        val opCancelReady = UUID.randomUUID()
        shouldThrow<IllegalStateException> {
            val stale = RecordCommand.Replace(committedId, 999L, "post-int", faqPin, mapOf("question" to "X", "answer" to "Y"))
            val hooks =
                EditorialHooks(
                    afterWitnessReady = {
                        interrupted = it
                        EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
                        error("Lost cancellation acknowledgement")
                    },
                )
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", stale, hooks = hooks, operationId = opCancelReady)
        }
        interrupted.operationId shouldBe opCancelReady
        verifySettledOperation(c, peerB, store, interrupted, OperationOutcome.CANCELLED)
        peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", committedId) shouldBe afterReady
        return committedId
    }

    @Suppress("LongParameterList")
    private fun verifyTwoPeerInstalledHold(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        recordId: UUID,
        faqPin: RecordShapePin,
    ) {
        val editA = RecordCommand.Replace(recordId, 3L, "post-int", faqPin, mapOf("question" to "Edit A", "answer" to "Edit A"))
        val editB = RecordCommand.Replace(recordId, 4L, "post-int", faqPin, mapOf("question" to "Edit B", "answer" to "Edit B"))
        peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", editA)
        peerB.editorial.executeSession(author, c.workspaceId, siteId, "faq", editB)
        peerA.editorial.getOperator(author, c.workspaceId, siteId, "faq", recordId).editRevision shouldBe 5L
        peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", recordId).editRevision shouldBe 5L

        val holdRes = c.runInstalledHold(c.workspaceId)
        io.kotest.assertions.withClue("stderr=${holdRes.stderr} stdout=${holdRes.stdout}") {
            holdRes.exitCode shouldBe 0
        }
        holdRes.stderr shouldBe ""
        val heldGen = WitnessCoordinates.document(holdRes.stdout.toByteArray())["hold_generation"] as String

        listOf(peerA, peerB).forEach { p ->
            val obs = p.continuity.observe(c.scope)
            obs.state shouldBe WorkspacePrefix.State.HELD
            obs.holdGeneration.toString() shouldBe heldGen
            shouldThrow<DatapipelinesException> { p.editorial.listOperator(author, c.workspaceId, siteId, "faq") }.code shouldBe
                PagesErrorCodes.PAGE_RECOVERY_HOLD
            val blocked = RecordCommand.Replace(recordId, 5L, "post-int", faqPin, mapOf("question" to "Blocked", "answer" to "Blocked"))
            shouldThrow<DatapipelinesException> { p.editorial.executeSession(author, c.workspaceId, siteId, "faq", blocked) }.code shouldBe
                PagesErrorCodes.PAGE_RECOVERY_HOLD
        }
    }

    fun readSiteOperationOutcome(
        workspaceId: UUID,
        operationId: UUID,
    ): String? =
        EditorialMetaDb.runtimeJdbc
            .queryForList(
                "SELECT status FROM public.site_operations WHERE workspace_id = ? AND operation_id = ?",
                String::class.java,
                workspaceId,
                operationId,
            ).firstOrNull()

    private fun insertUnsettledAdmission(
        workspaceId: UUID,
        bindingId: UUID,
        siteId: UUID,
    ): UUID {
        val id = UUID.randomUUID()
        val bytes = ByteArray(32) { 7 }
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO public.write_admissions(decision_id, command_id, command_digest, deadline_at, state, " +
                "caller_kind, caller_id, client_id, subject_id, subject_kind, channel, audience, scope, " +
                "workspace_id, resource_workspace_id, datasource_id, operation_id, resource_id, policy_id, " +
                "role_id, action, version, resource_version, policy_version, grant_revision) " +
                "VALUES (?, ?, ?, NOW() + INTERVAL '5 minutes', 'admitted', 'service', 'svc-1', 'c1', 'svc-1', " +
                "'service', 'rest', 'pages', 'workspace', ?, ?, ?, 'op-1', ?, 'pol-1', 'author', 'edit', 1, 1, 1, 1)",
            id,
            bytes,
            bytes,
            workspaceId.toString(),
            workspaceId.toString(),
            bindingId.toString(),
            siteId.toString(),
        )
        return id
    }
}

internal data class EditorialRowCounts(
    val records: Int,
    val revisions: Int,
    val createReceipts: Int,
)

internal fun editorialRowCounts(store: ProvisionedContentStore): EditorialRowCounts {
    fun count(table: String): Int {
        val relation = ContentStoreContract.qualified(store.schema, table)
        return checkNotNull(EditorialMetaDb.adminJdbc.queryForObject("SELECT count(*) FROM $relation", Int::class.java))
    }

    return EditorialRowCounts(count("content_records"), count("content_record_revisions"), count("content_create_requests"))
}

/** Observe both contenders after preflight and capture the actual reservations acquired under the single-head protocol. */
internal class EditorialRaceReservations(
    onPinned: () -> Unit = {},
) {
    private val barrier = CyclicBarrier(2)
    private val arrivals = ConcurrentHashMap.newKeySet<Thread>()
    val reservations = ConcurrentHashMap<UUID, WorkspaceReservation>()
    val hooks =
        EditorialHooks(
            beforeContentReservation = {
                if (arrivals.add(Thread.currentThread())) {
                    onPinned()
                    barrier.await(5, TimeUnit.SECONDS)
                }
            },
            afterReservationBeforeContentLock = {
                reservations[it.operationId] = it
            },
        )
}

/** Read each receipt by the original UUID, then compare the two stored markers to the independently observed ready head. */
internal fun verifySettledOperation(
    c: EditorialCluster,
    peer: PeerNode,
    store: ProvisionedContentStore,
    reservation: WorkspaceReservation,
    outcome: OperationOutcome,
) {
    val prefix = peer.continuity.observe(c.scope)
    prefix.state shouldBe WorkspacePrefix.State.READY
    prefix.settledOutcome(reservation) shouldBe outcome
    val markers = checkNotNull(prefix.markers)
    val seq = reservation.target.metadata.committedSequence
    val cancelled = outcome == OperationOutcome.CANCELLED
    val expectedMeta = if (cancelled) reservation.cancelledMarker() else reservation.target.metadata
    val prior = checkNotNull(reservation.predecessor.markers.content)
    val expectedContent = if (cancelled) prior.copy(committedSequence = seq) else checkNotNull(reservation.target.content)
    val latest = markers.metadata.committedSequence == seq
    if (latest) {
        markers.metadata shouldBe expectedMeta
        markers.content shouldBe expectedContent
    } else {
        markers.metadata.committedSequence shouldBe seq + 1L
    }
    val op = reservation.operationId
    checkNotNull(EditorialMetaDb.runtimeDataSource.connection).use { db ->
        val journal = WorkspaceJournal(db)
        val receipt = journal.readback(c.scope, op).shouldNotBeNull()
        receipt.operationId shouldBe op
        receipt.outcome shouldBe outcome
        receipt.metadata shouldBe expectedMeta
        journal.observe(c.scope) shouldBe markers.metadata
    }
    EditorialMetaDb.runtimeDataSource.assertNoMetadataConnectionOrTx()
    peer.pools.withConnection(store.bindingId, StoreRole.WRITER) { db ->
        val journal = ContentStoreJournal(db, store.schema)
        val receipt = journal.readOperation(op).shouldNotBeNull()
        receipt.operationId shouldBe op
        receipt.reservedSequence shouldBe seq
        receipt.outcome shouldBe outcome
        receipt.committedEpoch shouldBe expectedContent.epoch
        journal.observeMarker(c.scope, expectedContent.store) shouldBe markers.content
        if (cancelled) {
            receipt.recordId shouldBe null
            receipt.resultRevision shouldBe null
            receipt.refusalCode shouldBe null
        }
    }
}
