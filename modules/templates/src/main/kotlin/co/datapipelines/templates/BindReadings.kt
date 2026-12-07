package co.datapipelines.templates

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef

/**
 * #1135 r5 F3 — the executable-bind reading ([ExecutableBindAnalysis]) over a registry a caller holds: a workspace's live
 * registry (the selector runtime's read when a request carries no pinned session), or the promotion receive's overlay of
 * a batch's unstored pins over the receiver's stored versions. The one analysis, so an incoming closure is judged exactly
 * as a stored one; a registry that cannot resolve the whole closure answers UNDECIDED, never "does not bind".
 */
object BindReadings {
    fun over(
        registry: TemplateRegistry,
        ref: TemplateRef,
        name: String,
    ): BindReading = ExecutableBindAnalysis.reading(registry, ref, name)
}
