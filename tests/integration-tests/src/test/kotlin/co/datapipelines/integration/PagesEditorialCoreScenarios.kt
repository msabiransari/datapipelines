package co.datapipelines.integration

import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignResolver
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.EditorialValidationException
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object PagesEditorialCoreScenarios {
    fun faqV1Json(name: String = "FaqEntry"): ByteArray =
        """
        {
          "name":"$name",
          "fields":[
            {"id":"question","label":"Question","type":"STRING","nullable":false},
            {"id":"answer","label":"Answer","type":"STRING","nullable":false},
            {"id":"editor_note","label":"Editor Note","type":"STRING","nullable":true}
          ],
          "projections":{"public":["question","answer"],"editor":["question","answer","editor_note"]}
        }
        """.trimIndent().toByteArray()

    fun faqV2LabelOnlyJson(): ByteArray =
        """
        {
          "name":"FaqEntry",
          "fields":[
            {"id":"question","label":"FAQ Question","type":"STRING","nullable":false},
            {"id":"answer","label":"FAQ Answer","type":"STRING","nullable":false},
            {"id":"editor_note","label":"Internal Note","type":"STRING","nullable":true}
          ],
          "projections":{"public":["question","answer"],"editor":["question","answer","editor_note"]}
        }
        """.trimIndent().toByteArray()

    fun faqV2OptionalFieldJson(): ByteArray =
        """
        {
          "name":"FaqEntry",
          "fields":[
            {"id":"question","label":"Question","type":"STRING","nullable":false},
            {"id":"answer","label":"Answer","type":"STRING","nullable":false},
            {"id":"summary","label":"Summary","type":"STRING","nullable":true},
            {"id":"editor_note","label":"Editor Note","type":"STRING","nullable":true}
          ],
          "projections":{"public":["question","answer","summary"],"editor":["question","answer","summary","editor_note"]}
        }
        """.trimIndent().toByteArray()

    fun incompatibleShapeJson(name: String = "IncompatibleReader"): ByteArray =
        """
        {
          "name":"$name",
          "fields":[
            {"id":"question","label":"Question","type":"STRING","nullable":false},
            {"id":"required_extra","label":"Required Extra","type":"STRING","nullable":false}
          ],
          "projections":{"public":["question","required_extra"],"editor":["question","required_extra"]}
        }
        """.trimIndent().toByteArray()

    fun decimalShapeJson(): ByteArray =
        """
        {
          "name":"LedgerEntry",
          "fields":[
            {"id":"amount","label":"Amount","type":"BIGDECIMAL","nullable":false,"precision":1024,"scale":6,"display_scale":6}
          ],
          "projections":{"public":["amount"],"editor":["amount"]}
        }
        """.trimIndent().toByteArray()

    fun runB511B514(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("b511")
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peer.siteCommands.createDisabled(c.workspaceId, "docs")
            val rev1 = c.attachSite(peer, store, site)
            val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", faqV1Json())
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin)
            c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))
            val faqShape = EditorialValidation.decodeShape(faqPin, faqV1Json(), c.presentation)

            val created =
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("one", faqPin, mapOf("question" to "Q1", "answer" to "A1"), "k1"),
                )
            peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(created.id, 1L))
            val q = RecordBindingQuery(site.id, "faq", faqShape, listOf("question", "answer"), many = true, required = true)
            peer.editorial.readWorkingPreview(author, c.workspaceId, q, { true }, { true })
            peer.editorial.readPublicBinding(c.workspaceId, q, requireSiteEnabled = false)
            peer.recordService.counters.writes
                .get() shouldBe 2L
            peer.recordService.counters.workingReads
                .get() shouldBe 1L
            peer.recordService.counters.publishedReads
                .get() shouldBe 1L

            verifySampleZeroCallsAndStoreOutage(c, peer, store, faqPin, q)
        }
    }

    private fun verifySampleZeroCallsAndStoreOutage(
        c: EditorialCluster,
        peer: PeerNode,
        store: ProvisionedContentStore,
        faqPin: RecordShapePin,
        q: RecordBindingQuery,
    ) {
        peer.recordService.counters.reset()
        val lowered =
            Pages.compiler().compile(
                samplePageBody(rowCount = 2),
                CompileContext(
                    c.workspaceId.toString(),
                    DesignKind.PAGE,
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    DesignLimits(maxRows = 1),
                    singleShapeResolver(faqPin, faqV1Json()),
                    ClosedDesignReader(),
                    c.presentation,
                ),
            )
        (lowered !is CompileResult.Compiled) shouldBe true
        peer.recordService.counters.writes
            .get() shouldBe 0L
        peer.recordService.counters.workingReads
            .get() shouldBe 0L
        peer.recordService.counters.publishedReads
            .get() shouldBe 0L

        peer.editorial.readPublicBinding(c.workspaceId, q.copy(maxRows = 1), requireSiteEnabled = false).rows shouldHaveSize 1
        peer.pools.dispose(store.bindingId)
        shouldThrow<DatapipelinesException> {
            peer.editorial.readPublicBinding(c.workspaceId, q, requireSiteEnabled = false)
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
    }

    fun runB516B517(tempDir: Path) {
        EditorialCluster(tempDir, authoring = true, currencyCode = null).use { c ->
            val store = c.provisionAndRegisterStore("b516")
            val setupPeer = c.startPeer("a", authoringEnabled = true)
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = setupPeer.siteCommands.createDisabled(c.workspaceId, "help")
            val rev1 = c.attachSite(setupPeer, store, site)
            val faqPin = c.releaseShape(setupPeer, author.userId, "FaqEntry", faqV1Json())
            val faqV2Pin = c.releaseShape(setupPeer, author.userId, "FaqEntry", faqV2LabelOnlyJson(), faqPin.shapeId)
            val ledgerPin = c.releaseShape(setupPeer, author.userId, "LedgerEntry", decimalShapeJson())
            val rev2 = setupPeer.mapping.setMapping(c.workspaceId, site.id, "faq-a", rev1, faqPin)
            val rev3 = setupPeer.mapping.setMapping(c.workspaceId, site.id, "faq-b", rev2, faqPin)
            setupPeer.mapping.setMapping(c.workspaceId, site.id, "ledger", rev3, ledgerPin)
            c.insertPublicGrant(site.id, store.bindingId, "faq-a", faqPin, listOf("question", "answer"))
            c.insertPublicGrant(site.id, store.bindingId, "faq-b", faqPin, listOf("question", "answer"))

            val peer = c.startPeer("b", authoringEnabled = false)
            verifyFaqPreviewAndTwoTypes(c, peer, author, site.id, faqPin, faqV2Pin)
            verifyDecimalLimitsCurrencyUnset(c, peer, author, site.id, ledgerPin)
        }
    }

    private fun verifyFaqPreviewAndTwoTypes(
        c: EditorialCluster,
        peer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        stalePin: RecordShapePin,
    ) {
        val faqShape = EditorialValidation.decodeShape(faqPin, faqV1Json(), c.presentation)
        val valsA = mapOf("question" to "Pub A", "answer" to "Ans A", "editor_note" to "canary-a")
        val a1 = peer.editorial.executeSession(author, c.workspaceId, siteId, "faq-a", RecordCommand.Create("shared", faqPin, valsA, "ka"))
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq-a", RecordCommand.Publish(a1.id, 1L))
        val draftA = mapOf("question" to "Draft A", "answer" to "Draft Ans", "editor_note" to "canary-a2")
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq-a", RecordCommand.Replace(a1.id, 2L, "shared", faqPin, draftA))
        val valsB = mapOf("question" to "Pub B", "answer" to "Ans B", "editor_note" to "canary-b")
        val b1 = peer.editorial.executeSession(author, c.workspaceId, siteId, "faq-b", RecordCommand.Create("shared", faqPin, valsB, "kb"))
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq-b", RecordCommand.Publish(b1.id, 1L))

        val qA = RecordBindingQuery(siteId, "faq-a", faqShape, listOf("question", "answer"), many = true, required = true)
        val preview = peer.editorial.readWorkingPreview(author, c.workspaceId, qA, { true }, { true })
        preview.rows.single().values["question"] shouldBe PagesValue.Text("Draft A")
        preview.rows
            .single()
            .values
            .containsKey("editor_note") shouldBe false
        val pubA = peer.editorial.readPublicBinding(c.workspaceId, qA, requireSiteEnabled = false)
        pubA.rows.single().values["question"] shouldBe PagesValue.Text("Pub A")
        pubA.rows
            .single()
            .values
            .containsKey("editor_note") shouldBe false
        val qB = RecordBindingQuery(siteId, "faq-b", faqShape, listOf("question", "answer"), many = true, required = true)
        peer.editorial
            .readPublicBinding(c.workspaceId, qB, requireSiteEnabled = false)
            .rows
            .single()
            .values["question"] shouldBe PagesValue.Text("Pub B")
        verifyMissingMappingAndStalePin(c, peer, author, siteId, faqPin, stalePin)
    }

    private fun verifyMissingMappingAndStalePin(
        c: EditorialCluster,
        peer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        stalePin: RecordShapePin,
    ) {
        val sample = mapOf("question" to "Q", "answer" to "A")
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(author, c.workspaceId, siteId, "unmapped", RecordCommand.Create("x", faqPin, sample, "ku"))
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(author, c.workspaceId, siteId, "faq-a", RecordCommand.Create("stale", stalePin, sample, "ks"))
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
    }

    private fun verifyDecimalLimitsCurrencyUnset(
        c: EditorialCluster,
        peer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        ledgerPin: RecordShapePin,
    ) {
        val badDescriptor =
            """{"name":"BadScale","fields":[{"id":"amount","label":"Amt","type":"DECIMAL",""" +
                """"nullable":false,"precision":10,"scale":2,"display_scale":-1}],""" +
                """"projections":{"public":["amount"],"editor":["amount"]}}"""
        val compiled =
            Pages.compiler().compile(
                badDescriptor.toByteArray(),
                CompileContext(
                    c.workspaceId.toString(),
                    DesignKind.SHAPE,
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    DesignLimits(),
                    singleShapeResolver(ledgerPin, decimalShapeJson()),
                    ClosedDesignReader(),
                    PagesPresentations.productionDefault(null),
                ),
            ) as CompileResult.Invalid
        compiled.code shouldBe PagesErrorCodes.SHAPE_INVALID_DESIGN
        compiled.issues.any { it.path.contains("display_scale") || it.path.contains("fields") } shouldBe true

        val digits1025 = "9".repeat(1025)
        val ex =
            shouldThrow<EditorialValidationException> {
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    siteId,
                    "ledger",
                    RecordCommand.Create("over", ledgerPin, mapOf("amount" to digits1025), "kd-over"),
                )
            }
        ex.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        ex.issues.any { it.path == "/values/amount" } shouldBe true

        val digits1024 = "${"9".repeat(1018)}.${"9".repeat(6)}"
        peer.editorial
            .executeSession(
                author,
                c.workspaceId,
                siteId,
                "ledger",
                RecordCommand.Create("exact-max", ledgerPin, mapOf("amount" to digits1024), "kd-ok"),
            ).created shouldBe true
    }

    fun runB544(tempDir: Path) {
        EditorialCluster(tempDir, authoring = false).use { c ->
            val store = c.provisionAndRegisterStore("b544")
            val authorPeer = c.startPeer("a", authoringEnabled = true)
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val faqPin = c.releaseShape(authorPeer, author.userId, "FaqEntry", faqV1Json())
            val faqShape = EditorialValidation.decodeShape(faqPin, faqV1Json(), c.presentation)

            c.runAuthoringDisabledStartupCheck()
            val receiver1 = c.startPeer("b", authoringEnabled = false)
            val site = receiver1.siteCommands.createDisabled(c.workspaceId, "never-enabled")
            val rev1 = c.attachSite(receiver1, store, site)
            receiver1.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin)
            c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))

            val pubVals = mapOf("question" to "Pub Q", "answer" to "Pub A")
            val created =
                receiver1.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("pub-slug", faqPin, pubVals, "b544-k1"),
                )
            receiver1.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(created.id, 1L))
            val workVals = mapOf("question" to "Work Q", "answer" to "Work A")
            receiver1.editorial.executeSession(
                author,
                c.workspaceId,
                site.id,
                "faq",
                RecordCommand.Replace(created.id, 2L, "working-slug", faqPin, workVals),
            )
            verifyB544RestartAndDraftRefusals(c, authorPeer, author, site.id, created.id, faqShape)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyB544RestartAndDraftRefusals(
        c: EditorialCluster,
        authorPeer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        recordId: UUID,
        faqShape: co.datapipelines.pages.EditorialShape,
    ) {
        c.runAuthoringDisabledStartupCheck()
        val receiver2 = c.startPeer("b", authoringEnabled = false)
        EditorialMetaDb.runtimeJdbc.queryForObject("SELECT enabled FROM sites WHERE id = ?", Boolean::class.java, siteId) shouldBe false
        val opDetail = receiver2.editorial.getOperator(author, c.workspaceId, siteId, "faq", recordId)
        opDetail.working.revision shouldBe 2L
        opDetail.working.slug shouldBe "working-slug"
        opDetail.working.values["question"] shouldBe PagesValue.Text("Work Q")

        val pubQ =
            RecordBindingQuery(siteId, "faq", faqShape, listOf("question", "answer"), many = false, required = true, slug = "pub-slug")
        val pubRead = receiver2.editorial.readPublicBinding(c.workspaceId, pubQ, requireSiteEnabled = false)
        pubRead.rows.single().recordId shouldBe recordId
        pubRead.rows.single().values["question"] shouldBe PagesValue.Text("Pub Q")

        val draftShape = DesignAddress(c.workspaceId, DesignKind.SHAPE, UUID.randomUUID())
        authorPeer.designCommands.save(DesignEdit(draftShape, author.userId, null), faqV1Json("DraftOnlyShape"))
        shouldThrow<IllegalStateException> { c.runAuthoringDisabledStartupCheck() }.message shouldContain "shape"
        EditorialMetaDb.adminJdbc.update("DELETE FROM shape_versions WHERE object_id = ?", draftShape.id)
        EditorialMetaDb.adminJdbc.update("DELETE FROM shapes WHERE id = ?", draftShape.id)

        val draftPage = DesignAddress(c.workspaceId, DesignKind.PAGE, UUID.randomUUID())
        val validDraftPage =
            """{"access_policy":"public-directory","bindings":{},"layout":"single-column@1",""" +
                """"metadata":{"description":"Who we are","index":true},"name":"DraftGuide","parameters":{},""" +
                """"route":"/draft-guide","site":"community","slots":{"main":[{"component":"heading@1",""" +
                """"id":"intro","props":{"text":"Draft"}}]},"theme":{"preset":"light"},""" +
                """"title":"Draft Guide"}"""
        authorPeer.designCommands.save(DesignEdit(draftPage, author.userId, null), validDraftPage.toByteArray())
        shouldThrow<IllegalStateException> { c.runAuthoringDisabledStartupCheck() }.message shouldContain "page"
    }

    fun runSlugsReplayAndLiteralShadowing(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("slugs")
            val peer = c.startPeer("a")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peer.siteCommands.createDisabled(c.workspaceId, "site")
            val rev1 = c.attachSite(peer, store, site)
            val faqPin = c.releaseShape(peer, author.userId, "FaqEntry", faqV1Json())
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin)
            c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))

            listOf("", "MixedCase", "a%20b", "a--b", "a/b", "a".repeat(64)).forEachIndexed { idx, bad ->
                shouldThrow<EditorialValidationException> {
                    val cmd = RecordCommand.Create(bad, faqPin, mapOf("question" to "Q", "answer" to "A"), "bad-$idx")
                    peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", cmd)
                }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
            }

            val slug63 = "a".repeat(63)
            val rec =
                peer.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create(slug63, faqPin, mapOf("question" to "Q63", "answer" to "A63"), "k63"),
                )
            peer.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 1L))
            val sitemap =
                peer.editorial.readPublicSitemap(
                    c.workspaceId,
                    site.id,
                    "faq",
                    faqPin.shapeId,
                    faqPin.shapeVersion,
                    listOf("question", "answer"),
                    "/faq/",
                    literalPaths = setOf("/faq/$slug63"),
                    requireSiteEnabled = false,
                )
            sitemap.entries shouldHaveSize 0
            verifyCompetingSlugAndPlantedInvalid(c, peer, store, author, site.id, faqPin, rec.id, slug63)
            verifyCreateReplayAfterEditAndArchive(c, peer, author, site.id, faqPin)
        }
    }

    @Suppress("LongParameterList")
    private fun verifyCompetingSlugAndPlantedInvalid(
        c: EditorialCluster,
        peer: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        publishedId: UUID,
        takenSlug: String,
    ) {
        val other =
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create(takenSlug, faqPin, mapOf("question" to "Dup", "answer" to "Dup"), "k-dup"),
            )
        shouldThrow<DatapipelinesException> {
            peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(other.id, 1L))
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT

        runSaveVsPublishRace(c, peer, author, siteId, faqPin, other.id)

        val badSlugRec =
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("good-1", faqPin, mapOf("question" to "Good", "answer" to "Good"), "k-plant-1"),
            )
        val tbl = ContentStoreContract.qualified(store.schema, "content_record_revisions")
        EditorialMetaDb.adminJdbc.update("UPDATE $tbl SET working_slug = 'BAD SLUG' WHERE record_id = ?", badSlugRec.id)
        shouldThrow<EditorialValidationException> {
            peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(badSlugRec.id, 1L))
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        peer.editorial
            .getOperator(author, c.workspaceId, siteId, "faq", publishedId)
            .published
            .shouldNotBeNull()
            .slug shouldBe takenSlug
    }

    private fun runSaveVsPublishRace(
        c: EditorialCluster,
        peer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        recordId: UUID,
    ) {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val f1 =
                pool.submit<Result<Any>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        val vals = mapOf("question" to "New", "answer" to "New")
                        peer.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            RecordCommand.Replace(recordId, 1L, "other-ok", faqPin, vals),
                        )
                    }
                }
            val f2 =
                pool.submit<Result<Any>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching { peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(recordId, 1L)) }
                }
            start.countDown()
            val results = listOf(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS))
            results.count { it.isSuccess } shouldBe 1
            results.count { it.isFailure } shouldBe 1
        } finally {
            pool.shutdownNow()
        }
    }

    private fun verifyCreateReplayAfterEditAndArchive(
        c: EditorialCluster,
        peer: PeerNode,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        val raw = """{"slug":"replay-rec","values":{"question":"RQ","answer":"RA"}}""".toByteArray()
        val cmd1 = RecordCommand.Create("replay-rec", faqPin, mapOf("question" to "RQ", "answer" to "RA"), "k-rep", raw)
        val created = peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", cmd1)
        val vals2 = mapOf("question" to "RQ2", "answer" to "RA2")
        peer.editorial.executeSession(
            author,
            c.workspaceId,
            siteId,
            "faq",
            RecordCommand.Replace(created.id, 1L, "replay-rec-2", faqPin, vals2),
        )
        peer.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Archive(created.id, 2L))
        val seqBefore =
            checkNotNull(
                c
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )

        val equivVals = mapOf("answer" to "RA", "question" to "RQ", "editor_note" to null)
        val replayed =
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("replay-rec", faqPin, equivVals, "k-rep"),
            )
        replayed.replayed shouldBe true
        replayed.id shouldBe created.id
        c
            .prefix()
            .markers
            ?.metadata
            ?.committedSequence shouldBe seqBefore

        shouldThrow<DatapipelinesException> {
            val diffVals = mapOf("question" to "DIFF", "answer" to "RA")
            peer.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("replay-rec", faqPin, diffVals, "k-rep"),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
    }

    private fun singleShapeResolver(
        pin: RecordShapePin,
        body: ByteArray,
    ): DesignResolver =
        object : DesignResolver {
            override fun shape(
                workspaceId: String,
                reference: ObjectReference,
            ): ShapeResolution =
                if (reference.name == pin.shapeName && reference.version == pin.shapeVersion) {
                    ShapeResolution.Resolved(DesignPin("shape", pin.shapeName, pin.shapeVersion, true, pin.digest), body)
                } else {
                    ShapeResolution.NotFound
                }

            override fun pipeline(
                workspaceId: String,
                reference: ObjectReference,
            ): PipelineResolution = PipelineResolution.NotFound
        }

    private fun samplePageBody(rowCount: Int): ByteArray {
        val rows = (1..rowCount).joinToString(",") { i -> """{"question":"Q$i","answer":"A$i"}""" }
        return """
            {
              "format": 2,
              "name": "faq-page",
              "route": "/faq",
              "title": "FAQ",
              "bindings": {
                "items": {
                  "kind": "records",
                  "source": "faq",
                  "shape": {"name": "FaqEntry", "version": 1},
                  "fields": ["question", "answer"],
                  "many": true,
                  "required": true,
                  "sample": {"rows": [$rows]}
                }
              },
              "sections": [
                {
                  "kind": "list",
                  "binding": "items",
                  "item": {"title": {"field": "question"}, "summary": {"field": "answer"}}
                }
              ]
            }
            """.trimIndent().toByteArray()
    }
}
