package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException

/**
 * The sender's refusals before the first push (promotion-tree-walk R4, #523 §A): each one ApiException in the route's
 * usual envelope. No message names a key, a token or a body; a name or an id an object carries is written as it is.
 */
object PromotionRefusals {
    /** The limits of R11 and, since #1291 R3-D4, of one step's bytes, as `details.limit` names them. */
    const val LIMIT_VERSIONS = "max_plan_versions"
    const val LIMIT_DEADLINE = "plan_deadline_seconds"
    const val LIMIT_BYTES = "max_request_bytes"

    /** The most offenders one refusal lists; `total` stays exact. */
    const val LISTED = 50

    /** R4.1 — authoring on at the target (today's code and words). */
    fun targetIsAuthoring(): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING,
            "The promotion target has authoring enabled and does not accept promoted content (versioning D7).",
            mapOf("authoring_enabled" to true),
        )

    /** R4.1 — the target reports fewer promotion steps or an unsupported envelope version. */
    fun stepsUnsupported(
        required: Int,
        reported: Int?,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
            PromotionMessages.UPGRADE,
            linkedMapOf("required" to required, "reported" to reported),
        )

    /** Target does not advertise [family], a common format version, or required capability. */
    fun familyUnsupported(
        family: String,
        detail: String = "The promotion target does not support family '$family' or its required format/capabilities.",
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED,
            detail,
            linkedMapOf("family" to family),
        )

    /**
     * R4.3 — a limit, ALONE: the limit and its configured value, the ways on, no offenders. [maximum] is null, and absent
     * from the details, where the bound is a rule of the canonical form and not a number.
     */
    fun planLimitExceeded(
        limit: String,
        maximum: Int?,
        cause: Throwable? = null,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED,
            PromotionMessages.planLimit(limit, maximum),
            linkedMapOf<String, Any>("limit" to limit).apply { if (maximum != null) put("maximum", maximum) },
            cause,
        )

    /**
     * R4.2 — every failing ticked name in ONE refusal, by family rank then the submitted name's bytes. #523 r10: the sort
     * counts each comparison on the press's [clock] (R11), so a long list is ended in progress by an expired deadline.
     * #523 r11: so does each listed row; the planner reads the clock again once the refusal is complete.
     */
    fun names(
        failures: List<NameOffender>,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
        registry: PromotableFamilyRegistry? = null,
    ): ApiException {
        val ordered =
            clock.whole {
                failures.sortedWith(
                    clock.ticking(
                        PromotionPlanDeadline.Phase.SELECTION,
                        compareBy<NameOffender> { PromotionFamilies.rank(it.family, registry) }
                            .thenComparing({ it.name }, PromotionFamilies.BYTES),
                    ),
                )
            }
        val first = ordered.first()
        return ApiException(
            first.code,
            first.message,
            linkedMapOf(
                "total" to ordered.size,
                "listed" to minOf(ordered.size, LISTED),
                "offenders" to
                    ordered.take(LISTED).map { failure ->
                        clock.tick(PromotionPlanDeadline.Phase.SELECTION)
                        buildMap {
                            put("category", failure.category)
                            put("code", failure.code)
                            put("family", failure.family.wire)
                            put("name", failure.name)
                            if (failure.targetVersion != null) put("target_version", failure.targetVersion)
                        }
                    },
            ),
        )
    }

    /**
     * R4.4 — everything planning found, in ONE refusal: the first offender's code and message, the envelope's three
     * members. #523 r11: each listed row is one unit of [Phase.OFFENDERS][PromotionPlanDeadline.Phase.OFFENDERS] on the
     * press's [clock]; the planner reads the clock again once the envelope is complete.
     */
    internal fun offenders(
        ordered: List<PromotionOffender>,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
    ): ApiException {
        val first = ordered.first()
        return ApiException(
            first.code,
            first.message,
            linkedMapOf(
                "total" to ordered.size,
                "listed" to minOf(ordered.size, LISTED),
                "offenders" to
                    ordered.take(LISTED).map {
                        clock.tick(PromotionPlanDeadline.Phase.OFFENDERS)
                        it.toWire()
                    },
            ),
        )
    }

    /** The plural family word of a step, as messages name it. */
    fun familyWord(family: FamilyKey): String = family.wire.replace('_', ' ')
}

/** The words of the sender's refusals and of the result (record R4.4, R4a, R6, R11, §6; #523 §A, §B). */
object PromotionMessages {
    const val UPGRADE =
        "The promotion target is an older version that does not accept promotion in steps. " +
            "Upgrade the target to this version, then press Promote again."

    /** R6's sentence for a step whose answer never arrived, word for word. */
    const val UNKNOWN = "unknown: the target may or may not have saved it; press Promote again"

    /** R11's extra line for an `unknown` step, naming §10's deferred item. */
    const val UNKNOWN_EXTRA =
        "if this step is unknown again and still listed, it takes longer than this server waits; " +
            "see the deferred item \"Splitting ONE step to fit the target's body cap or its 120 s\" (promotion-tree-walk §10)"

    /** The cap's own ceiling: `datapipelines.web.max-request-bytes` accepts at most 64 MiB (R11). */
    const val BODY_CAP_CEILING_BYTES: Long = 67_108_864L

    /** R4.3's message: the limit, then the three ways on. */
    fun planLimit(
        limit: String,
        maximum: Int?,
    ): String =
        when (limit) {
            PromotionRefusals.LIMIT_VERSIONS -> {
                planTooLarge("the plan holds more than $maximum releases (datapipelines.deployment.promotion.max-plan-versions)")
            }

            PromotionRefusals.LIMIT_DEADLINE -> {
                planTooLarge("planning took longer than $maximum seconds (datapipelines.deployment.promotion.plan-deadline-seconds)")
            }

            PromotionRefusals.LIMIT_BYTES -> {
                "Planning was not completed: one step is larger than $maximum bytes (datapipelines.web.max-request-bytes). " +
                    "Nothing was sent. Ways on: promote some of the objects it carries together first, where they do not need " +
                    "each other; or an operator raises the key on this server and on the target."
            }

            else -> {
                "Planning was not completed: a planned release cannot be written in the form a push is checked by " +
                    "(${limit.replace('_', ' ')}${maximum?.let { " $it" }.orEmpty()}). Nothing was sent. Release a version " +
                    "without that value, then press Promote again."
            }
        }

    private fun planTooLarge(what: String): String =
        "Planning was not completed: $what. Nothing was sent. Ways on: tick fewer objects; for one object that is " +
            "too large by itself, promote something it uses first — the tree shows what — and whatever lands leaves the " +
            "next plan; or an operator of this server raises the key."

    /** A23's rule, a pure function of the bytes sent and the target's `limit_bytes` (R11). */
    fun bodyTooLarge(
        bytesSent: Long,
        limitBytes: Long?,
    ): String =
        if (bytesSent > BODY_CAP_CEILING_BYTES) {
            "This step is $bytesSent bytes, above the 64 MiB the target's body cap can be raised to: it cannot be delivered " +
                "to any target under the present rules (promotion-tree-walk §10, the deferred item \"Splitting ONE step to fit " +
                "the target's body cap or its 120 s\")."
        } else {
            "This step is $bytesSent bytes and the target accepts at most ${limitBytes ?: "fewer"} bytes: raise " +
                "datapipelines.web.max-request-bytes on the target and press again."
        }

    /** §A's `release_cycle` message: the releases named, then the four sentences word for word. */
    fun cannotBeOrdered(
        found: PromotionOrder.Unorderable,
        clock: PromotionPlanDeadline = PromotionPlanDeadline.UNBOUNDED,
    ): String {
        val named =
            found.named.joinToString(
                ", ",
            ) { (family, name, version) ->
                clock.tick(PromotionPlanDeadline.Phase.OFFENDERS)
                "${family.wire} $name${version?.let { " version $it" } ?: ""}"
            }
        return if (found.case == PromotionOrder.CASE_RELEASE_CYCLE) {
            "These releases need each other in a way no order of steps can satisfy: $named. " +
                "Releasing a new version does not clear this. " +
                "It clears when a release that ties them is discarded on the source. " +
                "A release that a live release pins can be discarded only after the releases that pin it, " +
                "so the discarding starts from the top. " +
                "Whether to discard a release is the author's decision."
        } else {
            "These objects need each other's releases but belong to different families, and a step carries one family: $named."
        }
    }

    /** R4.4's name ON SHOW: the object cannot go to this target while the other one holds the name. Names both. */
    fun nameHeld(
        family: FamilyKey,
        name: String,
        id: String,
        heldBy: String,
    ): String =
        "The ${family.wire} $id would be shown on the promotion target as '$name', and the target holds that name for " +
            "another ${family.wire}, $heldBy. Nothing done on the target frees that name, so this ${family.wire} cannot go " +
            "to this target while the other one holds it."

    /** R4a, ESTABLISHED: the reason, then the two options; never a switch, a tick or a release under another name. */
    fun established(
        pinner: String,
        pinned: String,
        known: String,
    ): String =
        "$pinner pins the pipeline '$pinned', and the promotion target knows that pipeline as '$known'. Nothing done on " +
            "the target changes the name it knows a pipeline by. This selection pins the pipeline as '$pinned', and this " +
            "target keeps '$known', so the selection cannot be promoted to this target as it is. Two options remain, and " +
            "whoever operates the two servers decides: on the source, another pipeline under a name the target can take, " +
            "pinned by a new release of the dependent, with the dependent's releases that pin '$pinned' discarded where " +
            "the product allows; or, where the target is a test server, the target rebuilt empty."

    /** R4a, NOT YET NAMED: what THIS selection establishes, then one of the two endings. */
    fun notYetNamed(
        pinner: String,
        pinned: String,
        travelsTo: Int,
        predicted: String,
        canTick: Boolean,
    ): String {
        val head =
            "$pinner pins the pipeline '$pinned'. With this selection that pipeline travels up to release $travelsTo, and " +
                "the first release made current on the promotion target would give it the name '$predicted'; the pin needs " +
                "'$pinned', so the selection has to carry the pipeline up to a release that bears '$pinned'."
        return if (canTick) {
            "$head Tick the pipeline '$pinned' as well."
        } else {
            "$head One option on the source: a new release of the dependent that pins a release of the pipeline that bears '$pinned'."
        }
    }
}
