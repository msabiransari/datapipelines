package co.datapipelines.visualization

import co.datapipelines.pipeline.ValidationFailure
import java.util.UUID

/**
 * #1234 — what these rules refuse about a dashboard an import is about to land. The native importer can satisfy a pin of
 * one of its nested [visualizations] only after landing it, so that absence alone is not a failure here.
 */
internal fun DashboardValidator.importFailures(
    workspaceId: UUID,
    document: DashboardDocument,
    visualizations: List<ArtifactExport<VisualizationBody>>,
): List<ValidationFailure> {
    val suppliedPaths =
        document.body.visualizations
            .mapIndexedNotNull { index, occurrence ->
                val pin = occurrence.visualization
                "visualizations[$index].visualization".takeIf {
                    visualizations.any { item -> item.name == pin.name && (item.version == null || item.version == pin.version) }
                }
            }.toSet()
    val validation = validate(workspaceId, document, requireReleasedSources = true)
    return (validation as? ArtifactValidation.Invalid)?.result?.failures.orEmpty().filter {
        it.code != DashboardErrorCodes.DEPENDENCY_NOT_FOUND || it.path !in suppliedPaths
    }
}
