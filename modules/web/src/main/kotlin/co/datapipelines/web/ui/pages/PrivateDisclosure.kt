package co.datapipelines.web.ui.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.typesystem.DatapipelinesException
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID

/** Each SavedPages call ends its snapshot before another pin, authority check or response write. */
class PrivateDisclosure(
    private val saved: SavedPages,
    private val continuity: WorkspaceContinuity?,
) {
    fun choices(
        workspace: UUID,
        id: UUID?,
    ): List<SavedChoice> {
        val admission = continuity ?: return saved.choices(workspace, id)
        val visibility = saved.audience(workspace, id, null)
        val pin = admission.pin(workspace)
        val rows = saved.choices(workspace, id)
        if (id != null && rows.isEmpty()) concealed()
        if (visibility != saved.audience(workspace, id, null)) concealed()
        admission.revalidate(pin)
        return rows
    }

    fun sample(
        address: DesignAddress,
        selection: SampleSelection,
        start: Long,
    ): SampleResult =
        try {
            val admission = continuity
            val scope = address.workspaceId
            if (admission != null) saved.audience(scope, address.id, selection.version)
            val pin = admission?.pin(scope)
            val result = saved.sample(address, selection, start)
            saved.verifyDisclosure(address, selection, start)
            if (pin != null) admission.revalidate(pin)
            saved.checkTime(start)
            result
        } catch (failure: DatapipelinesException) {
            when (failure.code) {
                PagesErrorCodes.PAGE_RECOVERY_HOLD -> throw SampleRefusal(HttpServletResponse.SC_CONFLICT)
                PagesErrorCodes.PAGE_UNAVAILABLE -> throw SampleRefusal(HttpServletResponse.SC_SERVICE_UNAVAILABLE)
                else -> throw failure
            }
        }

    private fun concealed(): Nothing = throw SampleRefusal(HttpServletResponse.SC_NOT_FOUND)
}
