package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.WirePin
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * Pure structural validation for envelope v1 promotion steps (#1291 A1): verifies operation/step metadata,
 * non-empty entries, valid identities, positive ascending versions per identity, strict pin structure, and
 * grouping/tie rules against the registered [PromotableFamilyDescriptor], without touching any stored row.
 */
object PromotionStepShape {
    /** One validated envelope v1 entry ready for codec decoding and verification. */
    data class Entry(
        val index: Int,
        val key: LogicalObjectKey,
        val id: String,
        val version: Int,
        val bodyHash: String,
        val wirePins: List<WirePin>,
        val body: ObjectNode,
    )

    /** One validated envelope v1 step: family, operation/step ids, and ordered entries. */
    data class Step(
        val family: FamilyKey,
        val operationId: String,
        val stepId: Int,
        val formatVersion: Int,
        val entries: List<Entry>,
    ) {
        /** Distinct logical identities in first-appearance order. */
        val identities: List<LogicalObjectKey> get() = entries.map { it.key }.distinct()

        /** Distinct single-string engine ids in first-appearance order. */
        val ids: List<String> get() = entries.map { it.id }.distinct()
    }

    const val REASON_RUN_ID_INVALID = "run_id_invalid"
    const val REASON_OPERATION_ID_INVALID = "operation_id_invalid"
    const val REASON_STEP_ID_INVALID = "step_id_invalid"
    const val REASON_DIGEST_INVALID = "digest_invalid"
    const val REASON_PAYLOAD_SHA_MISMATCH = "payload_sha256_mismatch"
    const val REASON_NO_ENTRY = "no_entry"
    const val REASON_IDENTITY_MISSING = "identity_missing"
    const val REASON_VERSION_MISSING = "version_missing"
    const val REASON_PINS_MISSING = "pins_missing"
    const val REASON_PINS_INVALID = "pins_invalid"
    const val REASON_OBJECTS_NOT_TIED = "objects_not_tied"
    const val REASON_VERSIONS_NOT_ASCENDING = "versions_not_ascending"
    const val REASON_PINS_MISMATCH = "pins_mismatch"
    const val REASON_ENTRY_INVALID = "entry_invalid"

    /** Validates an envelope v1 [PromotionWire.PushStep] against [descriptor]. */
    fun check(
        push: PromotionWire.PushStep,
        descriptor: PromotableFamilyDescriptor,
    ): Step {
        val family = descriptor.key
        val arm = family.wire
        if (push.entries.isEmpty()) throw malformed(REASON_NO_ENTRY, "family" to arm)
        val entries = push.entries.mapIndexed { idx, raw -> entryOf(family, idx, raw) }
        checkGrouping(family, descriptor.groupingPolicy, entries)
        checkAscending(arm, entries)
        return Step(
            family = family,
            operationId = push.operationId,
            stepId = push.stepId,
            formatVersion = push.formatVersion,
            entries = entries,
        )
    }

    /** Validates an in-process [GenericPromotionStep] against [descriptor]. */
    fun checkGeneric(
        step: GenericPromotionStep,
        descriptor: PromotableFamilyDescriptor,
    ): List<String> {
        val arm = descriptor.key.wire
        val ids = step.entries.map { it.legacyId }.distinct()
        val failure =
            when {
                !canonicalUuid(step.runId) -> malformed(REASON_RUN_ID_INVALID)
                step.entries.isEmpty() -> malformed(REASON_NO_ENTRY)
                else -> firstGenericEntryFailure(step, arm) ?: checkGenericOrdering(step, descriptor, arm, ids)
            }
        if (failure != null) throw failure
        return ids
    }

    private fun checkGenericOrdering(
        step: GenericPromotionStep,
        descriptor: PromotableFamilyDescriptor,
        arm: String,
        ids: List<String>,
    ): ApiException? {
        val tied =
            descriptor.groupingPolicy != GroupingPolicy.SINGLE_OBJECT &&
                tied(step.family, step.entries.map { it.legacyId to it.version }.toSet(), step.entries.map { it.legacyId to it.pins })
        if (ids.size > 1 && !tied) return malformed(REASON_OBJECTS_NOT_TIED, "family" to arm)
        val ascending =
            step.entries
                .groupBy { it.legacyId }
                .values
                .all { it.zipWithNext().all { (a, b) -> a.version < b.version } }
        return if (!ascending) malformed(REASON_VERSIONS_NOT_ASCENDING, "family" to arm) else null
    }

    private fun firstGenericEntryFailure(
        step: GenericPromotionStep,
        arm: String,
    ): ApiException? {
        step.entries.forEachIndexed { index, entry ->
            if (entry.version < 1) return malformed(REASON_VERSION_MISSING, "family" to arm, "path" to "entries[$index].version")
            val distinct = entry.pins.distinctBy { Triple(it.family, it.key, it.version) }.size
            if (distinct != entry.pins.size) return malformed(REASON_PINS_INVALID, "family" to arm, "path" to "entries[$index].pins")
            if (entry.formatVersion != step.formatVersion) {
                return malformed(REASON_ENTRY_INVALID, "family" to arm, "path" to "entries[$index].format_version")
            }
        }
        return null
    }

    /** True when [text] is the canonical text of a UUID (`UUID.fromString(x).toString() == x`). Never throws. */
    fun canonicalUuid(text: String?): Boolean = text != null && runCatching { UUID.fromString(text).toString() == text }.getOrDefault(false)

    /** `pipeline.promotion.sender_outdated`: older sender not speaking envelope v1. */
    fun senderOutdated(): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED,
            "This push comes from an older sender that does not speak envelope v1 promotion. Upgrade the sending " +
                "server to this version, then press Promote again. Nothing was saved.",
        )

    /** `pipeline.promotion.step_malformed` with [reason] and optional structured [members]. */
    fun malformed(
        reason: String,
        vararg members: Pair<String, Any?>,
        cause: Throwable? = null,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED,
            "The push is not one step the receiver can read (${reason.replace('_', ' ')}). Nothing was saved.",
            linkedMapOf<String, Any?>("reason" to reason).apply { members.forEach { (k, v) -> put(k, v) } },
            cause,
        )

    private fun entryOf(
        family: FamilyKey,
        index: Int,
        raw: PromotionWire.StepEntry,
    ): Entry {
        val arm = family.wire
        val path = "entries[$index]"
        val failure =
            when {
                raw.identity.isEmpty() || raw.identity.any { it.isEmpty() } ||
                    (family == FamilyKey.API_ENDPOINT && raw.identity.size != 2) -> {
                    malformed(REASON_IDENTITY_MISSING, "family" to arm, "path" to "$path.identity")
                }

                raw.version < 1 -> {
                    malformed(REASON_VERSION_MISSING, "family" to arm, "path" to "$path.version")
                }

                !PromotionWireParser.isSha256Hex(raw.bodyHash) -> {
                    malformed(REASON_ENTRY_INVALID, "family" to arm, "path" to "$path.body_hash")
                }

                !raw.payload.isObject -> {
                    malformed(REASON_ENTRY_INVALID, "family" to arm, "path" to "$path.payload")
                }

                else -> {
                    null
                }
            }
        if (failure != null) throw failure
        val key = LogicalObjectKey(raw.identity)
        val pins = parsePins(arm, "$path.pins", raw.pins)
        return Entry(
            index = index,
            key = key,
            id = PromotionIdentities.legacyIdOf(family, key),
            version = raw.version,
            bodyHash = raw.bodyHash,
            wirePins = pins,
            body = raw.payload as ObjectNode,
        )
    }

    private fun parsePins(
        arm: String,
        path: String,
        rawPins: List<PromotionWire.StepPin>,
    ): List<WirePin> {
        val seen = HashSet<Triple<FamilyKey, LogicalObjectKey, Int>>()
        return rawPins.mapIndexed { idx, pin ->
            val p = "$path[$idx]"
            val failure =
                when {
                    pin.family.isBlank() || runCatching { FamilyKey(pin.family) }.isFailure -> {
                        malformed(REASON_PINS_INVALID, "family" to arm, "path" to "$p.family")
                    }

                    pin.identity.isEmpty() || pin.identity.any { it.isEmpty() } -> {
                        malformed(REASON_PINS_INVALID, "family" to arm, "path" to "$p.identity")
                    }

                    pin.version < 1 -> {
                        malformed(REASON_PINS_INVALID, "family" to arm, "path" to "$p.version")
                    }

                    !PromotionWireParser.isSha256Hex(pin.bodyHash) -> {
                        malformed(REASON_PINS_INVALID, "family" to arm, "path" to "$p.body_hash")
                    }

                    else -> {
                        null
                    }
                }
            if (failure != null) throw failure
            val pinFamily = FamilyKey(pin.family)
            val pinKey = LogicalObjectKey(pin.identity)
            if (!seen.add(Triple(pinFamily, pinKey, pin.version))) {
                throw malformed(REASON_PINS_INVALID, "family" to arm, "path" to p)
            }
            WirePin(pinFamily, pinKey, pin.version, pin.bodyHash)
        }
    }

    private fun checkGrouping(
        family: FamilyKey,
        policy: GroupingPolicy,
        entries: List<Entry>,
    ) {
        val keys = entries.map { it.key }.distinct()
        if (keys.size <= 1) return
        if (policy != GroupingPolicy.SAME_FAMILY_TIED) {
            throw malformed(REASON_OBJECTS_NOT_TIED, "family" to family.wire)
        }
        val carried = entries.map { it.key to it.version }.toSet()
        val rows = entries.map { it.key to it.wirePins }
        if (!tiedKeys(family, carried, rows)) {
            throw malformed(REASON_OBJECTS_NOT_TIED, "family" to family.wire)
        }
    }

    /** Strong-connectivity tie rule over [LogicalObjectKey] and [WirePin] rows. */
    fun tiedKeys(
        family: FamilyKey,
        carried: Set<Pair<LogicalObjectKey, Int>>,
        rows: List<Pair<LogicalObjectKey, List<WirePin>>>,
    ): Boolean {
        val keys = carried.map { it.first }.distinct()
        if (keys.size < 2) return true
        val edges = HashMap<LogicalObjectKey, MutableSet<LogicalObjectKey>>()
        rows.forEach { (from, pins) ->
            pins
                .filter { it.family == family && (it.identity to it.version) in carried && it.identity != from }
                .forEach { edges.getOrPut(from) { HashSet() } += it.identity }
        }
        return keys.all { start -> reachGeneric(start, edges).containsAll(keys) }
    }

    /** Strong-connectivity tie rule over legacy single-string ids and [PlannedPin] rows. */
    fun tied(
        family: FamilyKey,
        carried: Set<Pair<String, Int>>,
        rows: List<Pair<String, List<PlannedPin>>>,
    ): Boolean {
        val ids = carried.map { it.first }.distinct()
        if (ids.size < 2) return true
        val edges = HashMap<String, MutableSet<String>>()
        rows.forEach { (from, pins) ->
            pins
                .filter { it.family == family && (it.id to it.version) in carried && it.id != from }
                .forEach { edges.getOrPut(from) { HashSet() } += it.id }
        }
        return ids.all { start -> reachGeneric(start, edges).containsAll(ids) }
    }

    private fun <K> reachGeneric(
        start: K,
        edges: Map<K, Set<K>>,
    ): Set<K> {
        val seen = linkedSetOf(start)
        val queue = ArrayDeque(listOf(start))
        while (queue.isNotEmpty()) {
            edges[queue.removeFirst()].orEmpty().forEach { if (seen.add(it)) queue.addLast(it) }
        }
        return seen
    }

    private fun checkAscending(
        arm: String,
        entries: List<Entry>,
    ) {
        val last = HashMap<LogicalObjectKey, Int>()
        entries.forEach { entry ->
            val before = last[entry.key]
            if (before != null && entry.version <= before) {
                throw malformed(REASON_VERSIONS_NOT_ASCENDING, "family" to arm)
            }
            last[entry.key] = entry.version
        }
    }
}
