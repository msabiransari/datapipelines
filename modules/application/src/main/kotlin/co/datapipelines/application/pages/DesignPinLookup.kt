package co.datapipelines.application.pages

import co.datapipelines.pages.DesignReferences
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pipeline.PageBlockers
import co.datapipelines.pipeline.PageVersionPin
import co.datapipelines.pipeline.PipelinePageReferences
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.SiteGrantPin
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.util.UUID

/** Read through the writer's connection on commands. A staged or hidden design contributes only a refusal. */
class DesignPinLookup(
    private val jdbc: JdbcOperations,
    private val authoring: Boolean,
    /**
     * #1349 P-11: whether the caller presents verified site.manage authority for the workspace's site grants. P8 supplies
     * the transport permission; until then, and whenever the permission context is missing, every grant is concealed.
     * Kept before [scope], which callers pass as the trailing lambda.
     */
    private val siteGrantsVisible: (UUID) -> Boolean = { false },
    private val scope: (UUID) -> ReadLens,
) : PipelinePageReferences,
    PagesWriterAdapter {
    override val adapterId: String = PagesWriterInventory.PIPELINE_LIFECYCLE
    override val protocolVersion: Int = 1

    override fun pins(
        workspace: UUID,
        name: String,
        version: Int?,
    ): PageBlockers = evaluatePins(workspace, name, version, siteGrantsVisible(workspace))

    override fun pins(
        workspace: UUID,
        name: String,
        version: Int?,
        siteGrantsVisible: Boolean,
    ): PageBlockers = evaluatePins(workspace, name, version, siteGrantsVisible)

    private fun evaluatePins(
        workspace: UUID,
        name: String,
        version: Int?,
        discloseSiteGrants: Boolean,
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
                    val grants = references.siteGrantPins(name, version)
                    val shown =
                        if (grants.isNotEmpty() && discloseSiteGrants) {
                            grants.map { (site, grant) -> SiteGrantPin(site, grant) }
                        } else {
                            emptyList()
                        }
                    PageBlockers(
                        visible.map { PageVersionPin(it.objectId, it.version) },
                        staged || visible.size != hits.size || shown.size != grants.size,
                        shown,
                    )
                },
            ),
        )
}
