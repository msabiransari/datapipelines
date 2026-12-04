package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.application.lake.LakeTableReference
import co.datapipelines.application.lake.ScannedVersion
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.api.ApiException
import java.util.UUID

/**
 * #792 (promotion-tree-walk R4 point 5, A27) — the SENDER asks its target ONCE per press, after planning and before the
 * first push, which lake tables of the whole plan it can serve. One table it cannot serve refuses the press: nothing is
 * sent, and the refusal lists EVERY missing table. A target whose inventory does not say it can answer
 * (`lake_table_states` absent, `null` or `false`) is not asked: the receiver's own per-step check (#791) stays the
 * authority, as it does for everything the question lets through — the answer is a prediction, made against the target's
 * registry by the names THIS server's index holds.
 *
 * In this order: the inventory's member (no index read without it); the GATHER, in plan order — every planned release
 * of a pipeline or parameter-set step, in the order its step sends them, read from this server's lake reference index,
 * every row in the index's order, distinct by (datasource, written catalog, schema, table) compared exactly, the FIRST
 * row of a key kept whole as its reader; the questions, [PromotionWire.LakeTableStatesRequest.MAX_ROWS] keys per request,
 * one after the other and ALL of them before anything is decided (a failed request is thrown as the client raised it,
 * and no later request is made); then the decision over every answer — `absent` and `unresolved` are findings, grouped
 * by datasource, state and identity ([LakeTableIdentity.sameAs], never by a dotted string), each group named by the
 * reader of its earliest key; the offenders in plan order, never cut.
 *
 * A step of any other family — an API step's ids are route keys, never UUIDs — is not read and its ids are not parsed.
 * What travels is the workspace's name, datasource names and table names as written; the key rides in the client's
 * header. No table name is logged here.
 */
class PromotionLakeTablesQuestion(
    /** This server's index read of one released version, in document order. */
    private val references: (ScannedVersion) -> List<LakeTableReference>,
    /** One request to the target: the workspace name and at most `MAX_ROWS` rows; throws the client's refusal. */
    private val ask: (String, List<PromotionWire.LakeTableStatesRow>) -> PromotionWire.LakeTableStatesAnswer,
) {
    /** The production wiring: the index repository and the target client. */
    constructor(index: LakeReferenceIndexRepository, client: PromotionTargetClient) :
        this(index::references, client::lakeTableStates)

    /** Throws `pipeline.promotion.lake_table_unavailable` when the target cannot serve a table the [plan] reads. */
    fun refuseUnavailable(
        workspaceId: UUID,
        workspaceName: String,
        inventory: PromotionWire.Inventory,
        plan: PromotionPlan,
    ) {
        if (!inventory.canAnswerLakeTableStates()) return
        val readers = gather(workspaceId, plan)
        if (readers.isEmpty()) return
        val answers = HashMap<Key, PromotionWire.LakeTableStatesAnswerRow>()
        readers.keys.chunked(PromotionWire.LakeTableStatesRequest.MAX_ROWS).forEach { batch ->
            ask(workspaceName, batch.map { it.row() }).rows.forEach { answers[Key.of(it)] = it }
        }
        val offenders = decide(readers, answers)
        if (offenders.isEmpty()) return
        throw refusal(offenders)
    }

    /** Every planned release of the two scanned families, in plan order; per key the first row met, kept whole. */
    private fun gather(
        workspaceId: UUID,
        plan: PromotionPlan,
    ): LinkedHashMap<Key, Reader> {
        val readers = LinkedHashMap<Key, Reader>()
        plan.steps.forEachIndexed { stepIndex, step ->
            val family = SCANNED[step.family] ?: return@forEachIndexed
            step.releases.forEachIndexed { releaseIndex, release ->
                val owner =
                    checkNotNull(step.objects.firstOrNull { it.id == release.id }) {
                        "planned release ${release.id} v${release.version} has no object in its step"
                    }
                val version = ScannedVersion(workspaceId, family, UUID.fromString(release.id), release.version)
                references(version).forEach { reference ->
                    readers.putIfAbsent(Key.of(reference), Reader(stepIndex, step, releaseIndex, release, owner, reference))
                }
            }
        }
        return readers
    }

    /** The findings, one group each, ordered by their reader's place in the plan. */
    private fun decide(
        readers: Map<Key, Reader>,
        answers: Map<Key, PromotionWire.LakeTableStatesAnswerRow>,
    ): List<Map<String, Any?>> {
        val groups = ArrayList<Group>()
        val byIdentity = HashMap<List<Any?>, MutableList<Group>>()
        readers.forEach { (key, reader) ->
            val answer = checkNotNull(answers[key]) { "the client's answer rule admits no answer without an asked row" }
            if (answer.state !in FINDINGS) return@forEach
            val resolved = answer.resolved?.let { LakeTableIdentity(it.namespace, it.table) }
            if (resolved == null) {
                groups += Group(reader, answer)
                return@forEach
            }
            val bucket = byIdentity.getOrPut(listOf(key.datasource, answer.state, folded(resolved))) { ArrayList() }
            if (bucket.none { it.identity?.sameAs(resolved) == true }) {
                Group(reader, answer, resolved).also {
                    bucket += it
                    groups += it
                }
            }
        }
        return groups.sortedWith(compareBy({ it.reader.stepIndex }, { it.reader.releaseIndex }, { it.reader.reference.ordinal })).map {
            it.offender()
        }
    }

    private fun refusal(offenders: List<Map<String, Any?>>): ApiException {
        val names = offenders.map { (it["details"] as Map<*, *>)["table"] as String }
        val shown = names.take(MAX_NAMED_IN_MESSAGE).joinToString(", ") + if (names.size > MAX_NAMED_IN_MESSAGE) ", …" else ""
        return ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE,
            "The plan reads ${offenders.size} lake table name(s) the target cannot serve ($shown). " +
                "State absent: the table is not registered on the target; register it there. " +
                "State unresolved: the name is written without a namespace and the target's registry for that datasource " +
                "does not hold exactly one; register the table there if that registry is empty, otherwise release a version " +
                "that writes the namespace. Nothing was sent.",
            linkedMapOf("total" to offenders.size, "listed" to offenders.size, "offenders" to offenders),
        )
    }

    /** A gathered position's key: the datasource and the three written parts, compared exactly. */
    private data class Key(
        val datasource: String,
        val catalog: String?,
        val schema: String?,
        val table: String,
    ) {
        fun row() = PromotionWire.LakeTableStatesRow(datasource, PromotionWire.LakeWrittenName(catalog, schema, table))

        companion object {
            fun of(reference: LakeTableReference) =
                Key(reference.datasourceName, reference.writtenCatalog, reference.writtenSchema, reference.writtenTable)

            fun of(answer: PromotionWire.LakeTableStatesAnswerRow) =
                Key(answer.datasource, answer.written.catalog, answer.written.schema, answer.written.table)
        }
    }

    /** The first row of a key: its step, its release, the release's object, and the index row itself. */
    private data class Reader(
        val stepIndex: Int,
        val step: PlannedStep,
        val releaseIndex: Int,
        val release: PlannedRelease,
        val owner: PlannedObject,
        val reference: LakeTableReference,
    )

    /** One offender: its reader (the earliest key's), that key's answer, and the identity the group shares. */
    private class Group(
        val reader: Reader,
        val answer: PromotionWire.LakeTableStatesAnswerRow,
        val identity: LakeTableIdentity? = null,
    ) {
        fun offender(): Map<String, Any?> {
            val reference = reader.reference
            val table =
                answer.resolved?.let { (it.namespace + it.table).joinToString(".") }
                    ?: listOfNotNull(reference.writtenCatalog, reference.writtenSchema, reference.writtenTable).joinToString(".")
            val details =
                linkedMapOf<String, Any?>("datasource" to reference.datasourceName, "table" to table, "state" to answer.state)
            if (reference.nodeId != null) details["node_id"] = reference.nodeId else details["selector"] = reference.selector
            return linkedMapOf(
                "category" to CATEGORY,
                "code" to PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE,
                "family" to reader.step.family.wire,
                "id" to reader.owner.id,
                "name" to reader.owner.name,
                "version" to reader.release.version,
                "details" to details,
            )
        }
    }

    companion object {
        /** The offender's `category` (#523's member; this value is #792's). */
        const val CATEGORY = "lake_table_unavailable"

        /** The answer's state words that refuse the press; every other word is admitted (a later target may add one). */
        val FINDINGS = setOf("absent", "unresolved")

        private const val MAX_NAMED_IN_MESSAGE = 5

        /** The two families the index scans, by the plan's family key; no other step is read. */
        private val SCANNED = mapOf(FamilyKey.PIPELINE to ReleaseFamily.PIPELINE, FamilyKey.PARAMETER_SET to ReleaseFamily.PARAMETER_SET)

        /** A bucket key that two identities [LakeTableIdentity.sameAs] calls equal always share (char-wise case folding). */
        private fun folded(identity: LakeTableIdentity): List<String> = (identity.namespace + identity.table).map(::fold)

        private fun fold(text: String): String = text.map { Character.toLowerCase(Character.toUpperCase(it)) }.joinToString("")
    }
}
