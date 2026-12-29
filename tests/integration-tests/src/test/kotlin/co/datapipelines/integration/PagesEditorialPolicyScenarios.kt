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
import co.datapipelines.application.pages.PagesWriterInventory
import co.datapipelines.application.pages.SelectionCommand
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialRecordRepository
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreRole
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
import java.util.concurrent.atomic.AtomicBoolean

internal object PagesEditorialPolicyScenarios {
    fun runIncompatibleReaderAndRestrictedSql(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("sql")
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peer, store, site)
            val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val incompatPin = c.releaseShape(peer, author.userId, "IncompatibleReader", PagesEditorialCoreScenarios.incompatibleShapeJson())
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin)

            val vals1 = mapOf("question" to "Q1", "answer" to "A1", "editor_note" to "secret")
            val rec = peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Create("r1", faqPin, vals1, "k1"))
            peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 1L))
            c.insertPublicGrant(site.id, store.bindingId, "faq", incompatPin, listOf("question", "required_extra"))

            val freshVals = mapOf("question" to "Q2", "answer" to "A2")
            val fresh =
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("r2", faqPin, freshVals, "k2"),
                )
            fresh.created shouldBe true
            fresh.publishedRevision.shouldBeNull()
            val replVals = mapOf("question" to "Q1-new", "answer" to "A1-new")
            peer.editorial
                .executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Replace(rec.id, 2L, "r1", faqPin, replVals),
                ).editRevision shouldBe
                3L
            shouldThrow<DatapipelinesException> {
                peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 3L))
            }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
            peer.editorial
                .executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Withdraw(rec.id, 3L),
                ).publishedRevision
                .shouldBeNull()
            peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Archive(rec.id, 4L))

            EditorialMetaDb.runtimeJdbc.update("DELETE FROM site_exposure_grants WHERE site_id = ?", site.id)
            c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))
            peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(fresh.id, 1L))
            verifyRestrictedReaderSql(store)
        }
    }

    private fun verifyRestrictedReaderSql(store: ProvisionedContentStore) {
        store.openReaderConnection().use { db ->
            val markerView = ContentStoreContract.qualified(store.schema, ContentStoreContract.MARKER_VIEW)
            val pubView = ContentStoreContract.qualified(store.schema, ContentStoreContract.PUBLISHED_VIEW)
            db.createStatement().use { st ->
                st.executeQuery("SELECT committed_sequence FROM $markerView").use { it.next() shouldBe true }
                st.executeQuery("SELECT published_slug, public_payload_json::text FROM $pubView").use { rs ->
                    rs.next() shouldBe true
                    rs.getString("public_payload_json").contains("editor_note") shouldBe false
                }
            }
            ContentStoreContract.tables.forEach { table ->
                val fq = ContentStoreContract.qualified(store.schema, table)
                shouldThrow<SQLException> { db.createStatement().use { it.executeQuery("SELECT 1 FROM $fq LIMIT 1") } }
            }
            shouldThrow<SQLException> { db.createStatement().use { it.executeQuery("SELECT 1 FROM public.users LIMIT 1") } }
        }
    }

    fun runQuotasAtCeilings(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("quota")
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site1 = peer.siteCommands.createDisabled(c.workspaceId, "q-records")
            val site2 = peer.siteCommands.createDisabled(c.workspaceId, "q-revisions")
            val rev1 = c.attachSite(peer, store, site1)
            val rev2 = c.attachSite(peer, store, site2)
            val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peer.mapping.setMapping(c.workspaceId, site1.id, "faq", rev1, faqPin)
            peer.mapping.setMapping(c.workspaceId, site2.id, "faq", rev2, faqPin)
            verifyRecordCeiling(c, peer, store, author, site1.id, faqPin)
            verifyRevisionCeiling(c, peer, store, author, site2.id, faqPin)
        }
    }

    private fun verifyRecordCeiling(
        c: EditorialCluster,
        peer: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        seedBulkRecords(store, siteId, faqPin, count = 9_999)
        val lastVals = mapOf("question" to "Last", "answer" to "Slot")
        val slot10k =
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("last-slot", faqPin, lastVals, "k-10k"),
            )
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(slot10k.id, 1L))
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Withdraw(slot10k.id, 2L))
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("over-10k", faqPin, lastVals, "k-over"),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_QUOTA
        peer.editorial
            .executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Create("last-slot", faqPin, lastVals, "k-10k"))
            .replayed shouldBe true
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Archive(slot10k.id, 3L))
    }

    private fun verifyRevisionCeiling(
        c: EditorialCluster,
        peer: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        val initVals = mapOf("question" to "R1", "answer" to "R1")
        val live =
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("rev-host", faqPin, initVals, "k-rh"),
            )
        seedBulkRevisions(store, live.id, faqPin, startRev = 2, count = 99_998)
        val v100k = mapOf("question" to "R100k", "answer" to "R100k")
        peer.editorial
            .executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Replace(live.id, 1L, "rev-host", faqPin, v100k),
            ).editRevision shouldBe
            2L
        shouldThrow<DatapipelinesException> {
            val over = mapOf("question" to "Over", "answer" to "Over")
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Replace(live.id, 2L, "rev-host", faqPin, over),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_QUOTA
        peer.editorial
            .executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Replace(live.id, 2L, "rev-host", faqPin, v100k),
            ).editRevision shouldBe
            2L
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Archive(live.id, 2L))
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
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peer, store, site)
            val v1 = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            val v2 = c.releaseShape(peer, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV2LabelOnlyJson(), v1.shapeId)
            val revMap = peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, v1)
            c.insertPublicGrant(site.id, store.bindingId, "faq", v1, listOf("question", "answer"))

            val createV1 = RecordCommand.Create("orig", v1, mapOf("question" to "Q1", "answer" to "A1"), "k-orig")
            val recV1 = peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", createV1)
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", revMap, v2)
            verifyPostSwitchReplaysAndFirstPublish(c, peer, author, site.id, v1, v2, createV1, recV1.id)
            verifyRevokedReplayAndDistinctChannels(c, author, site.id, v2, createV1)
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

    private fun verifyRevokedReplayAndDistinctChannels(
        c: EditorialCluster,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        v2: RecordShapePin,
        createV1: RecordCommand.Create,
    ) {
        EditorialMetaDb.runtimeJdbc.update("UPDATE workspace_members SET role = 'viewer' WHERE user_id = ?", author.userId)
        val peerB = c.startPeer("b")
        shouldThrow<DatapipelinesException> {
            peerB.editorial.executeSession(author, c.workspaceId, siteId, "faq", createV1)
        }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN

        val caps = setOf(EditorialCapability.READ, EditorialCapability.EDIT)
        val vals = mapOf("question" to "C", "answer" to "C")
        val aConsent = ScopedActor(c.workspaceId, siteId, "faq", "shared-actor", "consent:c1:1", caps, false)
        val aService = ScopedActor(c.workspaceId, siteId, "faq", "shared-actor", "service:s1:1", caps, false)
        val d1 = peerB.editorial.executeDirect(aConsent, RecordCommand.Create("ch-1", v2, vals, "k-ch"))
        val d2 = peerB.editorial.executeDirect(aService, RecordCommand.Create("ch-2", v2, vals, "k-ch"))
        (d1.id != d2.id) shouldBe true
        peerB.editorial.executeDirect(aConsent, RecordCommand.Create("ch-1", v2, vals, "k-ch")).id shouldBe d1.id
        peerB.editorial.executeDirect(aService, RecordCommand.Create("ch-2", v2, vals, "k-ch")).id shouldBe d2.id
    }

    fun runRolesGrantRevocationAndTwoPeerAdapterRemoval(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("roles")
            val missing = PagesWriterInventory.complete().without(PagesWriterInventory.EDITORIAL_RECORD_WRITER)
            val eligible = PolicyPort { PolicyDecision.Approved }
            val peerAMissing = c.startPeer("a", writerInventory = missing, policyPort = eligible)
            val peerBMissing = c.startPeer("b", writerInventory = missing, policyPort = eligible)
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerAMissing.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peerAMissing, store, site)

            listOf(peerAMissing, peerBMissing).forEach { p ->
                shouldThrow<DatapipelinesException> { p.siteCommands.enableSite(c.workspaceId, site.id, rev1) }.code shouldBe
                    PagesErrorCodes.PAGE_REQUIREMENT_MISSING
            }
            EditorialMetaDb.runtimeJdbc.queryForObject("SELECT enabled FROM sites WHERE id = ?", Boolean::class.java, site.id) shouldBe
                false

            val peerA = c.startPeer("a", writerInventory = PagesWriterInventory.complete(), policyPort = eligible)
            val revEnabled = peerA.siteCommands.enableSite(c.workspaceId, site.id, rev1)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", PagesEditorialCoreScenarios.faqV1Json())
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", revEnabled, faqPin)
            val grantId = c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))
            verifyRolesAndGrantRevocation(c, peerA, author, site.id, faqPin, grantId)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyRolesAndGrantRevocation(
        c: EditorialCluster,
        peerA: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        grantId: UUID,
    ) {
        val wsAdmin = c.seedUser(WorkspaceRole.WORKSPACE_ADMIN)
        val superAdmin = c.seedUser(role = null, superAdmin = true)
        val viewer = c.seedUser(WorkspaceRole.VIEWER)
        val promoter = c.seedUser(WorkspaceRole.PROMOTER)
        val vals = mapOf("question" to "QA", "answer" to "AA")
        val rAuthor =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("r-a", faqPin, vals, "k-ra"),
            )
        peerA.editorial.executeSession(wsAdmin, c.workspaceId, siteId, "faq", RecordCommand.Publish(rAuthor.id, 1L))
        peerA.editorial.listOperator(superAdmin, c.workspaceId, siteId, "faq").items shouldHaveSize 1
        listOf(viewer, promoter).forEach { denied ->
            shouldThrow<DatapipelinesException> { peerA.editorial.listOperator(denied, c.workspaceId, siteId, "faq") }.code shouldBe
                EditorialSessionAuthority.AUTH_FORBIDDEN
        }
        KeyRole.entries.forEach { kr ->
            val kp = author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.ENDPOINT, keyRole = kr)
            shouldThrow<DatapipelinesException> { peerA.editorial.listOperator(kp, c.workspaceId, siteId, "faq") }.code shouldBe
                EditorialSessionAuthority.AUTH_SESSION_REQUIRED
        }
        val faqShape = EditorialValidation.decodeShape(faqPin, PagesEditorialCoreScenarios.faqV1Json(), c.presentation)
        val revoked = AtomicBoolean(false)
        val q = RecordBindingQuery(siteId, "faq", faqShape, listOf("question", "answer"), many = true, required = true)
        shouldThrow<DatapipelinesException> {
            peerA.editorial.readPublicBinding(
                c.workspaceId,
                q,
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

    fun runSelectionServiceRetainedPinsAndStockControls(tempDir: Path) {
        listOf(false, true).forEach { archiveSecond ->
            verifyBoundShapeDiscardHistory(tempDir.resolve(if (archiveSecond) "arc" else "wd"), archiveSecond)
        }
        verifyNeverEnrolledStockDiscardControl()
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
            val revMap = peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, v1)
            val v1Vals = mapOf("question" to "Q1", "answer" to "A1")
            val rec = peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Create("p1", v1, v1Vals, "k1"))
            peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 1L))
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", revMap, v2)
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

    private fun verifyNeverEnrolledStockDiscardControl() {
        val stockWs = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Stock')",
            stockWs,
            "stock-$stockWs",
        )
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO users(id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'U', 'oidc', ?, TRUE, FALSE)",
            actorId,
            "stock-$actorId@example.invalid",
            actorId.toString(),
        )
        val buildBytes = requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
        val compat = DesignCompatibility(PagesCapabilities.verifyBuild(buildBytes))
        val writer =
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
        val cmds = DesignCommands(writer, comp, compat, true, RefusingProtectedSelectionPort(), null)
        val sel = SelectionService(cmds, PageReleaseService(cmds), ShapeReleaseService(cmds))
        val shapeAddr = DesignAddress(stockWs, DesignKind.SHAPE, UUID.randomUUID())
        cmds.save(DesignEdit(shapeAddr, actorId, null), PagesEditorialCoreScenarios.faqV1Json("StockShape"))
        val expDraft =
            writer.locked(shapeAddr) { db ->
                val f = requireNotNull(PostgresDesignRepository(db, compat, true).find(shapeAddr, 1))
                ExpectedDesign(f.version, f.digest, f.head.revision)
            }
        sel.commit(SelectionCommand(shapeAddr, DesignTransition.RELEASE, expDraft, actorId))
        val expRel =
            writer.locked(shapeAddr) { db ->
                val f = requireNotNull(PostgresDesignRepository(db, compat, true).find(shapeAddr, 1))
                ExpectedDesign(f.version, f.digest, f.head.revision)
            }
        sel.commit(SelectionCommand(shapeAddr, DesignTransition.DISCARD, expRel, actorId)).currentVersion.shouldBeNull()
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
