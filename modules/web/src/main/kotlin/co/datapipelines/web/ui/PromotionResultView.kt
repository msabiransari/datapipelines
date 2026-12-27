package co.datapipelines.web.ui

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.pipelines.PromotionMessages
import co.datapipelines.web.pipelines.PromotionRun
import co.datapipelines.web.pipelines.PromotionSendFence
import co.datapipelines.web.pipelines.PromotionWire

/**
 * View model for one taken promotion result on `/promotion` (#1291 A1–A4).
 *
 * Renders generic counts across all registered families, retained vs new step indicators, staged vs eligible
 * release visibility, and truthful stopped/paused/unknown outcomes — omitting key counts and callability
 * sentences on all pushes.
 */
data class PromotionResultView(
    val state: String,
    val operationId: String?,
    val toast: Toast,
    val plannedSteps: Int,
    val plannedReleases: Int,
    val applied: List<Step>,
    val stopped: Stopped?,
    val notAttempted: List<Step>,
    val remainingSteps: Int,
    val refusal: Refusal?,
) {
    data class Toast(
        val variant: String,
        val title: String,
        val message: String,
    )

    data class Release(
        val version: Int,
        val outcome: String?,
        val visibility: String? = null,
    )

    data class StepObject(
        val name: String,
        val created: Boolean,
        val releases: List<Release>,
        val route: PromotionApiObject.Route? = null,
        val serving: String? = null,
    )

    data class Step(
        val family: String,
        val objects: List<StepObject>,
        val retained: Boolean = false,
        val lakeRows: List<String> = emptyList(),
        val lakeNote: String? = null,
    )

    data class Stopped(
        val step: Step,
        val kind: String,
        val code: String?,
        val lines: List<String>,
    )

    data class Refusal(
        val code: String,
        val message: String,
        val offenders: List<String>,
        val total: Int?,
        val lakeLines: List<String?> = offenders.map { null },
    )

    companion object {
        const val STATE_REFUSED = "refused"
        const val UNREACHABLE = "The target did not answer. Check that it is running and that the base URL is right."
        const val MAX_SAMPLES = 3
        const val MAX_SAMPLE_LENGTH = 200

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
                operationId = null,
                toast = refusedToast(refusal),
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

        /** A step withheld from the target pauses its operation: steps before it may be saved there, so the toast claims neither. */
        private fun refusedToast(refusal: PromotionRunFlash.Content.Refusal): Toast =
            if (refusal.details.containsKey(PromotionSendFence.PAUSED_STEP)) {
                Toast("warning", "Promotion paused", refusal.message)
            } else {
                Toast("danger", "Nothing was promoted", REFUSAL_SENTENCES[refusal.code] ?: refusal.message)
            }

        private fun ofRun(tree: Map<String, Any?>): PromotionResultView {
            val state = tree["state"] as String
            val applied = maps(tree["applied"]).map(::appliedStep)
            val warnings = maps(tree["applied"]).mapNotNull { it["lake_warnings"].asMap() }
            val total = warnings.sumOf { (it["total"] as Number).toInt() }
            val listed = warnings.sumOf { maps(it["rows"]).size }
            val counts = countsSentence(tree)
            val toast =
                when (state) {
                    PromotionRun.STATE_COMPLETED -> completedToast(counts, total, listed, warnings)
                    PromotionRun.STATE_PAUSED -> Toast("warning", "Promotion paused", pausedText(tree) + warned(total, listed))
                    PromotionRun.STATE_UNKNOWN -> Toast("warning", "Promotion status unknown", UNKNOWN_TOAST_TEXT + warned(total, listed))
                    else -> Toast("danger", "Promotion stopped", STOPPED_TEXT + warned(total, listed))
                }
            return PromotionResultView(
                state = state,
                operationId = (tree["operation_id"] ?: tree["run_id"]) as? String,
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

        private fun countsSentence(tree: Map<String, Any?>): String {
            var added = 0
            var unchanged = 0
            var staged = 0
            val steps = maps(tree["applied"])
            steps.forEach { step ->
                val (a, u, s) = stepCounts(step)
                added += a
                unchanged += u
                staged += s
            }
            val stagedPart = if (staged > 0) " ($staged staged)" else ""
            return "$added release(s) added, $unchanged unchanged$stagedPart across ${steps.size} step(s)."
        }

        private fun stepCounts(step: Map<String, Any?>): Triple<Int, Int, Int> {
            val counts = step["counts"].asMap()
            if (counts != null) {
                return Triple(
                    (counts["added"] as? Number)?.toInt() ?: 0,
                    (counts["unchanged"] as? Number)?.toInt() ?: 0,
                    (counts["staged"] as? Number)?.toInt() ?: 0,
                )
            }
            var added = 0
            var unchanged = 0
            var staged = 0
            maps(step["objects"]).flatMap { maps(it["outcomes"]) }.forEach { out ->
                val result = (out["result"] ?: out["outcome"]) as? String
                if (result == PromotionWire.RESULT_ADDED) added++ else unchanged++
                if (out["visibility"] == PromotionWire.VISIBILITY_STAGED) staged++
            }
            return Triple(added, unchanged, staged)
        }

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
                "${tree["remaining_steps"]} step(s) remain. Resume this operation to send the rest."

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
            val retained = step["retained"] == true
            val objects =
                maps(step["objects"]).map { obj ->
                    val created = obj["object_created"] == true
                    val route = PromotionApiObject.route(family, obj["id"] as? String)
                    val releases =
                        maps(obj["outcomes"]).map { out ->
                            Release(
                                version = (out["version"] as Number).toInt(),
                                outcome = (out["result"] ?: out["outcome"]) as? String,
                                visibility = out["visibility"] as? String,
                            )
                        }
                    val targetServing = (obj["target_serving"] as? Number)?.toInt()
                    val allEligible = releases.all { it.visibility != PromotionWire.VISIBILITY_STAGED }
                    StepObject(
                        name = obj["name"] as String,
                        created = created,
                        releases = releases,
                        route = route,
                        serving =
                            if (!created && allEligible && targetServing != null) {
                                "still serves version $targetServing; switch on the target when ready"
                            } else {
                                null
                            },
                    )
                }
            val lake = step["lake_warnings"].asMap()
            val rows = lake?.let { maps(it["rows"]) }.orEmpty()
            val total = (lake?.get("total") as? Number)?.toInt() ?: 0
            return Step(
                family = family,
                objects = objects,
                retained = retained,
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

                    PromotionRun.KIND_SETTLED_STOPPED -> {
                        listOf(stopped["reason"] as? String ?: "Settled as stopped on target.")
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

        private fun lakeLine(row: Map<String, Any?>): String? {
            val details = row["details"].asMap().takeIf { row["category"] == LAKE_TABLE_UNAVAILABLE }.orEmpty()
            val parts = listOf("datasource", "table", "state").map { details[it] as? String }
            if (parts.any { it == null }) return null
            val (datasource, table, state) = parts
            return "$datasource: $table ($state)"
        }

        private const val LAKE_TABLE_UNAVAILABLE = "lake_table_unavailable"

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

        fun keyOf(code: String): String = code.substringAfterLast('.')

        private const val OBJECT_UNAVAILABLE =
            "A selected object is not available to promote. The result below shows the refusal."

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
                PipelineErrorCodes.Versioning.PROMOTION_RECEIPT_CONFLICT to
                    "The target already recorded a different receipt or plan for this step. Reload and start a new operation.",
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
                PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE to
                    "The target cannot serve a lake table these objects read: the table is not registered there, or its name " +
                    "is written without a namespace and cannot be resolved there. Register the table on the target, or release " +
                    "a version that writes the namespace.",
            )

        const val SOURCE_FAILED =
            "This step was not sent: this server could not read one of its planned releases, which may have been discarded " +
                "since the plan was made. No request for this step reached the target. Press Promote again to plan from the " +
                "target as it is now."

        const val STOPPED_TEXT =
            "A step was not completed: the steps saved before it stay on the target, and the rest was not sent. " +
                "The result below says why."

        const val UNKNOWN_TOAST_TEXT =
            "A step ended without a verified reply: resume the incomplete operation below to reconcile and recover its receipt."
    }
}
