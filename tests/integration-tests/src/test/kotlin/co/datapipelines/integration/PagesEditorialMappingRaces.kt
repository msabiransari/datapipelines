package co.datapipelines.integration

import co.datapipelines.application.pages.EditorMappingHooks
import co.datapipelines.application.pages.EditorialHooks
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.ContentStoreBusyException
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
            val incompat = c.releaseShape(peerA, author.userId, "Incompatible", PagesEditorialCoreScenarios.incompatibleShapeJson())
            val revMap = peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqV1)

            verifyPostReservationLoserAndPrePinZeroOps(c, peerA, peerB, store, author, site.id, faqV1, incompat)
            val revArt = peerA.mapping.setMapping(c.workspaceId, site.id, "articles", revMap, faqV1)
            val revSwitched = verifyMappingOrder1(c, peerA, peerB, author, site.id, revArt, faqV1, incompat)
            verifyMappingOrder2(c, peerA, peerB, author, site.id, revSwitched, faqV1, incompat)
            verifyMetadataFirstMappingSweep(c, peerA, peerB, store, site.id, revSwitched, incompat)
        }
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
                    peerA.mapping.setMapping(c.workspaceId, siteId, "articles", revArt, incompat, deadlineMs = 4000L, hooks = hook)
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
        faqV1: RecordShapePin,
        incompat: RecordShapePin,
    ) {
        val lockHeld = CountDownLatch(1)
        val releaseCreate = CountDownLatch(1)
        val mapWaiting = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fCreate =
                pool.submit<UUID> {
                    val vals = mapOf("question" to "Q", "required_extra" to "E")
                    val cmd = RecordCommand.Create("new-rec", incompat, vals, "km2")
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
                        peerB.mapping.setMapping(c.workspaceId, siteId, "articles", revSwitched, faqV1, deadlineMs = 4000L, hooks = hook)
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
                        peerA.mapping.setMapping(c.workspaceId, siteId, "other-type", revSite, targetPin, 150L, hook, opId)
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
            val peer = c.startPeer("a", defaultDeadlineMs = 150L)
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peer, store, site)
            val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin)

            val initVals = mapOf("question" to "Q", "answer" to "A")
            val rec =
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("b1", faqPin, initVals, "kb1"),
                )
            peer.editorial.listOperator(author, c.workspaceId, site.id, "faq").items shouldHaveSize 1

            verifyWriterPoolBusyAndRecovery(c, peer, store, author, site.id, rec.id, faqPin)
            verifyWorkspaceDeactivationOpaque404(c, author, site.id, rec.id, faqPin)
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

    private fun verifyWorkspaceDeactivationOpaque404(
        c: EditorialCluster,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        recordId: UUID,
        faqPin: RecordShapePin,
    ) {
        EditorialMetaDb.runtimeJdbc.update("UPDATE workspaces SET deactivated_at = NOW() WHERE id = ?", c.workspaceId)
        val peerB = c.startPeer("b")
        shouldThrow<DatapipelinesException> { peerB.editorial.listOperator(author, c.workspaceId, siteId, "faq") }.code shouldBe
            EditorialSessionAuthority.WORKSPACE_NOT_FOUND
        shouldThrow<DatapipelinesException> { peerB.editorial.listOperator(author, UUID.randomUUID(), siteId, "faq") }.code shouldBe
            EditorialSessionAuthority.WORKSPACE_NOT_FOUND
        shouldThrow<DatapipelinesException> {
            val vals = mapOf("question" to "X", "answer" to "X")
            peerB.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Replace(recordId, 2L, "b1", faqPin, vals))
        }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND
    }
}
