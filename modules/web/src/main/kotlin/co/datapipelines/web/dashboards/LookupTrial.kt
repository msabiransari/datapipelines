package co.datapipelines.web.dashboards

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.visualization.EndUserLookup
import co.datapipelines.visualization.LookupPreparation
import java.util.UUID

/** #1234 — the definition trial of a lookup whose templates arrive with the import that names it. */
fun interface LookupTrial {
    /**
     * Tries [lookup] over the RELEASED versions [templates] answers, in [workspaceId] and outside any transaction.
     * [arriving] names the ones that are not stored yet: absent while the trial runs, required once the import landed them.
     */
    fun prepareOver(
        workspaceId: UUID,
        lookup: EndUserLookup,
        templates: TemplateRegistry,
        arriving: Set<TemplateRef>,
    ): LookupPreparation
}
