package co.datapipelines.web.ui

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.pipelines.PromotionMessages
import co.datapipelines.web.pipelines.PromotionRun

/**
 * #523 (§F) — what the promotion page renders for ONE taken result: the result block (R6) and the toast, both computed
 * here from the held content and never from the query string. Every value is text; the template writes it through
 * `th:text` only.
 *
 * The toast is chosen by the run's STATE; warnings never change which toast it is. W is the sum of the applied steps'
 * `lake_warnings` totals, L the sum of the rows they list: only a `completed` run shows #791's `Promoted with warnings`.
 */
data class PromotionResultView(
    /** `completed`, `stopped`, `paused` or `refused`: the block's `data-state`. */
    val state: String,
    val toast: Toast,
    val plannedSteps: Int,
    val plannedReleases: Int,
    val applied: List<Step>,
    val stopped: Stopped?,
    val notAttempted: List<Step>,
    val remainingSteps: Int,
    val refusal: Refusal?,
) {
    /** One toast: the partial's variant, title and sentence. */
    data class Toast(
        val variant: String,
        val title: String,
        val message: String,
    )

    /** One release of an object in a step: its number and, for an applied step, `added` or `unchanged`. */
    data class Release(
        val version: Int,
        val outcome: String?,
    )

    /**
     * One object of a step: its name, whether the target created it, its releases, and R6's serving sentence. An API
     * object (level 2) also carries its decoded [route] — shown in place of the name — and, when the step created it,
     * R9's [keySentence].
     */
    data class StepObject(
        val name: String,
        val created: Boolean,
        val releases: List<Release>,
        val serving: String?,
        val route: PromotionApiObject.Route? = null,
        val keySentence: PromotionApiObject.KeySentence? = null,
    )

    /** One step: its family, its objects and #791's warning rows under it, with the "in all" note when cut. */
    data class Step(
        val family: String,
        val objects: List<StepObject>,
        val lakeRows: List<String> = emptyList(),
        val lakeNote: String? = null,
    )

    /**
     * The step that stopped the run and why: the target's code and message, or R6's and R11's lines; for a step whose body
     * this server could not build (#523 r9, `source_failed`), the source's code and the no-request sentence.
     */
    data class Stopped(
        val step: Step,
        val kind: String,
        val code: String?,
        val lines: List<String>,
    )

    /** A refusal before the first push: its code, its message and its offenders with `total`. */
    data class Refusal(
        val code: String,
        val message: String,
        val offenders: List<String>,
        val total: Int?,
        /**
         * #792 §D — per listed offender, in [offenders]' order, its lake line `<datasource>: <table> (<state>)`; null for an
         * offender of another category, or one whose `details` lacks one of the three as a string. Never cut.
         */
        val lakeLines: List<String?> = offenders.map { null },
    )

    companion object {
        const val STATE_REFUSED = "refused"

        /** Today's unreachable message (the `target_unreachable` toast's words). */
        const val UNREACHABLE = "The target did not answer. Check that it is running and that the base URL is right."

        /** #791 — the toast carries at most this many warning samples, each at most [MAX_SAMPLE_LENGTH] characters. */
        const val MAX_SAMPLES = 3
        const val MAX_SAMPLE_LENGTH = 200

        /** The block and toast of [content]. */
        fun of(content: PromotionRunFlash.Content): PromotionResultView =
            when (content) {
                is PromotionRunFlash.Content.Run -> ofRun(content.tree)
                is PromotionRunFlash.Content.Refusal -> ofRefusal(content)
            }

        private fun ofRefusal(refusal: PromotionRunFlash.Content.Refusal): PromotionResultView {
            val listed = (refusal.details["offenders"] as? List<*>).orEmpty().mapNotNull { it.asMap() }
            val offenders = listed.mapNotNull { offender(it) }
            return PromotionResultView(
                state = STATE_REFUSED,
                toast = Toast("danger", "Nothing was promoted", REFUSAL_SENTENCES[refusal.code] ?: refusal.message),
                plannedSteps = 0,
                plannedReleases = 0,
                applied = emptyList(),
                stopped = null,
                notAttempted = emptyList(),
                remainingSteps = 0,
                refusal =
                    Refusal(
                        refusal.code,
                        refusal.message,
                        offenders,
                        (refusal.details["total"] as? Number)?.toInt(),
                        lakeLines = listed.map(::lakeLine),
                    ),
            )
        }

        private fun ofRun(tree: Map<String, Any?>): PromotionResultView {
            val state = tree["state"] as String
            val applied = maps(tree["applied"]).map(::appliedStep)
            val warnings = maps(tree["applied"]).mapNotNull { it["lake_warnings"].asMap() }
            val total = warnings.sumOf { (it["total"] as Number).toInt() }
            val listed = warnings.sumOf { maps(it["rows"]).size }
            val counts = counts(tree)
            val toast =
                when (state) {
                    PromotionRun.STATE_COMPLETED -> completedToast(counts, total, listed, warnings)
                    PromotionRun.STATE_PAUSED -> Toast("warning", "Promotion paused", pausedText(tree) + warned(total, listed))
                    else -> Toast("danger", "Promotion stopped", STOPPED_TEXT + warned(total, listed))
                }
            return PromotionResultView(
                state = state,
                toast = toast,
                plannedSteps = (tree["planned_steps"] as Number).toInt(),
                plannedReleases = (tree["planned_releases"] as Number).toInt(),
                applied = applied,
                stopped = tree["stopped"].asMap()?.let(::stoppedStep),
                notAttempted = maps(tree["not_attempted"]).map(::plannedStep),
                remainingSteps = (tree["remaining_steps"] as Number).toInt(),
                refusal = null,
            )
        }

        private fun counts(tree: Map<String, Any?>): String {
            val byFamily = HashMap<String, Int>()
            maps(tree["applied"]).forEach { step ->
                val added = maps(step["objects"]).sumOf { obj -> maps(obj["outcomes"]).count { it["outcome"] == "added" } }
                byFamily.merge(step["family"] as String, added, Int::plus)
            }

            fun of(family: String) = byFamily[family] ?: 0
            return "${of(FamilyKey.PIPELINE.wire)} pipeline(s), ${of(FamilyKey.TEMPLATE.wire)} template version(s) and " +
                "${of(FamilyKey.PARAMETER_SET.wire)} " +
                "parameter set(s) were applied on the target, in ${maps(tree["applied"]).size} step(s)."
        }

        /** `completed`: today's success toast, or #791's warning toast exactly as it is — never both. */
        private fun completedToast(
            counts: String,
            total: Int,
            listed: Int,
            warnings: List<Map<String, Any?>>,
        ): Toast {
            if (total <= 0) return Toast("success", "Promoted", counts)
            val samples = warnings.flatMap { maps(it["rows"]) }.take(MAX_SAMPLES).map(::sample)
            val sampleText = if (samples.isEmpty()) "" else ": " + samples.joinToString("; ")
            return Toast(
                "warning",
                "Promoted with warnings",
                "$counts $total lake table name(s) resolve to a different table on the target$sampleText. " +
                    "This deployment’s log lists $listed of them (pipeline.promotion.lake_warnings).",
            )
        }

        private fun pausedText(tree: Map<String, Any?>): String =
            "The time this server gives one press was spent after ${maps(tree["applied"]).size} step(s); " +
                "${tree["remaining_steps"]} step(s) remain. Press Promote again to send the rest."

        /** The paused and stopped toasts' addition when W > 0 (§F's table). */
        private fun warned(
            total: Int,
            listed: Int,
        ): String =
            if (total <= 0) {
                ""
            } else {
                " $total lake table name(s) in the steps already sent resolve to a different table on the target; " +
                    "the result below lists $listed of them."
            }

        private fun appliedStep(step: Map<String, Any?>): Step {
            val family = step["family"] as String
            val objects =
                maps(step["objects"]).map { obj ->
                    val created = obj["object_created"] == true
                    val serving = (obj["serving_version"] as? Number)?.toInt()
                    val route = PromotionApiObject.route(family, obj["id"] as? String)
                    StepObject(
                        name = obj["name"] as String,
                        created = created,
                        releases = maps(obj["outcomes"]).map { Release((it["version"] as Number).toInt(), it["outcome"] as String) },
                        serving =
                            when {
                                created -> null
                                serving == null -> "serves no version yet"
                                else -> "still serves version $serving; switch on the target when ready"
                            },
                        route = route,
                        keySentence =
                            route?.takeIf { created }?.let {
                                val callable = (obj["callable_keys"] as? Number)?.toInt()
                                PromotionApiObject.keySentence(it.path, callable, (obj["bound_nodes"] as? Number)?.toInt())
                            },
                    )
                }
            val lake = step["lake_warnings"].asMap()
            val rows = lake?.let { maps(it["rows"]) }.orEmpty()
            val total = (lake?.get("total") as? Number)?.toInt() ?: 0
            return Step(
                family = family,
                objects = objects,
                lakeRows = rows.map(::sample),
                lakeNote = if (total > rows.size) "$total in all; ${rows.size} listed" else null,
            )
        }

        private fun plannedStep(step: Map<String, Any?>): Step =
            Step(
                family = step["family"] as String,
                objects =
                    maps(step["objects"]).map { obj ->
                        StepObject(
                            name = obj["name"] as String,
                            created = false,
                            releases = (obj["versions"] as List<*>).map { Release((it as Number).toInt(), null) },
                            serving = null,
                            route = PromotionApiObject.route(step["family"] as String, obj["id"] as? String),
                        )
                    },
            )

        private fun stoppedStep(stopped: Map<String, Any?>): Stopped {
            val kind = stopped["kind"] as String
            val refusal = stopped["refusal"].asMap()
            val sourceError = stopped["source_error"].asMap()
            val code = (refusal ?: sourceError)?.get("code") as? String
            val lines =
                when (kind) {
                    PromotionRun.KIND_SOURCE_FAILED -> {
                        listOf(SOURCE_FAILED, sourceError?.get("message") as? String ?: "")
                    }

                    PromotionRun.KIND_UNKNOWN -> {
                        listOf(PromotionMessages.UNKNOWN, PromotionMessages.UNKNOWN_EXTRA)
                    }

                    PromotionRun.KIND_UNREACHABLE -> {
                        listOf(UNREACHABLE)
                    }

                    else -> {
                        val message = refusal?.get("message") as? String ?: ""
                        if (code == PromotionRun.BODY_TOO_LARGE) {
                            val sent = (stopped["bytes_sent"] as? Number)?.toLong() ?: 0L
                            val limit = (stopped["limit_bytes"] as? Number)?.toLong()
                            listOf(
                                message,
                                "Bytes sent: $sent; limit_bytes: ${limit ?: "not reported"}.",
                                PromotionMessages.bodyTooLarge(sent, limit),
                            )
                        } else {
                            listOf(message)
                        }
                    }
                }
            return Stopped(plannedStep(stopped), kind, code, lines)
        }

        private fun offender(raw: Any?): String? {
            val row = raw.asMap() ?: return null
            val parts = listOfNotNull(row["family"], row["name"]).joinToString(" ")
            return listOfNotNull(parts.ifEmpty { null }, row["code"] as? String).joinToString(": ")
        }

        /** #792 §D — a `lake_table_unavailable` offender's line from its `details`, each value read as a string; else null. */
        private fun lakeLine(row: Map<String, Any?>): String? {
            val details = row["details"].asMap().takeIf { row["category"] == LAKE_TABLE_UNAVAILABLE }.orEmpty()
            val parts = listOf("datasource", "table", "state").map { details[it] as? String }
            if (parts.any { it == null }) return null
            val (datasource, table, state) = parts
            return "$datasource: $table ($state)"
        }

        /** #792 — the offender `category` of a lake table the target cannot serve. */
        private const val LAKE_TABLE_UNAVAILABLE = "lake_table_unavailable"

        /**
         * #791 — `<written> in <name> v<version>: <sender> here, <target> on the target`: the written name's non-null
         * parts and each identity's segments and table joined by a dot; every ISO control character a space; cut to
         * [MAX_SAMPLE_LENGTH] characters (never inside a surrogate pair).
         */
        fun sample(row: Map<String, Any?>): String {
            val writtenNode = row["written"].asMap().orEmpty()
            val written = listOfNotNull(writtenNode["catalog"], writtenNode["schema"], writtenNode["table"]).joinToString(".")
            val text =
                "$written in ${row["name"]} v${row["version"]}: ${dotted(row["sender"])} here, ${dotted(row["target"])} on the target"
                    .map { if (it.isISOControl()) ' ' else it }
                    .joinToString("")
            if (text.length <= MAX_SAMPLE_LENGTH) return text
            val cut = if (text[MAX_SAMPLE_LENGTH - 1].isHighSurrogate()) MAX_SAMPLE_LENGTH - 1 else MAX_SAMPLE_LENGTH
            return text.take(cut)
        }

        private fun dotted(identity: Any?): String {
            val node = identity.asMap().orEmpty()
            return ((node["namespace"] as? List<*>).orEmpty() + listOf(node["table"])).joinToString(".")
        }

        private fun Any?.asMap(): Map<String, Any?>? =
            @Suppress("UNCHECKED_CAST")
            (this as? Map<String, Any?>)

        private fun maps(raw: Any?): List<Map<String, Any?>> = (raw as? List<*>).orEmpty().mapNotNull { it.asMap() }

        /** The error query key for a refusal redirect. The toast uses the full code. */
        fun keyOf(code: String): String = code.substringAfterLast('.')

        private const val OBJECT_UNAVAILABLE =
            "A selected object is not available to promote. The result below shows the refusal."

        /**
         * Promotion's danger toast sentences, keyed by full refusal code. A code without a sentence shows its own message.
         * The redirect's query key is produced separately by [keyOf].
         */
        val REFUSAL_SENTENCES: Map<String, String> =
            linkedMapOf(
                PipelineErrorCodes.Versioning.PROMOTION_NOT_RELEASED to
                    "One of the selected objects has no released version. Drafts are never promoted — release it first.",
                PipelineErrorCodes.Versioning.PROMOTION_NOT_NEWER to
                    "The target already serves that version. Nothing changed here since the last promotion.",
                PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES to
                    "The target has no datasource by one of the names these objects reference. Register it there — with the " +
                    "target’s own credentials — and try again.",
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING to
                    "The target has authoring enabled and does not accept promoted content. Set authoring-enabled=false there.",
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE to UNREACHABLE,
                PipelineErrorCodes.Auth.PROMOTION_KEY_INVALID to
                    "The target refused this deployment’s promotion key. The same secret must be set on both sides.",
                PipelineErrorCodes.Workspace.NOT_FOUND to "The target has no workspace by this name. Create it there first.",
                PipelineErrorCodes.Execution.NOT_FOUND to OBJECT_UNAVAILABLE,
                PipelineErrorCodes.Template.NOT_FOUND to OBJECT_UNAVAILABLE,
                PipelineErrorCodes.Parameters.NOT_FOUND to OBJECT_UNAVAILABLE,
                PipelineErrorCodes.Visualization.NOT_FOUND to OBJECT_UNAVAILABLE,
                PipelineErrorCodes.Dashboard.NOT_FOUND to OBJECT_UNAVAILABLE,
                PipelineErrorCodes.Endpoint.NOT_FOUND to OBJECT_UNAVAILABLE,
                PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED to PromotionMessages.UPGRADE,
                PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED to
                    "Planning was not completed and nothing was sent: the plan is over one of this server’s limits. " +
                    "The result below names the limit and the ways on.",
                PipelineErrorCodes.Versioning.PROMOTION_CANNOT_BE_ORDERED to
                    "Nothing was sent: the selected objects use each other in a way that cannot be put in an order. " +
                    "The result below lists them.",
                PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD to
                    "Nothing was sent: the target holds one of these names under another object. The result below lists them.",
                PipelineErrorCodes.Versioning.PROMOTION_PIN_NAME_UNKNOWN to
                    "Nothing was sent: an object uses a name the target knows under another object. The result below lists them.",
                // #792 §D — #791's sentence word for word: the code ends a press again (the question before the first push).
                PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE to
                    "The target cannot serve a lake table these objects read: the table is not registered there, or its name " +
                    "is written without a namespace and cannot be resolved there. Register the table on the target, or release " +
                    "a version that writes the namespace.",
            )

        /**
         * #523 r9 — the stopped block's first line for a `source_failed` step: the failure is THIS server's, and no request
         * was sent for the step, so the target holds nothing of it.
         */
        const val SOURCE_FAILED =
            "This step was not sent: this server could not read one of its planned releases, which may have been discarded " +
                "since the plan was made. No request for this step reached the target. Press Promote again to plan from the " +
                "target as it is now."

        /** The stopped toast's sentence (§F; the run's state chooses it). */
        const val STOPPED_TEXT =
            "A step was not completed: the steps saved before it stay on the target, and the rest was not sent. " +
                "The result below says why."
    }
}
