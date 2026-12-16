package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ApiRoute
import co.datapipelines.dependencies.Diagnostic
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.Node
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.Selector
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.release.ReleaseRefusal

/**
 * One finding of R4.4 (#523 §A, "R4.4's one refusal"): its rank, category and code, the object it is about — `id` for an
 * object the source resolved, `key` for a node it could not — the number, its own details, and what orders and
 * de-duplicates it. [toWire] writes the members in §A's order, an absent member omitted, never `null`.
 */
internal data class PromotionOffender(
    val rank: Int,
    val category: String,
    val code: String,
    val message: String,
    val family: FamilyKey,
    val id: String?,
    val key: String?,
    val name: String,
    val version: Int?,
    val details: Map<String, Any?>,
    /** Rank 7's datasource name, rank 10's pinned object key: the comparator's last member (§A). */
    val last: PromotionObjectKey? = null,
    /** The planned release that reached the finding; the survivor of a de-duplication is the smallest (§A). */
    val reach: Reach? = null,
    /** An API offender's typed route, the one its object key orders by; null for the five families. */
    val route: ApiRoute? = null,
) {
    /** What two findings must share to be ONE offender (§A): rank 7 the name alone; rank 10 pinning release and pinned object. */
    private val identity: List<Any?>
        get() =
            when (rank) {
                RANK_DATASOURCE -> listOf(rank, last?.name)
                RANK_PIN_NAME -> listOf(rank, family, id, version, last)
                else -> listOf(rank, category, family, id ?: key, version)
            }

    private val objectKey: PromotionObjectKey
        get() =
            PromotionObjectKey(
                family = family,
                name = if (id != null) name else key ?: name,
                id = id ?: key ?: name,
                route = route ?: reach?.key?.takeIf { it.family == family && it.id == id }?.route,
                rank = reach?.key?.takeIf { it.family == family }?.rank ?: PromotionFamilies.rankOrDefault(family),
            )

    fun toWire(): Map<String, Any?> =
        buildMap {
            put("category", category)
            put("code", code)
            put("family", family.wire)
            if (id != null) put("id", id) else put("key", key)
            put("name", name)
            if (version != null) put("version", version)
            put("details", details)
        }

    companion object {
        const val RANK_NOT_RELEASED = 1
        const val RANK_MISSING = 2
        const val RANK_UNSUPPORTED = 3
        const val RANK_INCOMPLETE = 4
        const val RANK_CYCLE = 5
        const val RANK_UNORDERABLE = 6
        const val RANK_DATASOURCE = 7
        const val RANK_CONTENT = 8
        const val RANK_NAME_HELD = 9
        const val RANK_PIN_NAME = 10

        /**
         * The last key (§A), compared only between two offenders of ONE rank: rank 7's datasource name by its UTF-8
         * bytes (a datasource has no family rank), rank 10's pinned object by the object key.
         */
        private val LAST_ORDER: Comparator<PromotionObjectKey> =
            Comparator { a, b ->
                if (a.family == FamilyKey.DATASOURCE && b.family == FamilyKey.DATASOURCE) {
                    PromotionFamilies.BYTES.compare(a.name, b.name)
                } else {
                    PromotionObjectKey.ORDER.compare(a, b)
                }
            }

        /** ONE comparator, total in every rank (§A): rank, object key, version (none first), then the last key. */
        private val ORDER: Comparator<PromotionOffender> =
            compareBy<PromotionOffender> { it.rank }
                .thenComparing({ it.objectKey }, PromotionObjectKey.ORDER)
                .thenComparing({ it.version }, nullsFirst(naturalOrder()))
                .thenComparing({ it.last }, nullsFirst(LAST_ORDER))

        /**
         * De-duplicated BEFORE the cut, the survivor reached by the smallest planned release (the first of equals); then
         * ordered. #523 r10 (R11): each offender and each comparison is one unit on the press's [clock].
         */
        fun ordered(
            found: List<PromotionOffender>,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ): List<PromotionOffender> {
            val byReach = compareBy<PromotionOffender, Reach?>(nullsLast(naturalOrder())) { it.reach }
            val survivors = LinkedHashMap<List<Any?>, PromotionOffender>()
            found.forEach { offender ->
                clock.tick(PromotionPlanDeadline.Phase.OFFENDERS)
                survivors.merge(offender.identity, offender) { kept, next -> if (byReach.compare(kept, next) > 0) next else kept }
            }
            return clock.whole { survivors.values.sortedWith(clock.ticking(PromotionPlanDeadline.Phase.OFFENDERS, ORDER)) }
        }

        private fun rootOf(reach: Reach): Map<String, Any?> =
            linkedMapOf("family" to reach.key.family.wire, "id" to reach.key.id, "name" to reach.key.name, "version" to reach.version)

        private fun reachText(reach: Reach): String = "${reach.key.family.wire} '${reach.key.name}' version ${reach.version}"

        private fun notReleasedCode(
            reach: Reach,
            registry: PromotableFamilyRegistry? = null,
        ): String = PromotionFamilies.releaseCode(reach.key.family, ReleaseRefusal.DEPENDENCY_NOT_RELEASED, registry)

        /** Ranks 2 and 3: a node the source could not resolve — written with `key`, its spelled name, the exact number. */
        fun unresolved(
            category: String,
            node: Node,
            reach: Reach,
            registry: PromotableFamilyRegistry? = null,
        ): PromotionOffender {
            val key = node.requestedAddress.lookupKey
            val version = (node.requestedSelector as? Selector.ExactVersion)?.number
            val what =
                if (category ==
                    PromotionPlanWalk.CATEGORY_MISSING
                ) {
                    "does not resolve on this server"
                } else {
                    "is of a kind promotion cannot carry"
                }
            return PromotionOffender(
                rank = if (category == PromotionPlanWalk.CATEGORY_MISSING) RANK_MISSING else RANK_UNSUPPORTED,
                category = category,
                code = notReleasedCode(reach, registry),
                message = "${node.family.wire} '$key'${version?.let { " version $it" } ?: ""}, which ${reachText(reach)} uses, $what.",
                family = node.family,
                id = null,
                key = key,
                name = key,
                version = version,
                details =
                    linkedMapOf(
                        "root" to rootOf(reach),
                        "blocker" to
                            linkedMapOf(
                                "family" to node.family.wire,
                                "name" to key,
                                "version" to version,
                                "status" to "MISSING",
                                "reason" to category,
                            ),
                    ),
                reach = reach,
            )
        }

        /** Rank 1: a reached node whose lifecycle is DRAFT or DISCARDED. */
        fun notReleased(
            node: Node,
            id: String,
            reach: Reach,
            registry: PromotableFamilyRegistry? = null,
        ): PromotionOffender {
            val name = node.name ?: node.requestedAddress.lookupKey
            val version = node.versionInfo?.number
            val status = node.lifecycle?.wire
            return PromotionOffender(
                rank = RANK_NOT_RELEASED,
                category = PromotionPlanWalk.CATEGORY_NOT_RELEASED,
                code = notReleasedCode(reach, registry),
                message = "${node.family.wire} '$name' version $version, which ${reachText(reach)} uses, is not released.",
                family = node.family,
                id = id,
                key = null,
                name = name,
                version = version,
                details =
                    linkedMapOf(
                        "root" to rootOf(reach),
                        "blocker" to
                            linkedMapOf(
                                "family" to node.family.wire,
                                "name" to name,
                                "version" to version,
                                "status" to status,
                                "reason" to "not_released",
                            ),
                    ),
                reach = reach,
            )
        }

        /** Rank 4: the builder's own LIMIT — about the root of the walk that reported it. */
        fun incomplete(
            diagnostic: Diagnostic,
            root: Node,
            id: String,
            reach: Reach,
            registry: PromotableFamilyRegistry? = null,
        ) = PromotionOffender(
            rank = RANK_INCOMPLETE,
            category = "incomplete",
            code = PromotionFamilies.releaseCode(reach.key.family, ReleaseRefusal.DEPENDENCY_LIMIT, registry),
            message = "The dependencies of ${reachText(
                reach,
            )} exceed the configured ${diagnostic.limit?.wire} bound of ${diagnostic.maximum}.",
            family = root.family,
            id = id,
            key = null,
            name = reach.key.name,
            version = reach.version,
            details = linkedMapOf("limit" to diagnostic.limit?.wire, "maximum" to diagnostic.maximum),
            reach = reach,
        )

        /** Rank 5: the builder's CYCLE between exact versions — about the root of the walk that reported it. */
        @Suppress("LongParameterList") // diagnostic, node resolver, root, id, reach, clock and optional registry
        fun cycle(
            diagnostic: Diagnostic,
            nodeOf: (String) -> Node,
            root: Node,
            id: String,
            reach: Reach,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
            registry: PromotableFamilyRegistry? = null,
        ): PromotionOffender {
            val path =
                diagnostic.trail.map { nodeId ->
                    clock.tick(PromotionPlanDeadline.Phase.WALK)
                    val node = nodeOf(nodeId)
                    linkedMapOf(
                        "family" to node.family.wire,
                        "name" to (node.name ?: node.requestedAddress.lookupKey),
                        "version" to node.versionInfo?.number,
                    )
                }
            return PromotionOffender(
                rank = RANK_CYCLE,
                category = "cycle",
                code = PromotionFamilies.releaseCode(reach.key.family, ReleaseRefusal.DEPENDENCY_CYCLE, registry),
                message = "The dependencies of ${reachText(reach)} form a cycle between exact versions.",
                family = root.family,
                id = id,
                key = null,
                name = reach.key.name,
                version = reach.version,
                details = linkedMapOf("path" to path),
                reach = reach,
            )
        }

        /** Rank 6: R3's refusal, ONE offender whatever the number of sets and groups; its message counted on [clock]. */
        fun unorderable(
            found: PromotionOrder.Unorderable,
            clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        ) = PromotionOffender(
            rank = RANK_UNORDERABLE,
            category = "unorderable",
            code = PipelineErrorCodes.Versioning.PROMOTION_CANNOT_BE_ORDERED,
            message = PromotionMessages.cannotBeOrdered(found, clock),
            family = found.first.family,
            id = found.first.id,
            key = null,
            name = found.first.name,
            version = found.firstVersion,
            details = found.details,
        )

        /** Rank 7: one datasource name the target does not report, about the smallest planned release that uses it. */
        fun missingDatasource(
            name: String,
            reach: Reach,
        ) = PromotionOffender(
            rank = RANK_DATASOURCE,
            category = "missing_datasource",
            code = PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES,
            message = "${reachText(reach)} uses the datasource '$name', which the promotion target does not have. Register it there first.",
            family = reach.key.family,
            id = reach.key.id,
            key = null,
            name = reach.key.name,
            version = reach.version,
            details = linkedMapOf("name" to name),
            last = PromotionObjectKey(FamilyKey.DATASOURCE, name, name),
            reach = reach,
        )

        /**
         * Rank 8: the target stores T with other content than the source's release of that number. For an API: the
         * receiver's code, reason `version_taken` and sentence (R7.3, O11): the two ways on, never "delete".
         */
        fun contentDiffers(
            key: PromotionObjectKey,
            version: Int,
            registry: PromotableFamilyRegistry? = null,
        ) = if (key.family == FamilyKey.API_ENDPOINT) {
            PromotionOffender(
                rank = RANK_CONTENT,
                category = "content_differs",
                code = PromotionFamilies.conflictCode(key.family, registry),
                message = EndpointPromotion.versionTakenMessage(key.name, version),
                family = key.family,
                id = key.id,
                key = null,
                name = key.name,
                version = version,
                details = linkedMapOf("reason" to EndpointPromotion.REASON_VERSION_TAKEN, "version" to version),
                route = key.route,
            )
        } else {
            PromotionOffender(
                rank = RANK_CONTENT,
                category = "content_differs",
                code = PromotionFamilies.conflictCode(key.family, registry),
                message =
                    "The two servers hold different content at ${key.family.wire} '${key.name}' version $version; " +
                        "a release of it above that number cannot be promoted here.",
                family = key.family,
                id = key.id,
                key = null,
                name = key.name,
                version = version,
                details = linkedMapOf("version" to version),
            )
        }

        /** Rank 9: the name a step would put ON SHOW is held on the target by another identity. */
        fun nameHeld(
            key: PromotionObjectKey,
            version: Int,
            onShow: String,
            heldBy: String,
        ) = PromotionOffender(
            rank = RANK_NAME_HELD,
            category = "name_held",
            code = PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD,
            message = PromotionMessages.nameHeld(key.family, onShow, key.id, heldBy),
            family = key.family,
            id = key.id,
            key = null,
            name = key.name,
            version = version,
            details = linkedMapOf("family" to key.family.wire, "name" to onShow, "id" to key.id, "held_by_id" to heldBy),
        )

        private fun pinnedBy(reach: Reach): Map<String, Any?> =
            linkedMapOf("family" to reach.key.family.wire, "id" to reach.key.id, "name" to reach.key.name, "version" to reach.version)

        /** Rank 10, case `established` (R4a): the target knows the pinned pipeline by another name. */
        fun establishedName(
            reach: Reach,
            pin: PlannedPin,
            known: String,
        ) = PromotionOffender(
            rank = RANK_PIN_NAME,
            category = "pin_name_unknown",
            code = PipelineErrorCodes.Versioning.PROMOTION_PIN_NAME_UNKNOWN,
            message = PromotionMessages.established(reachText(reach), pin.key, known),
            family = reach.key.family,
            id = reach.key.id,
            key = null,
            name = reach.key.name,
            version = reach.version,
            details =
                linkedMapOf(
                    "case" to "established",
                    "pinned_by" to pinnedBy(reach),
                    "pinned" to linkedMapOf("family" to pin.family.wire, "id" to pin.id),
                    "pinned_name" to pin.key,
                    "known_name" to known,
                ),
            last = PromotionObjectKey(pin.family, pin.key, pin.id),
            reach = reach,
        )

        /** Rank 10, case `not_yet_named` (R4a): with this selection the target would name the pipeline otherwise. */
        fun notYetNamed(
            reach: Reach,
            pin: PlannedPin,
            travelsTo: Int,
            predicted: String,
            canTick: Boolean,
        ) = PromotionOffender(
            rank = RANK_PIN_NAME,
            category = "pin_name_unknown",
            code = PipelineErrorCodes.Versioning.PROMOTION_PIN_NAME_UNKNOWN,
            message = PromotionMessages.notYetNamed(reachText(reach), pin.key, travelsTo, predicted, canTick),
            family = reach.key.family,
            id = reach.key.id,
            key = null,
            name = reach.key.name,
            version = reach.version,
            details =
                linkedMapOf(
                    "case" to "not_yet_named",
                    "pinned_by" to pinnedBy(reach),
                    "pinned" to linkedMapOf("family" to pin.family.wire, "id" to pin.id),
                    "pinned_name" to pin.key,
                    "travels_to" to travelsTo,
                    "predicted_name" to predicted,
                    "can_tick" to canTick,
                ),
            last = PromotionObjectKey(pin.family, pin.key, pin.id),
            reach = reach,
        )
    }
}
