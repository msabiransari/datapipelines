package co.datapipelines.application.lake

import co.datapipelines.parameters.SelectorProbe
import co.datapipelines.parameters.SelectorRender
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.NodeSqlResolution
import co.datapipelines.templates.NodeSqlResolver
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRenderException
import co.datapipelines.templates.TemplateRepository
import java.time.Instant
import java.util.UUID

/**
 * What one lake scan renders through (#1291 R3-D3). The scan's rules — which sites, the sample context, the parser, the
 * classifier, the resolution against the registry — are [LakeReferenceScanService]'s and the same for both readings; only
 * where a template or a pipeline body comes from differs: the runtime rows, or a release no runtime row holds yet.
 */
internal interface LakeScanReading {
    /** The SQL of one pipeline node. */
    fun node(nodeId: String): NodeSqlResolution

    /** The SQL of one selector's [template] over [context]. */
    fun selector(
        template: TemplateRef,
        context: Map<String, Any?>,
    ): SelectorRender

    /** The template text the completeness classifier reads, or null when the pin resolves to nothing. */
    fun text(template: TemplateRef): TemplateText?

    class TemplateText(
        val body: String,
        val importsLibraries: Boolean,
    )
}

/** A RELEASED version the runtime tables hold: the release and import seam, and the boot backfill. */
internal class StoredLakeScanReading(
    private val version: ScannedVersion,
    private val nodeSql: NodeSqlResolver,
    private val templates: TemplateRepository,
    private val selectors: SelectorProbe,
) : LakeScanReading {
    override fun node(nodeId: String): NodeSqlResolution =
        nodeSql.resolve(
            version.workspaceId,
            version.entityId,
            nodeId,
            version.version,
            parameterInputs = null,
            pipelineLens = ReadLens.Everything,
            templateLens = ReadLens.Everything,
            sampleWriterKeys = true,
        )

    override fun selector(
        template: TemplateRef,
        context: Map<String, Any?>,
    ): SelectorRender = selectors.render(version.workspaceId, template, context)

    override fun text(template: TemplateRef): LakeScanReading.TemplateText? =
        templates
            .findVersion(version.workspaceId, template.id, template.version)
            ?.let { LakeScanReading.TemplateText(it.body, it.imports.isNotEmpty()) }
}

/**
 * The caller-owned template view an unstored release is scanned through: its registry answers the promotion-only overlay
 * first and the runtime templates after it, and the engine renders over that registry. The caller closes the engine.
 */
class LakeScanTemplates(
    val registry: TemplateRegistry,
    val engine: TemplateEngine,
)

/** A release stored only as a staged promotion row: its decoded body and the overlay, no runtime row read or written. */
internal class UnstoredLakeScanReading(
    private val version: ScannedVersion,
    private val nodeSql: NodeSqlResolver,
    private val templates: LakeScanTemplates,
    private val pipeline: Pipeline? = null,
) : LakeScanReading {
    override fun node(nodeId: String): NodeSqlResolution =
        nodeSql.resolveUnstored(
            detail =
                PipelineVersionDetail(
                    pipelineId = version.entityId,
                    version = version.version,
                    status = PipelineVersionStatus.RELEASED,
                    bodyHash = "",
                    createdAt = Instant.EPOCH,
                    createdBy = NOBODY,
                ),
            pipeline = checkNotNull(pipeline) { "a pipeline node is scanned from a pipeline body" },
            nodeId = nodeId,
            registry = templates.registry,
            engine = templates.engine,
        )

    override fun selector(
        template: TemplateRef,
        context: Map<String, Any?>,
    ): SelectorRender =
        try {
            SelectorRender.Rendered(templates.engine.render(template, context))
        } catch (e: TemplateRenderException) {
            SelectorRender.Failed((e.details["detail"] as? String) ?: e.message.orEmpty())
        }

    override fun text(template: TemplateRef): LakeScanReading.TemplateText? =
        templates.registry
            .lookup(template.id, template.version)
            ?.let { LakeScanReading.TemplateText(it.body, it.imports.isNotEmpty()) }

    private companion object {
        val NOBODY = UUID(0L, 0L)
    }
}
