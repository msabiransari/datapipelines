package co.datapipelines.integration

import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.BindingValues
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
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.EditorialValidationException
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordBindingResult
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RenderAssets
import co.datapipelines.pages.RenderRequest
import co.datapipelines.pages.RenderResult
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Suppress("LargeClass")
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
            peer.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)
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
            val rev2 = setupPeer.mapping.setMapping(c.workspaceId, site.id, "faq-a", rev1, faqPin, principal = c.mappingAdmin)
            val rev3 = setupPeer.mapping.setMapping(c.workspaceId, site.id, "faq-b", rev2, faqPin, principal = c.mappingAdmin)
            setupPeer.mapping.setMapping(c.workspaceId, site.id, "ledger", rev3, ledgerPin, principal = c.mappingAdmin)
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
            receiver1.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)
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

    @Suppress("LongMethod")
    fun runSlugsReplayAndLiteralShadowing(tempDir: Path) {
        EditorialCluster(tempDir).use { c ->
            val store = c.provisionAndRegisterStore("slugs")
            val peerA = c.startPeer("a")
            val peerB = c.startPeer("b")
            val author = c.seedUser(WorkspaceRole.AUTHOR)
            val site = peerA.siteCommands.createDisabled(c.workspaceId, "site")
            val site2 = peerA.siteCommands.createDisabled(c.workspaceId, "site-two")
            val rev1 = c.attachSite(peerA, store, site)
            val rev2 = c.attachSite(peerA, store, site2)
            val faqPin = c.releaseShape(peerA, author.userId, "FaqEntry", faqV1Json())
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq", rev1, faqPin, principal = c.mappingAdmin)
            peerA.mapping.setMapping(c.workspaceId, site.id, "faq-two", rev1 + 1L, faqPin, principal = c.mappingAdmin)
            peerA.mapping.setMapping(c.workspaceId, site2.id, "faq", rev2, faqPin, principal = c.mappingAdmin)
            c.insertPublicGrant(site.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))
            c.insertPublicGrant(site.id, store.bindingId, "faq-two", faqPin, listOf("question", "answer"))
            c.insertPublicGrant(site2.id, store.bindingId, "faq", faqPin, listOf("question", "answer"))

            val malformedSlugs = listOf("", "MixedCase", "a%20b", "a--b", "a/b", "a".repeat(64))
            malformedSlugs.forEachIndexed { idx, bad ->
                shouldThrow<EditorialValidationException> {
                    val cmd = RecordCommand.Create(bad, faqPin, mapOf("question" to "Q", "answer" to "A"), "bad-$idx")
                    peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", cmd)
                }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
            }

            val slug63 = "a".repeat(63)
            val rec =
                peerA.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create(slug63, faqPin, mapOf("question" to "Q63", "answer" to "A63"), "k63"),
                )
            val beforeMalformedReplace = peerA.editorial.getOperator(author, c.workspaceId, site.id, "faq", rec.id)
            malformedSlugs.forEach { bad ->
                shouldThrow<EditorialValidationException> {
                    peerA.editorial.executeSession(
                        author,
                        c.workspaceId,
                        site.id,
                        "faq",
                        RecordCommand.Replace(rec.id, 1L, bad, faqPin, mapOf("question" to "Q", "answer" to "A")),
                    )
                }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
            }
            val afterMalformedReplace = peerA.editorial.getOperator(author, c.workspaceId, site.id, "faq", rec.id)
            afterMalformedReplace.editRevision shouldBe beforeMalformedReplace.editRevision
            afterMalformedReplace.updatedAt shouldBe beforeMalformedReplace.updatedAt
            afterMalformedReplace.updatedBy shouldBe beforeMalformedReplace.updatedBy

            // Identical no-op replace preserves all four audit fields and pointers.
            peerA.editorial
                .executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Replace(rec.id, 1L, slug63, faqPin, mapOf("question" to "Q63", "answer" to "A63")),
                ).editRevision shouldBe 1L
            peerA.editorial.getOperator(author, c.workspaceId, site.id, "faq", rec.id).updatedAt shouldBe beforeMalformedReplace.updatedAt

            peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(rec.id, 1L))
            val sibling =
                peerA.editorial.executeSession(
                    author,
                    c.workspaceId,
                    site.id,
                    "faq",
                    RecordCommand.Create("keep-me", faqPin, mapOf("question" to "QK", "answer" to "AK"), "k-keep"),
                )
            peerA.editorial.executeSession(author, c.workspaceId, site.id, "faq", RecordCommand.Publish(sibling.id, 1L))

            val literals = setOf("/faq/$slug63")
            EditorialValidation.detailLinkOrNull(slug63, "/faq/", literals).shouldBeNull()
            EditorialValidation.detailLinkOrNull("keep-me", "/faq/", literals) shouldBe "/faq/keep-me"
            val liveShape = EditorialValidation.decodeShape(faqPin, faqV1Json(), c.presentation)
            val liveRows =
                peerB.editorial.readPublicBinding(
                    c.workspaceId,
                    RecordBindingQuery(site.id, "faq", liveShape, listOf("question", "answer"), many = true, required = true),
                    requireSiteEnabled = false,
                )
            verifyRenderedLinks(c, faqPin, liveRows, slug63, literals)
            val sitemap =
                peerB.editorial.readPublicSitemap(
                    c.workspaceId,
                    site.id,
                    "faq",
                    faqPin.shapeId,
                    faqPin.shapeVersion,
                    listOf("question", "answer"),
                    "/faq/",
                    literalPaths = literals,
                    requireSiteEnabled = false,
                )
            sitemap.complete shouldBe true
            sitemap.entries.map { it.path } shouldBe listOf("/faq/keep-me")

            verifyCompetingSlugAndPlantedInvalid(c, peerA, peerB, store, author, site.id, faqPin, rec.id, slug63)
            verifyCreateReplayAfterEditAndArchive(c, peerA, peerB, store, author, site.id, faqPin)
            verifyTwoPeerApplicationReadBoundaries(c, peerA, peerB, store, author, site.id, site2.id, faqPin)
        }
    }

    private fun RecordBindingResult.toBindingValues(
        detailPrefix: String? = null,
        literalPaths: Set<String> = emptySet(),
    ): BindingValues.Rows {
        val projected =
            rows.map { row ->
                if (detailPrefix == null || EditorialValidation.detailLinkOrNull(row.slug, detailPrefix, literalPaths) != null) {
                    row.values + ("\$slug" to PagesValue.Text(row.slug))
                } else {
                    row.values
                }
            }
        return BindingValues.Rows(projected, hasNext)
    }

    private fun verifyRenderedLinks(
        c: EditorialCluster,
        pin: RecordShapePin,
        liveRows: RecordBindingResult,
        slug63: String,
        literals: Set<String>,
    ) {
        val body =
            """
            {"name":"Faq","site":"community","route":"/faq","title":"Questions",
             "metadata":{"description":"Synthetic questions","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"entries","component":"list@1","binding":"faq",
               "props":{"text_field":"question","detail_path":"/faq/{entry}","slug_field":"${'$'}slug"}}]},
             "parameters":{},"bindings":{"faq":{"type":"faq","records":"FaqEntry@1/public","cardinality":"many","required":true}},
             "demo":{"inputs":{},"rows":{"faq":[{"question":"Example","answer":"Answer"}]}}}
            """.trimIndent()
        val ctx =
            CompileContext(
                c.workspaceId.toString(),
                DesignKind.PAGE,
                DesignOperation.VALIDATE,
                BodyOrigin.SUBMITTED,
                DesignLimits(),
                singleShapeResolver(pin, faqV1Json()),
                ClosedDesignReader(),
                c.presentation,
            )

        fun render(
            source: String,
            path: String,
            values: BindingValues.Rows,
        ): String {
            val compiled = Pages.compiler().compile(source.toByteArray(), ctx) as CompileResult.Compiled
            val assets = RenderAssets(null, null, "/_pages/runtime/${"a".repeat(64)}.js")
            val nav = PageNavigation("faq", 1, path)
            val request = RenderRequest(checkNotNull(compiled.plan), mapOf("faq" to values), assets, c.presentation, nav)
            return (Pages.renderer().render(request) as RenderResult.Html).text
        }
        val html = render(body, "/faq", liveRows.toBindingValues("/faq/", literals))
        html shouldContain "Q63"
        html.contains("href=\"/faq/$slug63\"") shouldBe false
        html shouldContain "QK"
        html shouldContain "href=\"/faq/keep-me\""
        val literal = body.replace("\"route\":\"/faq\"", "\"route\":\"/faq/$slug63\"")
        render(literal, "/faq/$slug63", liveRows.toBindingValues("/faq/", literals)) shouldContain "Q63"
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyCompetingSlugAndPlantedInvalid(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        publishedId: UUID,
        takenSlug: String,
    ) {
        // Competing published slug: Record A is published at takenSlug (url-a); Record B is already published at url-b,
        // then B's working draft takes takenSlug and fails Publish (409), preserving BOTH url-a on A and url-b on B + all 4 audit fields!
        val recB =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("url-b", faqPin, mapOf("question" to "QB", "answer" to "AB"), "k-urlb"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(recB.id, 1L))
        peerA.editorial.executeSession(
            author,
            c.workspaceId,
            siteId,
            "faq",
            RecordCommand.Replace(recB.id, 2L, takenSlug, faqPin, mapOf("question" to "QB2", "answer" to "AB2")),
        )
        val snapA = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", publishedId)
        val snapB = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", recB.id)
        val refusedActor = c.seedUser(WorkspaceRole.AUTHOR)
        shouldThrow<DatapipelinesException> {
            peerA.editorial.executeSession(refusedActor, c.workspaceId, siteId, "faq", RecordCommand.Publish(recB.id, 3L))
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        val afterA = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", publishedId)
        val afterB = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", recB.id)
        afterA.published.shouldNotBeNull().slug shouldBe takenSlug
        afterB.published.shouldNotBeNull().slug shouldBe "url-b"
        afterA shouldBe snapA
        afterB shouldBe snapB
        afterA.updatedAt shouldBe snapA.updatedAt
        afterB.updatedAt shouldBe snapB.updatedAt
        afterA.createdAt shouldBe snapA.createdAt
        afterB.createdAt shouldBe snapB.createdAt

        // Free-slug Replace vs Publish race at counter 1: loser MUST fail specifically on stale expected_revision!
        val freeRec =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("free-race-slug", faqPin, mapOf("question" to "FR", "answer" to "FR"), "k-free-race"),
            )
        runFreeSlugSaveVsPublishRace(c, peerA, peerB, store, author, siteId, faqPin, freeRec.id)

        // Separate stored working_slug corruption vs stored JSONB value corruption on Publish,
        // preserving prior publication and all 4 audit fields.
        val tbl = ContentStoreContract.qualified(store.schema, "content_record_revisions")
        val corruptSlugRec =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("good-slug-1", faqPin, mapOf("question" to "Good1", "answer" to "Good1"), "k-plant-slug"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(corruptSlugRec.id, 1L))
        peerA.editorial.executeSession(
            author,
            c.workspaceId,
            siteId,
            "faq",
            RecordCommand.Replace(corruptSlugRec.id, 2L, "good-slug-1b", faqPin, mapOf("question" to "Draft1", "answer" to "Draft1")),
        )
        val beforeSlugCorrupt = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", corruptSlugRec.id)
        EditorialMetaDb.adminJdbc.update(
            "UPDATE $tbl SET working_slug = 'BAD SLUG' WHERE record_id = ? AND revision = 2",
            corruptSlugRec.id,
        )
        shouldThrow<EditorialValidationException> {
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(corruptSlugRec.id, 3L))
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        verifyPublishedAndAuditPreserved(store, peerB, c, siteId, faqPin, corruptSlugRec.id, "good-slug-1", beforeSlugCorrupt)

        val corruptValRec =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("good-val-1", faqPin, mapOf("question" to "GoodV", "answer" to "GoodV"), "k-plant-val"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(corruptValRec.id, 1L))
        peerA.editorial.executeSession(
            author,
            c.workspaceId,
            siteId,
            "faq",
            RecordCommand.Replace(corruptValRec.id, 2L, "good-val-2", faqPin, mapOf("question" to "DraftV", "answer" to "DraftV")),
        )
        val beforeValCorrupt = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", corruptValRec.id)
        EditorialMetaDb.adminJdbc.update(
            "UPDATE $tbl SET payload_json = '{\"question\":12345,\"answer\":\"ok\"}'::jsonb WHERE record_id = ? AND revision = 2",
            corruptValRec.id,
        )
        shouldThrow<EditorialValidationException> {
            peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Publish(corruptValRec.id, 3L))
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        verifyPublishedAndAuditPreserved(store, peerB, c, siteId, faqPin, corruptValRec.id, "good-val-1", beforeValCorrupt)
    }

    @Suppress("LongParameterList")
    private fun verifyPublishedAndAuditPreserved(
        store: ProvisionedContentStore,
        peerB: PeerNode,
        c: EditorialCluster,
        siteId: UUID,
        faqPin: RecordShapePin,
        recordId: UUID,
        expectedPublishedSlug: String,
        before: co.datapipelines.pages.RecordDetail,
    ) {
        val faqShape = EditorialValidation.decodeShape(faqPin, faqV1Json(), c.presentation)
        val pubRow =
            peerB.editorial
                .readPublicBinding(
                    c.workspaceId,
                    RecordBindingQuery(
                        siteId,
                        "faq",
                        faqShape,
                        listOf("question"),
                        many = false,
                        required = true,
                        slug = expectedPublishedSlug,
                    ),
                    requireSiteEnabled = false,
                ).rows
                .single()
        pubRow.recordId shouldBe recordId
        pubRow.slug shouldBe expectedPublishedSlug
        val recTbl = ContentStoreContract.qualified(store.schema, "content_records")
        val row =
            EditorialMetaDb.adminJdbc.queryForMap(
                "SELECT published_revision, edit_revision, created_by, created_at, updated_by, updated_at FROM $recTbl WHERE id = ?",
                recordId,
            )
        (row["published_revision"] as Number).toLong() shouldBe checkNotNull(before.published).revision
        (row["edit_revision"] as Number).toLong() shouldBe before.editRevision
        row["created_by"] shouldBe before.createdBy
        row["updated_by"] shouldBe before.updatedBy
        (row["created_at"] as java.sql.Timestamp).toInstant() shouldBe before.createdAt
        (row["updated_at"] as java.sql.Timestamp).toInstant() shouldBe before.updatedAt
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun runFreeSlugSaveVsPublishRace(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
        recordId: UUID,
    ) {
        val before = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", recordId)
        before.editRevision shouldBe 1L
        val race =
            EditorialRaceReservations {
                peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", recordId).editRevision shouldBe 1L
            }
        val op1 = UUID.randomUUID()
        val op2 = UUID.randomUUID()
        val beforeRows = editorialRowCounts(store)
        val beforeSequence = checkNotNull(c.prefix().markers).metadata.committedSequence
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val f1 =
                pool.submit<Result<Any>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        val vals = mapOf("question" to "NewFree", "answer" to "NewFree")
                        peerA.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            RecordCommand.Replace(recordId, 1L, "free-race-slug-v2", faqPin, vals),
                            hooks = race.hooks,
                            operationId = op1,
                        )
                    }
                }
            val f2 =
                pool.submit<Result<Any>> {
                    start.await(5, TimeUnit.SECONDS)
                    runCatching {
                        peerB.editorial.executeSession(
                            author,
                            c.workspaceId,
                            siteId,
                            "faq",
                            RecordCommand.Publish(recordId, 1L),
                            hooks = race.hooks,
                            operationId = op2,
                        )
                    }
                }
            start.countDown()
            val results = listOf(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS))
            io.kotest.assertions.withClue(results.mapNotNull { it.exceptionOrNull()?.stackTraceToString() }) {
                results.count { it.isSuccess } shouldBe 1
            }
            val failure = results.single { it.isFailure }.exceptionOrNull() as DatapipelinesException
            failure.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
            failure.message.orEmpty() shouldContain "expected_revision"
            val persisted = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", recordId)
            val replaced = results.first().isSuccess
            val (winner, loser) = if (replaced) op1 to op2 else op2 to op1
            verifySettledOperation(c, peerB, store, race.reservations.getValue(winner), OperationOutcome.COMMITTED)
            verifySettledOperation(c, peerB, store, race.reservations.getValue(loser), OperationOutcome.CANCELLED)
            val newRevisions = if (replaced) 1 else 0
            editorialRowCounts(store) shouldBe beforeRows.copy(revisions = beforeRows.revisions + newRevisions)
            persisted.editRevision shouldBe 2L
            persisted.working.revision shouldBe if (replaced) 2L else 1L
            persisted.working.slug shouldBe if (replaced) "free-race-slug-v2" else "free-race-slug"
            persisted.published?.revision shouldBe if (replaced) null else 1L
            persisted.published?.slug shouldBe if (replaced) null else "free-race-slug"
            persisted.createdAt shouldBe before.createdAt
            (persisted.updatedAt >= before.updatedAt) shouldBe true
            c.prefix().state shouldBe co.datapipelines.pages.witness.WorkspacePrefix.State.READY
            checkNotNull(c.prefix().markers).metadata.committedSequence shouldBe beforeSequence + 2L
            persisted.working.values.getValue("question") shouldBe PagesValue.Text(if (replaced) "NewFree" else "FR")
            persisted.published?.values?.get("question") shouldBe if (replaced) null else PagesValue.Text("FR")
            persisted.createdBy shouldBe author.userId.toString()
            persisted.updatedBy shouldBe author.userId.toString()
        } finally {
            pool.shutdownNow()
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyCreateReplayAfterEditAndArchive(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        faqPin: RecordShapePin,
    ) {
        // Concurrent same-key Create race: 1 record, 1 create receipt, both callers get same {id, editRevision=1}.
        val beforeRows = editorialRowCounts(store)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val start = CountDownLatch(1)
            val race = EditorialRaceReservations()
            val beforeSequence = checkNotNull(c.prefix().markers).metadata.committedSequence
            val sameCmd = RecordCommand.Create("conc-create", faqPin, mapOf("question" to "CC", "answer" to "CC"), "k-conc-same")
            val fA =
                pool.submit<co.datapipelines.pages.RecordMutationReceipt> {
                    start.await(5, TimeUnit.SECONDS)
                    peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", sameCmd, deadlineMs = 4000L, hooks = race.hooks)
                }
            val fB =
                pool.submit<co.datapipelines.pages.RecordMutationReceipt> {
                    start.await(5, TimeUnit.SECONDS)
                    peerB.editorial.executeSession(author, c.workspaceId, siteId, "faq", sameCmd, deadlineMs = 4000L, hooks = race.hooks)
                }
            start.countDown()
            val rA = fA.get(10, TimeUnit.SECONDS)
            val rB = fB.get(10, TimeUnit.SECONDS)
            rA.id shouldBe rB.id
            rA.editRevision shouldBe 1L
            rB.editRevision shouldBe 1L
            val receiptTbl = ContentStoreContract.qualified(store.schema, "content_create_requests")
            val cnt =
                EditorialMetaDb.adminJdbc.queryForObject(
                    "SELECT count(*) FROM $receiptTbl WHERE idempotency_key = 'k-conc-same'",
                    Int::class.java,
                )!!
            cnt shouldBe 1
            listOf(rA, rB).count { it.created } shouldBe 1
            listOf(rA, rB).count { it.replayed } shouldBe 1
            val records = ContentStoreContract.qualified(store.schema, "content_records")
            EditorialMetaDb.adminJdbc.queryForObject(
                "SELECT count(*) FROM $records WHERE site_id = ? AND id = ?",
                Int::class.java,
                siteId,
                rA.id,
            ) shouldBe 1
            val accepted = peerB.editorial.getOperator(author, c.workspaceId, siteId, "faq", rA.id)
            accepted.editRevision shouldBe 1L
            accepted.working.revision shouldBe 1L
            accepted.createdAt shouldBe accepted.updatedAt
            accepted.createdBy shouldBe author.userId.toString()
            accepted.updatedBy shouldBe accepted.createdBy
            val revisions = ContentStoreContract.qualified(store.schema, "content_record_revisions")
            EditorialMetaDb.adminJdbc.queryForObject(
                "SELECT count(*) FROM $revisions WHERE record_id = ?",
                Int::class.java,
                rA.id,
            ) shouldBe 1
            editorialRowCounts(store) shouldBe
                EditorialRowCounts(
                    beforeRows.records + 1,
                    beforeRows.revisions + 1,
                    beforeRows.createReceipts + 1,
                )
            val ordered = race.reservations.values.sortedBy { it.target.metadata.committedSequence }
            checkNotNull(c.prefix().markers).metadata.committedSequence shouldBe beforeSequence + ordered.size
            ordered
                .first()
                .target.metadata.committedSequence shouldBe beforeSequence + 1L
            verifySettledOperation(c, peerB, store, ordered.first(), OperationOutcome.COMMITTED)
            ordered.drop(1).forEach { verifySettledOperation(c, peerB, store, it, OperationOutcome.CANCELLED) }
            c.prefix().state shouldBe co.datapipelines.pages.witness.WorkspacePrefix.State.READY
        } finally {
            pool.shutdownNow()
        }

        val raw = """{"slug":"replay-rec","shape_version":"FaqEntry@1","values":{"question":"RQ","answer":"RA"}}""".toByteArray()
        val created = peerA.editorial.executeSessionCreateWire(author, c.workspaceId, siteId, "faq", "k-rep", raw)
        val vals2 = mapOf("question" to "RQ2", "answer" to "RA2")
        peerA.editorial.executeSession(
            author,
            c.workspaceId,
            siteId,
            "faq",
            RecordCommand.Replace(created.id, 1L, "replay-rec-2", faqPin, vals2),
        )
        peerA.editorial.executeSession(author, c.workspaceId, siteId, "faq", RecordCommand.Archive(created.id, 2L))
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
            peerB.editorial.executeSession(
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
            peerB.editorial.executeSession(
                author,
                c.workspaceId,
                siteId,
                "faq",
                RecordCommand.Create("replay-rec", faqPin, diffVals, "k-rep"),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyTwoPeerApplicationReadBoundaries(
        c: EditorialCluster,
        peerA: PeerNode,
        peerB: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        site1Id: UUID,
        site2Id: UUID,
        faqPin: RecordShapePin,
    ) {
        val faqShape = EditorialValidation.decodeShape(faqPin, faqV1Json(), c.presentation)
        // Cross-site & cross-type duplicated slug isolation on two peers.
        val s2Rec =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                site2Id,
                "faq",
                RecordCommand.Create("dup-slug", faqPin, mapOf("question" to "Site2Q", "answer" to "Site2A"), "k-s2"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, site2Id, "faq", RecordCommand.Publish(s2Rec.id, 1L))
        val t2Rec =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                site1Id,
                "faq-two",
                RecordCommand.Create("dup-slug", faqPin, mapOf("question" to "Type2Q", "answer" to "Type2A"), "k-t2"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, site1Id, "faq-two", RecordCommand.Publish(t2Rec.id, 1L))

        val typeQuery =
            RecordBindingQuery(site1Id, "faq-two", faqShape, listOf("question"), many = false, required = true, slug = "dup-slug")
        val second =
            peerB.editorial
                .readPublicBinding(c.workspaceId, typeQuery, requireSiteEnabled = false)
                .rows
                .single()
        second.recordId shouldBe t2Rec.id
        second.values["question"] shouldBe PagesValue.Text("Type2Q")

        // 0-row detail fixture -> 404; 1-row detail fixture -> succeeds; 2-row equal working slug -> 500 PAGE_BINDING_INVALID.
        shouldThrow<DatapipelinesException> {
            peerB.editorial.readPublicBinding(
                c.workspaceId,
                RecordBindingQuery(site1Id, "faq", faqShape, listOf("question"), many = false, required = true, slug = "dup-slug"),
                requireSiteEnabled = false,
            )
        }.code shouldBe PagesErrorCodes.CONTENT_NOT_FOUND
        peerB.editorial
            .readPublicBinding(
                c.workspaceId,
                RecordBindingQuery(site2Id, "faq", faqShape, listOf("question"), many = false, required = true, slug = "dup-slug"),
                requireSiteEnabled = false,
            ).rows
            .single()
            .values["question"] shouldBe PagesValue.Text("Site2Q")

        peerA.editorial.executeSession(
            author,
            c.workspaceId,
            site2Id,
            "faq",
            RecordCommand.Create("same-work", faqPin, mapOf("question" to "W1", "answer" to "W1"), "kw-eq1"),
        )
        peerA.editorial.executeSession(
            author,
            c.workspaceId,
            site2Id,
            "faq",
            RecordCommand.Create("same-work", faqPin, mapOf("question" to "W2", "answer" to "W2"), "kw-eq2"),
        )
        shouldThrow<DatapipelinesException> {
            peerB.editorial.readWorkingPreview(
                author,
                c.workspaceId,
                RecordBindingQuery(site2Id, "faq", faqShape, listOf("question"), many = false, required = true, slug = "same-work"),
                { true },
                { true },
            )
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        // Independent compact-UTF-8 byte-exact fit and +1 overflow through real Application readPublicBinding on Peer B.
        val exactSource = """{"answer":"Site2A","question":"Site2Q"}""".toByteArray(Charsets.UTF_8).size.toLong()
        val exactProj = """{"answer":"Site2A","question":"Site2Q"}""".toByteArray(Charsets.UTF_8).size.toLong()
        val fitQ =
            RecordBindingQuery(
                site2Id,
                "faq",
                faqShape,
                listOf("question", "answer"),
                many = true,
                required = true,
                maxSourceBytes = exactSource,
                maxProjectedBytes = exactProj,
            )
        peerB.editorial.readPublicBinding(c.workspaceId, fitQ, requireSiteEnabled = false).rows shouldHaveSize 1
        shouldThrow<DatapipelinesException> {
            peerB.editorial.readPublicBinding(c.workspaceId, fitQ.copy(maxSourceBytes = exactSource - 1L), requireSiteEnabled = false)
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        shouldThrow<DatapipelinesException> {
            peerB.editorial.readPublicBinding(c.workspaceId, fitQ.copy(maxProjectedBytes = exactProj - 1L), requireSiteEnabled = false)
        }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        // Stale + foreign caller/site/type/filter operator cursors refused before rows on Peer B.
        val page1 = peerB.editorial.listOperator(author, c.workspaceId, site1Id, "faq", RecordListFilter.ALL, limit = 1)
        val cursor = page1.nextCursor.shouldNotBeNull()
        peerB.editorial
            .listOperator(author, c.workspaceId, site1Id, "faq", RecordListFilter.ALL, limit = 1, cursor = cursor)
            .items
            .isNotEmpty() shouldBe true
        verifyWorkspaceCursor(c, peerB, store, author, site1Id, cursor)
        val otherUser = c.seedUser(WorkspaceRole.AUTHOR)

        fun refuse(
            actor: AuthenticatedPrincipal = author,
            site: UUID = site1Id,
            type: String = "faq",
            filter: RecordListFilter = RecordListFilter.ALL,
        ) {
            shouldThrow<DatapipelinesException> {
                peerB.editorial.listOperator(actor, c.workspaceId, site, type, filter, limit = 1, cursor = cursor)
            }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        }
        refuse(actor = otherUser)
        refuse(site = site2Id)
        refuse(type = "faq-two")
        refuse(filter = RecordListFilter.WORKING)
        // Advance sequence -> old cursor becomes stale and is refused.
        val extra =
            peerA.editorial.executeSession(
                author,
                c.workspaceId,
                site2Id,
                "faq",
                RecordCommand.Create("zz-lookahead", faqPin, mapOf("question" to "LZ", "answer" to "LZ"), "k-lz"),
            )
        peerA.editorial.executeSession(author, c.workspaceId, site2Id, "faq", RecordCommand.Publish(extra.id, 1L))
        shouldThrow<DatapipelinesException> {
            peerB.editorial.listOperator(author, c.workspaceId, site1Id, "faq", RecordListFilter.ALL, limit = 1, cursor = cursor)
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST

        // Invalid lookahead row (corrupt JSON on row 2) refuses paged public read on page 1 (pageSize = 1) on Peer B.
        val pubTbl = ContentStoreContract.qualified(store.schema, "published_content_records")
        EditorialMetaDb.adminJdbc.update(
            "UPDATE $pubTbl SET public_payload_json = '{\"question\":999,\"answer\":\"bad\"}'::jsonb WHERE record_id = ?",
            extra.id,
        )
        shouldThrow<DatapipelinesException> {
            peerB.editorial.readPublicBinding(
                c.workspaceId,
                RecordBindingQuery(
                    site2Id,
                    "faq",
                    faqShape,
                    listOf("question", "answer"),
                    many = true,
                    required = true,
                    pageSize = 1,
                    page = 1,
                ),
                requireSiteEnabled = false,
            )
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
    }

    private fun verifyWorkspaceCursor(
        c: EditorialCluster,
        peer: PeerNode,
        store: ProvisionedContentStore,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        cursor: String,
    ) {
        val actor =
            co.datapipelines.pages.ScopedActor(
                c.workspaceId,
                siteId,
                "faq",
                author.userId.toString(),
                EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION,
                setOf(co.datapipelines.pages.EditorialCapability.READ),
                true,
            )
        val marker = checkNotNull(c.prefix().markers?.content)
        val tag = "${store.bindingId}:${marker.store.generation}"
        store.openWriterConnection().use { db ->
            fun resume(workspace: UUID) =
                peer.recordService.listOperator(
                    actor.copy(workspaceId = workspace),
                    db,
                    store.schema,
                    RecordListFilter.ALL,
                    1,
                    cursor,
                    marker.committedSequence,
                    tag,
                )
            resume(c.workspaceId).items.isNotEmpty() shouldBe true
            shouldThrow<DatapipelinesException> { resume(UUID.randomUUID()) }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        }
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
