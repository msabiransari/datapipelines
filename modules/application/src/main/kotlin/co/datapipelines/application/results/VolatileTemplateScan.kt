package co.datapipelines.application.results

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.VolatileTemplateReads
import co.datapipelines.templates.TemplateRegistry
import java.util.UUID

/** [VolatileTemplateReads] over the workspace's stored templates: [VolatileSourceScan] on the pinned closure. */
class VolatileTemplateScan(
    private val templates: (UUID) -> TemplateRegistry,
) : VolatileTemplateReads {
    override fun inClosure(
        workspaceId: UUID,
        ref: TemplateRef,
    ): List<String> = VolatileSourceScan.scan(templates(workspaceId), ref)
}
