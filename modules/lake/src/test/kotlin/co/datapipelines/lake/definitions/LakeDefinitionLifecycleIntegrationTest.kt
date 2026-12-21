package co.datapipelines.lake.definitions

import co.datapipelines.lake.LakeTestDb
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.ORDERS_V1
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.ORDERS_V2
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.ORDERS_V3
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.partition
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DuplicateKeyException
import java.time.Duration
import java.util.UUID

/**
 * The definition lifecycle (lake.md §2) against V54 on a real Postgres: the one-draft index at the database, the
 * `If-Match` hash, release / discard / purge-draft refusals, and the receiver posture. A release applies in the same
 * request, so these cases run the catalog and MinIO too.
 */
class LakeDefinitionLifecycleIntegrationTest {
    private val h = LakeDefinitionsHarness()

    @BeforeEach
    fun clean() {
        h.reset()
    }

    @Test
    fun `create opens draft v1 and the namespace and table rows - no apply state before a release`() {
        val draft = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.MCP)
        draft.version shouldBe 1
        draft.status shouldBe PipelineVersionStatus.DRAFT
        draft.bodyJson shouldBe LakeDefinitionBodies.toJson(LakeDefinitionBodies.parse(ORDERS_V1, null, null)).let(::jsonbText)
        val table = h.table(draft.tableId)
        (table.status to table.applyState) shouldBe (LakeTableStatus.ACTIVE to null)
        table.currentDefinitionVersion shouldBe null
        h.jdbc.queryForObject("SELECT created_via FROM lake_table_definition_versions", String::class.java) shouldBe "mcp"
        // #956: a new table's policy_json is empty (only pauses live there) and it takes the default profile.
        h.jdbc.queryForObject("SELECT policy_json::text FROM lake_tables_managed", String::class.java) shouldBe "{}"
        h.jdbc.queryForObject(
            "SELECT p.name FROM lake_tables_managed t JOIN lake_profiles p ON p.id = t.profile_id",
            String::class.java,
        ) shouldBe "production"
        h.service.findTable("sales", "orders")?.id shouldBe draft.tableId
    }

    @Test
    fun `the one-draft index refuses a second DRAFT at the database`() {
        val draft = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val refusal =
            shouldThrow<DuplicateKeyException> {
                h.jdbc.update(
                    "INSERT INTO lake_table_definition_versions (table_id, version, body_json, body_hash, created_by) " +
                        "VALUES (?, 2, '{\"fields\":[]}'::jsonb, 'x', ?)",
                    draft.tableId,
                    h.actor,
                )
            }
        refusal.message shouldContain "uq_lake_table_definition_versions_one_draft"
        h.definitions.insertDraft(draft.tableId, 2, ORDERS_V1, h.actor, WriteSurface.SESSION) shouldBe null
    }

    @Test
    fun `a stale hash is refused and the draft is unchanged - the current hash writes`() {
        val draft = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val stale =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(
                    draft.tableId,
                    ORDERS_V2,
                    "0".repeat(64),
                    h.actor,
                    WriteSurface.API_KEY,
                )
            }
        stale.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT
        h.definitions.findDraft(draft.tableId)?.bodyHash shouldBe draft.bodyHash
        val written = h.service.writeDraft(draft.tableId, ORDERS_V2, draft.bodyHash, h.actor, WriteSurface.API_KEY)
        (written.version to (written.bodyHash == draft.bodyHash)) shouldBe (1 to false)
        h.jdbc.queryForObject("SELECT updated_via FROM lake_table_definition_versions", String::class.java) shouldBe "api_key"
    }

    @Test
    fun `an invalid body never reaches a row`() {
        val refusal =
            shouldThrow<DatapipelinesException> {
                h.service.createDraft(
                    "sales",
                    "orders",
                    "{\"fields\":[]}",
                    h.actor,
                    WriteSurface.SESSION,
                )
            }
        refusal.code shouldBe PipelineErrorCodes.Lake.DEFINITION_INVALID_BODY
        val name =
            shouldThrow<DatapipelinesException> { h.service.createDraft("Sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION) }
        (name.code to name.details["path"]) shouldBe (PipelineErrorCodes.Lake.DEFINITION_INVALID_BODY to "namespace")
        h.jdbc.queryForObject("SELECT count(*) FROM lake_table_definition_versions", Int::class.java) shouldBe 0
        h.jdbc.queryForObject("SELECT count(*) FROM lake_tables_managed", Int::class.java) shouldBe 0
    }

    @Test
    fun `a second create of the same table is name_taken`() {
        h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val refusal =
            shouldThrow<DatapipelinesException> { h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION) }
        refusal.code shouldBe PipelineErrorCodes.Lake.DEFINITION_NAME_TAKEN
    }

    @Test
    fun `release of a non-draft is refused - and of an unknown version`() {
        val draft = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        h.service
            .release(draft.tableId, 1, h.actor, WriteSurface.SESSION)
            .apply
            .shouldBeInstanceOf<LakeApplyOutcome.Applied>()
        val again = shouldThrow<DatapipelinesException> { h.service.release(draft.tableId, 1, h.actor, WriteSurface.SESSION) }
        (again.code to again.details["status"]) shouldBe (PipelineErrorCodes.Lake.DEFINITION_NOT_DRAFT to "RELEASED")
        val unknown = shouldThrow<DatapipelinesException> { h.service.release(draft.tableId, 9, h.actor, WriteSurface.SESSION) }
        unknown.code shouldBe PipelineErrorCodes.Lake.DEFINITION_NOT_FOUND
        val stale = h.service.writeDraft(draft.tableId, ORDERS_V2, draft.bodyHash, h.actor, WriteSurface.SESSION)
        val wrongHash =
            shouldThrow<DatapipelinesException> {
                h.service.release(
                    draft.tableId,
                    stale.version,
                    h.actor,
                    WriteSurface.SESSION,
                    "f".repeat(64),
                )
            }
        wrongHash.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT
        h.audit.events.count { it.event == LakeAuditEvents.RELEASED } shouldBe 1
    }

    @Test
    fun `after a release a write opens the next draft from the released hash - copy on write`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        h.service.release(v1.tableId, 1, h.actor, WriteSurface.SESSION)
        val wrong =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(
                    v1.tableId,
                    ORDERS_V2,
                    "0".repeat(64),
                    h.actor,
                    WriteSurface.SESSION,
                )
            }
        wrong.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT
        val v2 = h.service.writeDraft(v1.tableId, ORDERS_V2, v1.bodyHash, h.actor, WriteSurface.SESSION)
        (v2.version to v2.status) shouldBe (2 to PipelineVersionStatus.DRAFT)
        val skipped = ORDERS_V2.replace("\"id\":5", "\"id\":7")
        val refusal =
            shouldThrow<DatapipelinesException> { h.service.writeDraft(v1.tableId, skipped, v2.bodyHash, h.actor, WriteSurface.SESSION) }
        (refusal.code to refusal.details["reason"]) shouldBe (PipelineErrorCodes.Lake.DEFINITION_INVALID_BODY to "id_sequence")
    }

    @Test
    fun `discard refuses the applied version, discards another and recomputes the current pointer`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        h.service.release(v1.tableId, 1, h.actor, WriteSurface.SESSION)
        val applied = shouldThrow<DatapipelinesException> { h.service.discard(v1.tableId, 1, h.actor, WriteSurface.SESSION) }
        applied.code shouldBe PipelineErrorCodes.Lake.DEFINITION_APPLIED_VERSION
        val v2 = h.service.writeDraft(v1.tableId, ORDERS_V2, v1.bodyHash, h.actor, WriteSurface.SESSION)
        h.landWithoutApply(v1.tableId, v2.version)
        h.table(v1.tableId).let { (it.currentDefinitionVersion to it.applyState) shouldBe (2 to LakeApplyState.PENDING) }
        h.service.discard(v1.tableId, 2, h.actor, WriteSurface.SESSION)
        h.table(v1.tableId).let { (it.currentDefinitionVersion to it.applyState) shouldBe (1 to LakeApplyState.APPLIED) }
        val notReleased = shouldThrow<DatapipelinesException> { h.service.discard(v1.tableId, 2, h.actor, WriteSurface.SESSION) }
        (notReleased.code to notReleased.details["status"]) shouldBe (PipelineErrorCodes.Lake.DEFINITION_NOT_RELEASED to "DISCARDED")
    }

    @Test
    fun `purge-draft of a never-released table removes the table and its empty namespace`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val stale = shouldThrow<DatapipelinesException> { h.service.purgeDraft(v1.tableId, h.actor, WriteSurface.SESSION, "0".repeat(64)) }
        stale.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT
        h.service.purgeDraft(v1.tableId, h.actor, WriteSurface.SESSION, v1.bodyHash)
        h.definitions.findTable(v1.tableId) shouldBe null
        h.jdbc.queryForObject("SELECT count(*) FROM lake_namespaces", Int::class.java) shouldBe 0
        val none = shouldThrow<DatapipelinesException> { h.service.purgeDraft(v1.tableId, h.actor, WriteSurface.SESSION) }
        none.code shouldBe PipelineErrorCodes.Lake.DEFINITION_NOT_FOUND
    }

    @Test
    fun `purge-draft of a released table keeps the table - and refuses when there is no draft`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        h.service.release(v1.tableId, 1, h.actor, WriteSurface.SESSION)
        val noDraft = shouldThrow<DatapipelinesException> { h.service.purgeDraft(v1.tableId, h.actor, WriteSurface.SESSION) }
        noDraft.code shouldBe PipelineErrorCodes.Lake.DEFINITION_NOT_DRAFT
        h.service.writeDraft(v1.tableId, ORDERS_V3, v1.bodyHash, h.actor, WriteSurface.SESSION).version shouldBe 2
        h.service.purgeDraft(v1.tableId, h.actor, WriteSurface.SESSION)
        h.table(v1.tableId).currentDefinitionVersion shouldBe 1
    }

    @Test
    fun `a receiver refuses every authoring write and changes nothing`() {
        val authoring = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val receiver = LakeDefinitionsHarness(authoringEnabled = false).service
        val id = authoring.tableId
        val writes: List<() -> Unit> =
            listOf(
                { receiver.createDraft("sales", "other", ORDERS_V1, h.actor, WriteSurface.SESSION) },
                { receiver.writeDraft(id, ORDERS_V2, authoring.bodyHash, h.actor, WriteSurface.SESSION) },
                { receiver.release(id, 1, h.actor, WriteSurface.SESSION) },
                { receiver.discard(id, 1, h.actor, WriteSurface.SESSION) },
                { receiver.purgeDraft(id, h.actor, WriteSurface.SESSION) },
            )
        writes.forEach { write ->
            val refusal = shouldThrow<DatapipelinesException> { write() }
            (refusal.code to refusal.details["capability"]) shouldBe
                (PipelineErrorCodes.Lake.DEFINITION_AUTHORING_DISABLED to "lake-definitions-authoring")
        }
        h.definitions.findDraft(id)?.bodyHash shouldBe authoring.bodyHash
        h.jdbc.queryForObject("SELECT count(*) FROM lake_tables_managed", Int::class.java) shouldBe 1
    }

    @Test
    fun `820 - applied 1 to 4 with rejected 1 to 6 refuses omitting 5 while retaining 5 and 6 succeeds`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val id = v1.tableId
        h.service.release(id, 1, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(1, committed = true)

        val v2Rejected =
            body(
                v1Fields(customerName = "client") + field(5, "channel") + field(6, "note"),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
            )
        val v2Draft = h.service.writeDraft(id, v2Rejected, v1.bodyHash, h.actor, WriteSurface.SESSION)
        h.service
            .release(id, v2Draft.version, h.actor, WriteSurface.SESSION)
            .apply.code shouldBe
            PipelineErrorCodes.Lake.DEFINITION_REVIEWED_CHANGE

        val v2Hash = requireNotNull(h.definitions.findVersion(id, 2)).bodyHash
        val omit5Keep6 =
            body(
                v1Fields() + field(6, "note"),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
            )
        val refusal =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(id, omit5Keep6, v2Hash, h.actor, WriteSurface.SESSION)
            }
        refusal.code shouldBe PipelineErrorCodes.Lake.DEFINITION_UNAPPLIED_RELEASE
        refusal.details shouldBe
            mapOf(
                "table_id" to id.toString(),
                "current_version" to 2,
                "applied_version" to 1,
                "apply_state" to "failed",
                "field" to "note",
                "expected_id" to 5,
                "given_id" to 6,
            )
        refusal.message shouldContain "Discard unapplied release v2"
        refusal.message shouldContain "applied version v1"
        refusal.message shouldNotContain "Or retry after"
        h.definitions.findDraft(id) shouldBe null

        val keep5And6 =
            body(
                v1Fields() + field(5, "channel") + field(6, "note"),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
            )
        val v3Draft = h.service.writeDraft(id, keep5And6, v2Hash, h.actor, WriteSurface.SESSION)
        h.service.release(id, v3Draft.version, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(3, committed = true)
    }

    @Test
    fun `820 - current release 1 to 4 with no applied version refuses 1 3 4 and admits 1 to 5`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val id = v1.tableId
        h.landWithoutApply(id, 1)
        val v1Hash = requireNotNull(h.definitions.findVersion(id, 1)).bodyHash

        val omitted2 =
            body(
                listOf(
                    field(1, "id", "BIGINTEGER", "required" to true, "doc" to "order id"),
                    field(3, "amount", "DECIMAL", "precision" to 12, "scale" to 2),
                    field(4, "ordered_at", "TIMESTAMP", "required" to true),
                ),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
            )
        val refusal =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(id, omitted2, v1Hash, h.actor, WriteSurface.SESSION)
            }
        refusal.code shouldBe PipelineErrorCodes.Lake.DEFINITION_UNAPPLIED_RELEASE
        refusal.details shouldBe
            mapOf(
                "table_id" to id.toString(),
                "current_version" to 1,
                "applied_version" to null,
                "apply_state" to "pending",
                "field" to "amount",
                "expected_id" to 2,
                "given_id" to 3,
            )
        refusal.message shouldContain "1..n in listed order"
        refusal.message shouldContain "Or retry after v1 applies successfully"
        refusal.message shouldNotContain "Discard"
        h.definitions.findDraft(id) shouldBe null

        val v2Draft = h.service.writeDraft(id, ORDERS_V2, v1Hash, h.actor, WriteSurface.SESSION)
        h.service.release(id, v2Draft.version, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(2, committed = true)
    }

    @Test
    fun `820 - stale hash precedes unapplied_release on both copy-on-write and overwrite, and null pointers keep id_sequence`() {
        val fresh = h.service.createDraft("sales", "never_released", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val badFirst = body(listOf(field(1, "id", "BIGINTEGER", "required" to true), field(3, "other")))
        val firstErr =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(fresh.tableId, badFirst, fresh.bodyHash, h.actor, WriteSurface.SESSION)
            }
        (firstErr.code to firstErr.details["reason"]) shouldBe (PipelineErrorCodes.Lake.DEFINITION_INVALID_BODY to "id_sequence")

        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val id = v1.tableId
        h.service.release(id, 1, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(1, committed = true)
        val v2Rejected =
            body(
                v1Fields(customerName = "client") + field(5, "channel"),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
            )
        val v2 = h.service.writeDraft(id, v2Rejected, v1.bodyHash, h.actor, WriteSurface.SESSION)
        h.service
            .release(id, v2.version, h.actor, WriteSurface.SESSION)
            .apply.code shouldBe
            PipelineErrorCodes.Lake.DEFINITION_REVIEWED_CHANGE
        val v2Hash = requireNotNull(h.definitions.findVersion(id, 2)).bodyHash

        val gapBody = body(v1Fields() + field(6, "replacement"), partition = listOf(partition(4, "day")), identifiers = listOf(1))
        // Copy-on-write stale hash gives version_conflict ahead of unapplied_release.
        shouldThrow<DatapipelinesException> {
            h.service.writeDraft(id, gapBody, "0".repeat(64), h.actor, WriteSurface.SESSION)
        }.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT

        // Open valid draft v3, then test overwrite with stale hash -> version_conflict, and actual hash -> unapplied_release.
        val v3Draft = h.service.writeDraft(id, ORDERS_V2, v2Hash, h.actor, WriteSurface.SESSION)
        shouldThrow<DatapipelinesException> {
            h.service.writeDraft(id, gapBody, v2Hash, h.actor, WriteSurface.SESSION)
        }.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT
        shouldThrow<DatapipelinesException> {
            h.service.writeDraft(id, gapBody, v3Draft.bodyHash, h.actor, WriteSurface.SESSION)
        }.code shouldBe PipelineErrorCodes.Lake.DEFINITION_UNAPPLIED_RELEASE
        h.definitions.findDraft(id)?.bodyHash shouldBe v3Draft.bodyHash
    }

    @Test
    fun `820 - in-flight applying refuses with retry advice and succeeds once apply moves the base`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val id = v1.tableId
        h.service.release(id, 1, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(1, committed = true)
        val v2 = h.service.writeDraft(id, ORDERS_V2, v1.bodyHash, h.actor, WriteSurface.SESSION)
        h.landWithoutApply(id, v2.version)
        val opId = UUID.randomUUID()
        h.applies.markApplying(id, 2, opId) shouldBe 1
        val v2Hash = requireNotNull(h.definitions.findVersion(id, 2)).bodyHash
        val gapBody = body(v1Fields() + field(6, "replacement"), partition = listOf(partition(4, "day")), identifiers = listOf(1))

        val refusal =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(id, gapBody, v2Hash, h.actor, WriteSurface.SESSION)
            }
        refusal.code shouldBe PipelineErrorCodes.Lake.DEFINITION_UNAPPLIED_RELEASE
        refusal.details["apply_state"] shouldBe "applying"
        refusal.message shouldContain "Or retry after v2 applies successfully"

        // Move the base by completing v2's apply; the same writeDraft now succeeds.
        h.applies.finishPending(id, opId) shouldBe 1
        h.applier.apply(id, 2, LakeTestDb.leases.catalogNowPlus(Duration.ofMinutes(1)), h.actor) shouldBe
            LakeApplyOutcome.Applied(2, committed = true)
        val admitted = h.service.writeDraft(id, gapBody, v2Hash, h.actor, WriteSurface.SESSION)
        admitted.version shouldBe 3
        LakeDefinitionBodies.read(admitted.bodyJson).field(6)?.name shouldBe "replacement"
    }

    @Test
    fun `820 - release rechecks unapplied field ids under lock without flipping draft or writing audit`() {
        val (id, v2Hash) = setupAppliedV1AndRejectedV2()
        val v3Draft = h.service.writeDraft(id, ORDERS_V2, v2Hash, h.actor, WriteSurface.SESSION)
        v3Draft.version shouldBe 3

        val incompatibleBody =
            body(v1Fields() + field(6, "replacement"), partition = listOf(partition(4, "day")), identifiers = listOf(1))
        h.overwriteUnvalidatedDraft(id, incompatibleBody)
        val stagedDraft = requireNotNull(h.definitions.findVersion(id, 3))
        val tableBefore = h.table(id)
        val revisionsBefore = h.revisions("sales", "orders")
        val releasedAuditBefore = h.audit.events.count { it.event == LakeAuditEvents.RELEASED }

        shouldThrow<DatapipelinesException> {
            h.service.release(id, 3, h.actor, WriteSurface.SESSION, expectedHash = "0".repeat(64))
        }.code shouldBe PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT

        val refusal =
            shouldThrow<DatapipelinesException> {
                h.service.release(id, 3, h.actor, WriteSurface.SESSION, expectedHash = stagedDraft.bodyHash)
            }
        refusal.code shouldBe PipelineErrorCodes.Lake.DEFINITION_UNAPPLIED_RELEASE
        refusal.details shouldBe
            mapOf(
                "table_id" to id.toString(),
                "current_version" to 2,
                "applied_version" to 1,
                "apply_state" to "failed",
                "field" to "replacement",
                "expected_id" to 5,
                "given_id" to 6,
            )
        val draftAfter = requireNotNull(h.definitions.findVersion(id, 3))
        (draftAfter.status to draftAfter.bodyHash) shouldBe (PipelineVersionStatus.DRAFT to stagedDraft.bodyHash)
        h.table(id).let {
            (it.currentDefinitionVersion to it.appliedVersionHere to it.applyState) shouldBe
                ((tableBefore.currentDefinitionVersion to tableBefore.appliedVersionHere) to tableBefore.applyState)
        }
        h.revisions("sales", "orders") shouldBe revisionsBefore
        h.audit.events.count { it.event == LakeAuditEvents.RELEASED } shouldBe releasedAuditBefore

        val badSortAndGap =
            body(
                v1Fields() + field(6, "replacement"),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
                sort = listOf(2),
            )
        h.overwriteUnvalidatedDraft(id, badSortAndGap)
        val sortErr = shouldThrow<DatapipelinesException> { h.service.release(id, 3, h.actor, WriteSurface.SESSION) }
        Triple(sortErr.code, sortErr.details["path"], sortErr.details["reason"]) shouldBe
            Triple(PipelineErrorCodes.Lake.DEFINITION_INVALID_BODY, "sort_field_ids", "locked")
    }

    private fun setupAppliedV1AndRejectedV2(): Pair<UUID, String> {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val id = v1.tableId
        h.service.release(id, 1, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(1, committed = true)
        val v2Rejected =
            body(
                v1Fields(customerName = "client") + field(5, "channel"),
                partition = listOf(partition(4, "day")),
                identifiers = listOf(1),
            )
        val v2 = h.service.writeDraft(id, v2Rejected, v1.bodyHash, h.actor, WriteSurface.SESSION)
        h.service
            .release(id, v2.version, h.actor, WriteSurface.SESSION)
            .apply.code shouldBe
            PipelineErrorCodes.Lake.DEFINITION_REVIEWED_CHANGE
        return id to requireNotNull(h.definitions.findVersion(id, 2)).bodyHash
    }

    @Test
    fun `820 - missing referenced pointer version throws definition not_found`() {
        val v1 = h.service.createDraft("sales", "orders", ORDERS_V1, h.actor, WriteSurface.SESSION)
        val id = v1.tableId
        h.service.release(id, 1, h.actor, WriteSurface.SESSION).apply shouldBe LakeApplyOutcome.Applied(1, committed = true)
        val v2Draft = h.service.writeDraft(id, ORDERS_V2, v1.bodyHash, h.actor, WriteSurface.SESSION)

        h.jdbc.update(
            "UPDATE lake_tables_managed SET apply_state = 'pending', applied_version_here = 99 WHERE id = ?",
            id,
        )
        val missingAppliedOnWrite =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(id, ORDERS_V2, v2Draft.bodyHash, h.actor, WriteSurface.SESSION)
            }
        (missingAppliedOnWrite.code to missingAppliedOnWrite.details["version"]) shouldBe
            (PipelineErrorCodes.Lake.DEFINITION_NOT_FOUND to 99)

        val missingAppliedOnRelease =
            shouldThrow<DatapipelinesException> {
                h.service.release(id, v2Draft.version, h.actor, WriteSurface.SESSION, expectedHash = v2Draft.bodyHash)
            }
        (missingAppliedOnRelease.code to missingAppliedOnRelease.details["version"]) shouldBe
            (PipelineErrorCodes.Lake.DEFINITION_NOT_FOUND to 99)

        h.jdbc.update(
            "UPDATE lake_tables_managed SET current_definition_version = 98, applied_version_here = 1 WHERE id = ?",
            id,
        )
        val missingCurrentOnWrite =
            shouldThrow<DatapipelinesException> {
                h.service.writeDraft(id, ORDERS_V2, v2Draft.bodyHash, h.actor, WriteSurface.SESSION)
            }
        (missingCurrentOnWrite.code to missingCurrentOnWrite.details["version"]) shouldBe
            (PipelineErrorCodes.Lake.DEFINITION_NOT_FOUND to 98)
    }

    private fun v1Fields(customerName: String = "customer") =
        listOf(
            field(1, "id", "BIGINTEGER", "required" to true, "doc" to "order id"),
            field(2, customerName, "STRING", "tags" to listOf("pii")),
            field(3, "amount", "DECIMAL", "precision" to 12, "scale" to 2),
            field(4, "ordered_at", "TIMESTAMP", "required" to true),
        )

    private fun jsonbText(canonical: String): String =
        requireNotNull(h.jdbc.queryForObject("SELECT CAST(? AS jsonb)::text", String::class.java, canonical))
}
