package co.datapipelines.visualization

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationFailure
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/**
 * The visualization release gate's evidence half (D56, the spec's §11.4): the candidate's latest run is for its
 * exact content (`tests_stale`), GREEN (`tests_red`) and the server's mechanical test passes now
 * (`mechanical_failed`). The evidence tables (V42's `visualization_test_runs`) and the mechanical test are the
 * tests lane's (L4), which REPLACES [NOT_INSTALLED] with the real gate. It runs INSIDE the release's one
 * transaction, before the flip, so an intervening edit cannot release on stale evidence.
 *
 * [NOT_INSTALLED] is the default and it REFUSES: a deployment without L4 cannot release a visualization by
 * accident — `visualization.release.tests_missing` with `details.reason = gate_not_installed`. The at-least-one-case
 * rule is not the gate's: [VisualizationService.release] checks it first, gate or no gate.
 */
fun interface ReleaseEvidence {
    fun verdict(
        workspaceId: UUID,
        candidate: ReleaseCandidate,
    ): EvidenceVerdict

    companion object {
        /** No evidence gate installed — every release refused `tests_missing` / `gate_not_installed` (L4 replaces it). */
        val NOT_INSTALLED: ReleaseEvidence =
            ReleaseEvidence { _, candidate ->
                EvidenceVerdict.Refused(
                    VisualizationErrorCodes.RELEASE_TESTS_MISSING,
                    "Visualization '${candidate.name.safeEcho()}' has no release evidence: the test-session gate is not installed on " +
                        "this deployment yet, so no visualization can be released.",
                    mapOf("reason" to "gate_not_installed", "visualization" to candidate.name.safeEcho(), "version" to candidate.version),
                )
            }
    }
}

/** What the gate judges: exactly the DRAFT the release would flip. */
data class ReleaseCandidate(
    val visualizationId: UUID,
    val name: String,
    val version: Int,
    val bodyHash: String,
    val body: VisualizationBody,
)

/** The gate's answer. */
sealed interface EvidenceVerdict {
    data object Pass : EvidenceVerdict

    /** A refusal with one of `visualization.release.tests_*` / `mechanical_failed`, naming the case or path. */
    data class Refused(
        val code: String,
        val message: String,
        val details: Map<String, Any?>,
    ) : EvidenceVerdict
}

/**
 * The template half of a transfer (the spec's §12): a visualization's export carries its pinned script
 * templates' `imports` closure at the envelope root, and its import lands them FIRST. The template export and import
 * services live in `web` (`TemplateImportService`), which L1c's routes wire here — the parameter-set transfer's
 * composition, lifted behind a port so the transfer SERVICE lives in this module.
 */
interface TemplateBundle {
    /** The pinned versions and their transitive `imports`, deduplicated, as template export nodes. */
    fun export(
        workspaceId: UUID,
        pins: List<TemplateRef>,
    ): List<JsonNode>

    /**
     * #1234 — the [root] of an end-user lookup and its transitive `imports`, each at its exact RELEASED version, as
     * template export nodes in first-visit order; null when one of them is not released here.
     */
    fun exportReleased(
        workspaceId: UUID,
        root: TemplateRef,
    ): List<JsonNode>?

    /** Imports [templates] (idempotent for versions already present) on behalf of [actor]. */
    fun import(
        workspaceId: UUID,
        templates: List<JsonNode>,
        actor: UUID,
    )

    /** #1234 — the templates of a lookup-bearing dashboard import, resolved against this workspace. Writes nothing. */
    fun open(
        workspaceId: UUID,
        templates: DashboardTemplates,
    ): IncomingTemplates
}

/**
 * #1234 — every template payload of one lookup-bearing dashboard envelope and the pins its documents hold. The pins come
 * from the documents: what the manifest declares authorizes nothing.
 */
data class DashboardTemplates(
    /** The exact SQL template the dashboard's `end_user_lookup` names. */
    val lookup: TemplateRef,
    /** The transform pins of the visualizations the envelope bundles. */
    val transforms: List<TemplateRef>,
    /** The envelope's own `templates`, each already proven to carry an id and an exact version. */
    val topLevel: List<JsonNode>,
    /** The bundled visualizations' `templates`, in envelope order. */
    val nested: List<JsonNode>,
)

/** #1234 — [DashboardTemplates] as the importing workspace sees them: what the lookup needs, then the checks and the landing. */
interface IncomingTemplates {
    /** The lookup's own template or library that is neither supplied nor released here; null when its closure is complete. */
    val missing: ValidationFailure?

    /** The first top-level payload no document of the envelope reaches; null when there is none. Read once [missing] is null. */
    val firstUnrelated: Int?

    /** Every payload judged as the import itself will judge it, in the order supplied; nothing is written. */
    fun validate()

    /** What an exact payload makes of [pin] once landed; null when [pin] is stored here already or no payload is that version. */
    fun pinOf(pin: TemplateRef): TemplatePin?

    /** Whether a versionless payload may still land [pin]: its version is allocated only when it lands. */
    fun mayBring(pin: TemplateRef): Boolean

    /** The lookup's definition trial over the supplied and the stored releases, outside any transaction. */
    fun prepare(lookup: EndUserLookup): LookupPreparation

    /** Lands every payload inside the caller's guarded transaction, a dependency before what imports it. */
    fun land(actor: UUID)
}
