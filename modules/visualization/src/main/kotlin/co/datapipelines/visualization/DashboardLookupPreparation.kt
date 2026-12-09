package co.datapipelines.visualization

import co.datapipelines.pipeline.ValidationFailure
import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

/** A checked lookup can be revalidated using metadata alone while the workspace writer lock is held. */
fun interface PreparedDashboardLookup {
    fun recheck(requireReleased: Boolean): ValidationFailure?
}

/** Executes the trial on the workspace's datasource before the enclosing metadata transaction opens. */
fun interface DashboardLookupPreparation {
    fun prepare(
        workspaceId: UUID,
        lookup: EndUserLookup,
        requireReleased: Boolean,
        incomingTemplates: List<JsonNode>,
    ): LookupPreparation

    companion object {
        internal val UNAVAILABLE_FAILURE =
            ValidationFailure(
                DashboardErrorCodes.DEPENDENCY_NOT_FOUND,
                "end_user_lookup.template",
                "The lookup template could not be checked in this workspace.",
            )

        val UNAVAILABLE = DashboardLookupPreparation { _, _, _, _ -> LookupPreparation.Refused(UNAVAILABLE_FAILURE) }
    }
}

sealed interface LookupPreparation {
    data class Ready(
        val prepared: PreparedDashboardLookup,
    ) : LookupPreparation

    data class Refused(
        val failure: ValidationFailure,
    ) : LookupPreparation
}
