package co.datapipelines.application.pages

import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionMode
import co.datapipelines.pages.SelectionRequest
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import java.util.Locale

/** Under the workspace writer, before any pointer update. Verified stock has no operational roots or prepared grants. */
internal fun checkDirectSelection(
    selection: ProtectedSelectionPort,
    version: DesignVersion,
) {
    val head = version.head
    val address = head.address
    val candidate = DesignPin(address.kind.name.lowercase(Locale.ROOT), head.name, version.version, true, version.digest)
    val request =
        SelectionRequest(
            workspaceId = address.workspaceId.toString(),
            mode = SelectionMode.DIRECT,
            channel = PagesChannel.UI,
            candidate = candidate,
            resultingGraph = listOf(candidate) + version.pins,
            retainedSelections = emptyList(),
            preparedGrants = emptyList(),
            observedRevisions = mapOf(address.id.toString() to head.revision),
        )
    when (selection.classify(request)) {
        SelectionDecision.Allowed -> {
            return
        }

        SelectionDecision.ProviderUnavailable -> {
            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Selection unavailable")
        }

        is SelectionDecision.ActivationConflict, is SelectionDecision.UnresolvedRequirement -> {
            throw DatapipelinesException(PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT, "Protected selection conflict")
        }
    }
}
