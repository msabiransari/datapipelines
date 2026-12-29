package co.datapipelines.pages

import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.typesystem.body.StructuredBodyLimits
import co.datapipelines.typesystem.body.StructuredBodyRefusalReason
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Pure unit coverage of P5 editorial domain models, validation, compatibility and bound-pending continuity. */
class EditorialDomainUnitTest {
    private val presentation = PagesPresentations.productionDefault(null)
    private val shapeId = UUID.randomUUID()

    private fun faqShape(
        version: Int = 1,
        extraOptional: Boolean = false,
        questionLabel: String = "Question",
    ): EditorialShape {
        val extra =
            if (extraOptional) {
                """,{"id":"subtitle","label":"Subtitle","type":"STRING","nullable":true,"max_length":100}"""
            } else {
                ""
            }
        val extraEditor = if (extraOptional) ""","subtitle"""" else ""
        val json =
            """
            {
              "name":"FaqEntry",
              "fields":[
                {"id":"question","label":"$questionLabel","type":"STRING","nullable":false,"max_length":200},
                {"id":"answer","label":"Answer","type":"STRING","nullable":false,"control":"multiline"},
                {"id":"editor_note","label":"Editor Note","type":"STRING","nullable":true}$extra
              ],
              "projections":{
                "public":["question","answer"],
                "editor":["question","answer","editor_note"$extraEditor]
              }
            }
            """.trimIndent()
        val pin = RecordShapePin(shapeId, version, "FaqEntry", "a".repeat(64))
        return EditorialValidation.decodeShape(pin, json.toByteArray(Charsets.UTF_8), presentation)
    }

    private fun moneyShape(displayScale: Int = 2): EditorialShape {
        val json =
            """
            {
              "name":"PriceItem",
              "fields":[
                {"id":"title","label":"Title","type":"STRING","nullable":false,"max_length":80},
                {"id":"currency","label":"Currency","type":"STRING","nullable":false,"max_length":3},
                {"id":"amount","label":"Amount","type":"BIGDECIMAL","nullable":true,"precision":1050,"scale":2,
                 "display":{"row":"currency"},"display_scale":$displayScale},
                {"id":"count","label":"Count","type":"BIGINTEGER","nullable":true},
                {"id":"active","label":"Active","type":"BOOLEAN","nullable":false},
                {"id":"tag","label":"Tag","type":"STRING","nullable":true,"choices":["news","faq"]}
              ],
              "projections":{
                "public":["title","currency","amount"],
                "editor":["title","currency","amount","count","active","tag"]
              }
            }
            """.trimIndent()
        val pin = RecordShapePin(UUID.randomUUID(), 1, "PriceItem", "b".repeat(64))
        return EditorialValidation.decodeShape(pin, json.toByteArray(Charsets.UTF_8), presentation)
    }

    @Test
    fun `slug grammar accepts 1 to 63 lowercase ASCII segments and rejects malformed inputs`() {
        EditorialValidation.validSlug("a") shouldBe true
        EditorialValidation.validSlug("faq-entry-1") shouldBe true
        EditorialValidation.validSlug("a".repeat(63)) shouldBe true

        val invalid = listOf("", "Faq", "a%20b", "a--b", "-a", "a-", "a/b", "a".repeat(64), "a_b")
        for (bad in invalid) {
            EditorialValidation.validSlug(bad) shouldBe false
        }
    }

    @Test
    fun `bounded wire decoding enforces exact byte fit, depth 64 vs 65, nested value rejections, closed keys and invalid UTF-8`() {
        val shape = faqShape()
        val resolve: (String) -> RecordShapePin = { ref ->
            ref shouldBe "FaqEntry@1"
            shape.pin
        }
        verifyExactByteFitAndReplaceWire(resolve)
        verifyWireDepthAndProgrammaticBounds(shape, resolve)
        verifyWireSyntaxAndCompactBytes(resolve)
    }

    private fun verifyExactByteFitAndReplaceWire(resolve: (String) -> RecordShapePin) {
        val wireJson = """{"slug":"ok","shape_version":"FaqEntry@1","values":{"question":"Q","answer":"A"}}"""
        val wireBytes = wireJson.toByteArray(Charsets.UTF_8)

        val decodedCreate = RecordCommand.Create.fromWire(wireBytes, "k-fit", resolve, maxBytes = wireBytes.size.toLong())
        decodedCreate.slug shouldBe "ok"
        decodedCreate.values["question"] shouldBe "Q"
        EditorialValidation.enforceCommandBounds(decodedCreate, maxBytes = wireBytes.size.toLong())

        shouldThrow<DatapipelinesException> {
            RecordCommand.Create.fromWire(wireBytes, "k-over", resolve, maxBytes = wireBytes.size.toLong() - 1L)
        }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        val replaceJson = """{"expected_revision":1,"slug":"ok","shape_version":"FaqEntry@1","values":{"question":"Q","answer":"A"}}"""
        val replaceBytes = replaceJson.toByteArray(Charsets.UTF_8)
        val decodedReplace = RecordCommand.Replace.fromWire(UUID.randomUUID(), replaceBytes, resolve, maxBytes = replaceBytes.size.toLong())
        decodedReplace.expectedRevision shouldBe 1L
        shouldThrow<DatapipelinesException> {
            RecordCommand.Replace.fromWire(UUID.randomUUID(), replaceBytes, resolve, maxBytes = replaceBytes.size.toLong() - 1L)
        }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
    }

    private fun verifyWireDepthAndProgrammaticBounds(
        shape: EditorialShape,
        resolve: (String) -> RecordShapePin,
    ) {
        val decoder = StructuredBodyDecoder(StructuredBodyLimits(65_536L, EditorialValidation.MAX_WIRE_NESTING_DEPTH))
        EditorialValidation.MAX_WIRE_NESTING_DEPTH shouldBe 64
        val depth64Json = nestedValueEnvelope(totalDepth = 64)
        val depth65Json = nestedValueEnvelope(totalDepth = 65)
        (decoder.decode(depth64Json.toByteArray(Charsets.UTF_8)) is StructuredBodyDecoding.Decoded) shouldBe true
        val dec65 = decoder.decode(depth65Json.toByteArray(Charsets.UTF_8)) as StructuredBodyDecoding.Refused
        dec65.refusal.reason shouldBe StructuredBodyRefusalReason.TOO_DEEP

        val cmd64 = RecordCommand.Create.fromWire(depth64Json.toByteArray(Charsets.UTF_8), "k-d64", resolve, maxBytes = 65_536L)
        val err64 =
            shouldThrow<EditorialValidationException> {
                EditorialValidation.validateEditorSubmission(cmd64.slug, cmd64.values, shape, presentation)
            }
        err64.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        err64.issues.any { it.path == "/values/question" } shouldBe true

        for (depth in listOf(65, 100, 101)) {
            val payload = nestedValueEnvelope(totalDepth = depth).toByteArray(Charsets.UTF_8)
            val err =
                shouldThrow<EditorialValidationException> {
                    RecordCommand.Create.fromWire(payload, "k-d$depth", resolve, maxBytes = 65_536L)
                }
            err.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
            err.issues.none { it.path == "/values/question" } shouldBe true
        }

        val deepMap = buildNestedMap(extraDepth = 63)
        shouldThrow<EditorialValidationException> {
            EditorialValidation.enforceCommandBounds(
                RecordCommand.Create("ok", shape.pin, mapOf("question" to deepMap, "answer" to "A"), "k-prog-d65"),
                maxBytes = 65_536L,
            )
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        shouldThrow<DatapipelinesException> {
            EditorialValidation.enforceCommandBounds(
                RecordCommand.Create("ok", shape.pin, mapOf("question" to "x".repeat(200), "answer" to "A"), "k-prog-big"),
                maxBytes = 128L,
            )
        }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
    }

    private fun verifyWireSyntaxAndCompactBytes(resolve: (String) -> RecordShapePin) {
        val wireJson = """{"slug":"ok","shape_version":"FaqEntry@1","values":{"question":"Q","answer":"A"}}"""
        val dupWire = """{"slug":"ok","slug":"ok2","shape_version":"FaqEntry@1","values":{"question":"Q","answer":"A"}}"""
        shouldThrow<EditorialValidationException> {
            RecordCommand.Create.fromWire(dupWire.toByteArray(Charsets.UTF_8), "k-dup", resolve, 4096L)
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        val unknownTop = """{"slug":"ok","shape_version":"FaqEntry@1","values":{"question":"Q","answer":"A"},"extra":1}"""
        shouldThrow<EditorialValidationException> {
            RecordCommand.Create.fromWire(unknownTop.toByteArray(Charsets.UTF_8), "k-unk", resolve, 4096L)
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        val invalidUtf8 =
            byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '"'.code.toByte(), '}'.code.toByte())
        shouldThrow<EditorialValidationException> {
            RecordCommand.Create.fromWire(invalidUtf8, "k-utf8", resolve, 4096L)
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        val trailing = "$wireJson {}".toByteArray(Charsets.UTF_8)
        shouldThrow<EditorialValidationException> {
            RecordCommand.Create.fromWire(trailing, "k-trail", resolve, 4096L)
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD

        val pgSpaced = """{"answer": "A : , B", "question": "Q"}"""
        val compact = """{"answer":"A : , B","question":"Q"}"""
        EditorialValidation.rawJsonBytes(pgSpaced) shouldBe compact.toByteArray(Charsets.UTF_8).size.toLong()
        EditorialValidation.detailLinkOrNull("a".repeat(63), "/faq", setOf("/faq/${"a".repeat(63)}")).shouldBeNull()
        EditorialValidation.detailLinkOrNull("other", "/faq", setOf("/faq/${"a".repeat(63)}")) shouldBe "/faq/other"
    }

    private fun nestedValueEnvelope(totalDepth: Int): String {
        val innerDepth = totalDepth - 2 // 1 root + 1 values map
        val open = "{\"a\":".repeat(innerDepth)
        val close = "}".repeat(innerDepth)
        return """{"slug":"ok","shape_version":"FaqEntry@1","values":{"question":${open}1$close,"answer":"A"}}"""
    }

    @Test
    fun `programmatic create and replace stop before copying container 65`() {
        val pin = faqShape().pin
        val id = UUID.randomUUID()
        val atLimit = mapOf("question" to buildNestedMap(62))
        RecordCommand.Create("ok", pin, atLimit, "fit")
        RecordCommand.Replace(id, 1L, "ok", pin, atLimit)
        for (depth in listOf(63, 98, 99, 5000)) {
            val values = mapOf("question" to buildNestedMap(depth))
            shouldThrow<EditorialValidationException> {
                RecordCommand.Create("ok", pin, values, "deep")
            }.issues.single().message shouldBe "too_deep"
            shouldThrow<EditorialValidationException> {
                RecordCommand.Replace(id, 1L, "ok", pin, values)
            }.issues.single().message shouldBe "too_deep"
        }
    }

    private fun buildNestedMap(extraDepth: Int): Map<String, Any?> {
        var cur: Any = 1
        repeat(extraDepth) { cur = mapOf("a" to cur) }
        @Suppress("UNCHECKED_CAST")
        return cur as Map<String, Any?>
    }

    @Test
    fun `bounded byte reader and strict json decoder refuse oversize, duplicate keys and non-objects`() {
        val payload = """{"slug":"ok","values":{"question":"Q"}}""".toByteArray(Charsets.UTF_8)
        EditorialValidation.readBoundedBytes(ByteArrayInputStream(payload), payload.size.toLong()).contentEquals(payload) shouldBe true

        val over =
            shouldThrow<DatapipelinesException> {
                EditorialValidation.readBoundedBytes(ByteArrayInputStream(payload), payload.size.toLong() - 1)
            }
        over.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        val overDecode =
            shouldThrow<DatapipelinesException> {
                EditorialValidation.decodeStrictJsonObject(payload, payload.size.toLong() - 1)
            }
        overDecode.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        EditorialValidation.decodeStrictJsonObject(payload, 1024L)["slug"] shouldBe "ok"

        val dup = """{"a":1,"a":2}""".toByteArray(Charsets.UTF_8)
        shouldThrow<EditorialValidationException> {
            EditorialValidation.decodeStrictJsonObject(dup, 1024L)
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD

        val arrayRoot = """[1,2]""".toByteArray(Charsets.UTF_8)
        shouldThrow<EditorialValidationException> {
            EditorialValidation.decodeStrictJsonObject(arrayRoot, 1024L)
        }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
    }

    @Test
    fun `editor submission validates closed fields, canonicalizes absent nullable and produces deterministic create digest`() {
        val shape = faqShape()
        val withOmitted =
            EditorialValidation.validateEditorSubmission(
                "office-hours",
                mapOf("answer" to "Mondays", "question" to "Hours?"),
                shape,
                presentation,
            )
        val withExplicitNull =
            EditorialValidation.validateEditorSubmission(
                "office-hours",
                mapOf("question" to "Hours?", "answer" to "Mondays", "editor_note" to null),
                shape,
                presentation,
            )
        withOmitted["editor_note"] shouldBe null
        EditorialValidation.canonicalCreateDigest("office-hours", shape, withOmitted) shouldBe
            EditorialValidation.canonicalCreateDigest("office-hours", shape, withExplicitNull)
        EditorialValidation.canonicalCreateDigest("other-slug", shape, withOmitted) shouldNotBe
            EditorialValidation.canonicalCreateDigest("office-hours", shape, withOmitted)

        val unknownErr =
            shouldThrow<EditorialValidationException> {
                EditorialValidation.validateEditorSubmission(
                    "BadSlug",
                    mapOf("question" to "Q", "unknown_field" to "x"),
                    shape,
                    presentation,
                )
            }
        unknownErr.issues.map { it.path }.toSet() shouldBe setOf("slug", "/values/unknown_field", "/values/answer")
    }

    @Test
    fun `managed numeric values enforce 1024 digit bound and row currency independently of domestic currency`() {
        val shape = moneyShape(displayScale = 2)
        val valid1024 = "1" + "0".repeat(1021) + ".00"
        val valid =
            EditorialValidation.validateEditorSubmission(
                "big-price",
                mapOf("title" to "Item", "currency" to "USD", "amount" to valid1024, "count" to "42", "active" to true, "tag" to "faq"),
                shape,
                presentation,
            )
        valid["amount"] shouldBe PagesValue.Text(valid1024)

        val tooManyDigits = "1" + "0".repeat(1022) + ".00"
        val digitErr =
            shouldThrow<EditorialValidationException> {
                EditorialValidation.validateEditorSubmission(
                    "too-big",
                    mapOf("title" to "Item", "currency" to "USD", "amount" to tooManyDigits, "active" to true),
                    shape,
                    presentation,
                )
            }
        digitErr.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
        digitErr.issues.single().path shouldBe "/values/amount"

        val badCurrency =
            shouldThrow<EditorialValidationException> {
                EditorialValidation.validateEditorSubmission(
                    "bad-ccy",
                    mapOf("title" to "Item", "currency" to "ZZZ", "amount" to "10.00", "active" to true),
                    shape,
                    presentation,
                )
            }
        badCurrency.issues.single().path shouldBe "/values/amount"
    }

    @Test
    fun `shape compatibility accepts label edits and optional nullable additions and rejects breaking changes`() {
        val v1 = faqShape(version = 1)
        val v2Compat = faqShape(version = 2, extraOptional = true, questionLabel = "FAQ Question")
        val reader = ExposedReaderRequirement(UUID.randomUUID(), v1, listOf("question", "answer"))
        val revValues =
            EditorialValidation.validateEditorSubmission("q-1", mapOf("question" to "Q1", "answer" to "A1"), v1, presentation)
        val payloadJson = EditorialValidation.encodeCanonicalPayload(v1.editorIds, revValues)
        val liveRev = LiveRecordRevision(UUID.randomUUID(), 1L, true, v1.pin.shapeId, 1, "q-1", payloadJson)

        EditorialValidation.isMappingSwitchCompatible(v1, v2Compat, listOf(liveRev to v1), listOf(reader), presentation) shouldBe true
        EditorialValidation.isPublishCompatible(revValues, v1, v2Compat, listOf(reader), presentation) shouldBe true

        verifyPublicWideningAndDisplayDrift(v1, liveRev, reader)

        val incompatibleJson =
            """{"name":"FaqEntry","fields":[""" +
                """{"id":"question","label":"Question","type":"INTEGER","nullable":false},""" +
                """{"id":"answer","label":"Answer","type":"STRING","nullable":false}],""" +
                """"projections":{"public":["question","answer"],"editor":["question","answer"]}}"""
        val v3Broken =
            EditorialValidation.decodeShape(
                RecordShapePin(shapeId, 3, "FaqEntry", "c".repeat(64)),
                incompatibleJson.toByteArray(Charsets.UTF_8),
                presentation,
            )
        EditorialValidation.isMappingSwitchCompatible(v3Broken, listOf(liveRev to v1), listOf(reader), presentation) shouldBe false
        EditorialValidation.isPublishCompatible(revValues, v1, v3Broken, listOf(reader), presentation) shouldBe false
    }

    private fun verifyPublicWideningAndDisplayDrift(
        v1: EditorialShape,
        liveRev: LiveRecordRevision,
        reader: ExposedReaderRequirement,
    ) {
        val promotedJson =
            """{"name":"FaqEntry","fields":[""" +
                """{"id":"question","label":"Question","type":"STRING","nullable":false},""" +
                """{"id":"answer","label":"Answer","type":"STRING","nullable":false},""" +
                """{"id":"editor_note","label":"Editor Note","type":"STRING","nullable":true}],""" +
                """"projections":{"public":["question","answer","editor_note"],"editor":["question","answer","editor_note"]}}"""
        val v2Promoted =
            EditorialValidation.decodeShape(
                RecordShapePin(shapeId, 2, "FaqEntry", "d".repeat(64)),
                promotedJson.toByteArray(),
                presentation,
            )
        EditorialValidation.isMappingSwitchCompatible(
            v1,
            v2Promoted,
            listOf(liveRev to v1),
            listOf(reader),
            presentation,
            approvedAddedPublicFields = emptySet(),
        ) shouldBe false
        EditorialValidation.isMappingSwitchCompatible(
            v1,
            v2Promoted,
            listOf(liveRev to v1),
            listOf(reader),
            presentation,
            approvedAddedPublicFields = setOf("editor_note"),
        ) shouldBe true

        val m1 = moneyShape(displayScale = 2)
        val m2 = moneyShape(displayScale = 4)
        EditorialValidation.isMappingSwitchCompatible(m1, m2, emptyList(), emptyList(), presentation) shouldBe false
        EditorialValidation.isWorkingPreviewCompatible(v1, v2Promoted, listOf("question", "editor_note"), v1) shouldBe false
        EditorialValidation.isWorkingPreviewCompatible(v1, v1, listOf("question", "answer"), v1) shouldBe true
    }

    @Test
    fun `projection and binding descriptor checks reject non-public fields and fill missing optional fields with null`() {
        val v2 = faqShape(version = 2, extraOptional = true)
        EditorialValidation.validateBindingDescriptors(v2, listOf("question", "answer"), presentation)
        shouldThrow<DatapipelinesException> {
            EditorialValidation.validateBindingDescriptors(v2, listOf("editor_note"), presentation)
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        val projected =
            EditorialValidation.projectAndValidateRow(
                mapOf("question" to "Q", "answer" to "A", "editor_note" to "SECRET"),
                v2,
                listOf("question", "answer"),
                presentation,
            )
        projected.keys shouldBe setOf("question", "answer")
        EditorialValidation.canonicalRowBytes(projected) shouldNotBe 0L

        val grant =
            PublicRecordGrant(
                grantId = UUID.randomUUID(),
                bindingId = UUID.randomUUID(),
                siteId = UUID.randomUUID(),
                recordType = "faq",
                shape = v2,
                fields = listOf("question", "answer"),
                predicate = PublicRecordGrant.PUBLISHED_PREDICATE,
                audience = PublicRecordGrant.PUBLIC_AUDIENCE,
                enabled = true,
            )
        grant.matches(grant.bindingId, grant.siteId, "faq", v2.pin.shapeId, 2, listOf("question")) shouldBe true
        grant.matches(grant.bindingId, grant.siteId, "faq", v2.pin.shapeId, 2, listOf("editor_note")) shouldBe false
    }

    @Test
    fun `bound pending continuity classification admits consistent interrupted states and rejects unreadable or diverged content`(
        @TempDir temp: Path,
    ) {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val scope = ContinuityScope(identity.installation, UUID.randomUUID())
        val binding = StoreParticipant(UUID.randomUUID(), 1L)
        Files.createFile(temp.resolve("writer.lock"))
        val witness = DirectoryWitness(temp, identity).also { it.provision(1L, "enrolled".toByteArray()) }
        val authority = WorkspaceAuthority(witness)
        val joined = authority.join(authority.observe(scope))
        val attachOp = UUID.randomUUID()
        val meta1 = MetadataMarker(scope, 1L, 1L, binding)
        val content1 = ContentMarker(scope, binding, 1L, 1L)
        authority.reserve(joined, attachOp, ParticipantMarkers(meta1, content1))
        val ready1 =
            authority.settle(
                authority.observe(scope),
                WorkspaceReceipt(attachOp, meta1, OperationOutcome.COMMITTED),
                ParticipantMarkers(meta1, content1),
            )

        val op2 = UUID.randomUUID()
        val meta2 = MetadataMarker(scope, 2L, 2L, binding)
        val content2 = ContentMarker(scope, binding, 2L, 2L)
        authority.reserve(ready1, op2, ParticipantMarkers(meta2, content2))
        val pending = authority.observe(scope)
        val cancelledContent = ContentMarker(scope, binding, 2L, 1L)
        val snap = mapOf(scope.workspaceId to meta1)

        // Null content probe stays closed (CONTRASTED) for pre-P4/unreadable bound stores.
        classifyContinuity(pending, snap, observedContent = null) shouldBe ContinuityState.CONTRADICTED
        // Pre-commit, content-committed, and content-cancelled states before metadata commit are INTERRUPTED (starts = true).
        classifyContinuity(pending, snap, observedContent = content1) shouldBe ContinuityState.INTERRUPTED
        classifyContinuity(pending, snap, observedContent = content2) shouldBe ContinuityState.INTERRUPTED
        classifyContinuity(pending, snap, observedContent = cancelledContent) shouldBe ContinuityState.INTERRUPTED
        // Wrong sequence or epoch on content is CONTRADICTED.
        classifyContinuity(pending, snap, observedContent = ContentMarker(scope, binding, 9L, 9L)) shouldBe ContinuityState.CONTRADICTED

        val cancelledReceipt =
            ReceiptRow(
                op2,
                2L,
                "CANCELLED",
                null,
                "1",
                scope.installationId.toString(),
                "1",
                binding.bindingId.toString(),
                "1",
            )
        val metaCancelled = MetadataMarker(scope, 2L, 1L, binding)
        classifyContinuity(pending, mapOf(scope.workspaceId to metaCancelled), listOf(cancelledReceipt), cancelledContent) shouldBe
            ContinuityState.INTERRUPTED
        classifyContinuity(pending, mapOf(scope.workspaceId to metaCancelled), listOf(cancelledReceipt), content2) shouldBe
            ContinuityState.CONTRADICTED
    }

    @Test
    fun `scoped actor and editorial models enforce basic invariants`() {
        val actor =
            ScopedActor(
                workspaceId = UUID.randomUUID(),
                siteId = UUID.randomUUID(),
                recordType = "faq",
                stableActor = "user-1",
                channelActorRevision = EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION,
                capabilities = setOf(EditorialCapability.READ, EditorialCapability.EDIT),
                interactiveHuman = true,
            )
        actor.holds(EditorialCapability.READ) shouldBe true
        actor.holds(EditorialCapability.PUBLISH) shouldBe false
        val create =
            RecordCommand.Create(
                slug = "q1",
                shapeVersion = faqShape().pin,
                values = mapOf("question" to "Q", "answer" to "A"),
                idempotencyKey = "k1",
            )
        create.values["question"] shouldBe "Q"
        val replace =
            RecordCommand.Replace(
                recordId = UUID.randomUUID(),
                expectedRevision = 1L,
                slug = "q1",
                shapeVersion = faqShape().pin,
                values = mapOf("question" to "Q", "answer" to "A"),
            )
        replace.values["answer"] shouldBe "A"
        val query = RecordBindingQuery(actor.siteId, "faq", faqShape(), listOf("question"), many = true, required = true, pageSize = 10)
        query.fields shouldHaveSize 1
    }
}
