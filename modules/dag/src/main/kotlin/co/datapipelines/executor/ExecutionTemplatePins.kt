package co.datapipelines.executor

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.TemplateSnapshot

/** The requested template contents and the caller's current eligibility check over the whole closure. */
class ExecutionTemplatePins(
    val snapshot: TemplateSnapshot,
    private val checkEligibility: (TemplateRef) -> Unit,
) {
    /** Checks the root and every import against current eligibility before consumption. */
    fun check(ref: TemplateRef) = checkEligibility(ref)

    /** Builds the executable script from the same captured version used by validation. */
    fun script(ref: TemplateRef): ResolvedScript? {
        check(ref)
        val version = snapshot.lookup(ref.id, ref.version)?.takeIf { it.type.isScript } ?: return null
        return ResolvedScript(
            type = version.type,
            status = version.status,
            body = version.body,
            contract = requireNotNull(ScriptBlocks.readContract(version.contractJson)),
            invariants = ScriptBlocks.readInvariants(version.invariantsJson).orEmpty(),
            bodyHash = version.bodyHash,
        )
    }
}
