package co.datapipelines.application.pages

import co.datapipelines.pages.DesignReferences
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pipeline.PageBlockers
import co.datapipelines.pipeline.PageVersionPin
import co.datapipelines.pipeline.PipelinePageReferences
import co.datapipelines.pipeline.ReadLens
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/** Read through the writer's connection on commands. A staged or hidden design contributes only a refusal. */
class DesignPinLookup(
    private val jdbc: JdbcOperations,
    private val authoring: Boolean,
    private val scope: (UUID) -> ReadLens,
) : PipelinePageReferences {
    override fun pins(
        workspace: UUID,
        name: String,
        version: Int?,
    ): PageBlockers =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { connection ->
                    val references = DesignReferences(connection, workspace)
                    val hits = references.pagePins("pipeline", name, version)
                    val staged = references.stagedPagePins("pipeline", name, version)
                    val lens = if (hits.isEmpty()) ReadLens.NOTHING else scope(workspace)
                    val visible =
                        hits.filter { hit ->
                            val draft = authoring && lens.isEverything && hit.status == DesignStatus.DRAFT
                            lens.admits(hit.name) && (hit.status == DesignStatus.RELEASED || draft)
                        }
                    PageBlockers(visible.map { PageVersionPin(it.objectId, it.version) }, staged || visible.size != hits.size)
                },
            ),
        )
}
