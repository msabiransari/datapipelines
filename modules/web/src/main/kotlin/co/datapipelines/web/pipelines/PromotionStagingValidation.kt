package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.application.promotion.ParameterSetReleasedDef
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.TemplateReleasedDef
import co.datapipelines.application.promotion.VisualizationReleasedDef
import co.datapipelines.application.visualization.PipelineReleaseFactsReader
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.EndUserDatasources
import co.datapipelines.parameters.EndUserReadings
import co.datapipelines.parameters.SetEndUser
import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.DryRenderOutcome
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineNames
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResolvedPipeline
import co.datapipelines.pipeline.ScriptContractView
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateLookup
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.templates.BindReadings
import co.datapipelines.templates.ClosureBindScan
import co.datapipelines.templates.ClosureInterpolationScan
import co.datapipelines.templates.InterpolatedParameterScanner
import co.datapipelines.templates.LibraryResolver
import co.datapipelines.templates.ScriptBlocks
import co.datapipelines.templates.SqlBindScanner
import co.datapipelines.templates.TemplateEngine
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRenderException
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.templates.view
import co.datapipelines.visualization.ArtifactExport
import co.datapipelines.visualization.ArtifactImportReleaseRules
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardDocument
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.LookupPreparation
import co.datapipelines.visualization.ParameterSetFact
import co.datapipelines.visualization.ParameterSetFacts
import co.datapipelines.visualization.PinnedVisualization
import co.datapipelines.visualization.SetParameterFact
import co.datapipelines.visualization.TemplateContractFacts
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationDocument
import co.datapipelines.visualization.VisualizationPins
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.visualization.VisualizationService
import co.datapipelines.visualization.prepareImportLookupForStaging
import co.datapipelines.visualization.validateForStaging
import co.datapipelines.web.templates.TemplateImportService
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.util.UUID
import co.datapipelines.pipeline.DatasourceRegistry as ContractDatasourceRegistry

/**
 * Bounded promotion-only validation overlays over `promotion_staged_version` (#1291 A4, D1).
 *
 * Allows staged arrivals across all built-in families to validate against staged-only or same-step earlier
 * dependencies without writing runtime tables or mutating warm `RepositoryTemplateRegistry` caches. Every
 * caller-owned [TemplateEngine] is closed immediately on return.
 */
@Suppress("LongParameterList")
class PromotionStagingValidation(
    private val stagedVersions: PromotionStagedVersionRepository,
    private val engines: WorkspaceTemplateEngines,
    private val templateRenderer: TemplateDryRenderer,
    private val templateStatuses: TemplateVersionStatuses,
    private val livePipelines: PipelineResolver,
    private val pipelineRepository: PipelineRepository,
    private val datasources: ContractDatasourceRegistry,
    private val parameterSetFacts: ParameterSetFacts,
    private val visualizationRepository: VisualizationRepository,
    private val maxCompositionDepth: Int,
) {
    internal fun designPins(workspace: UUID) = StagedDesignPins(workspace, stagedVersions)

    /** Staged template payloads as JSON nodes for `ParameterSetReceiveValidation` out-of-tx precheck. */
    fun stagedTemplatePayloads(workspaceId: UUID): List<JsonNode> =
        stagedVersions
            .listByWorkspace(workspaceId)
            .filter { it.family == FamilyKey.TEMPLATE }
            .mapNotNull { row ->
                (PromotionPayloadJson.tree(row.portableBytes) as? ObjectNode)?.deepCopy()?.apply {
                    if (!has("version")) put("version", row.version)
                }
            }

    fun validateTemplate(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        imports: TemplateImportService,
        release: TemplateImportService.StepRelease,
    ) {
        val stagedTemplates = stagedTemplateVersions(workspaceId, registry)
        val overlayRegistry = StagedTemplateRegistry(stagedTemplates, engines.registryFor(workspaceId))
        val establishedStaged = stagedTemplates.values.firstOrNull { it.id == release.id }?.type
        imports.validateForStaging(workspaceId, release, LibraryResolver { overlayRegistry }, establishedStaged)
    }

    fun validatePipeline(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        imports: PipelineImportService,
        release: PipelineImportService.StepRelease,
    ) {
        withTemplateOverlay(workspaceId, registry) { overlayRenderer, _ ->
            val combinedPipelines = combinedPipelineResolver(registry)
            val combinedNames = combinedPipelineNames()
            imports.validateForStaging(workspaceId, release, overlayRenderer, combinedPipelines, combinedNames)
        }
    }

    fun validateVisualization(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        service: VisualizationService,
        export: ArtifactExport<VisualizationBody>,
    ) {
        withTemplateOverlay(workspaceId, registry) { overlayRenderer, overlayStatuses ->
            ArtifactImportReleaseRules(overlayStatuses, parameterSetFacts, visualizationRepository.pins)
                .judgeVisualization(workspaceId, export.body)
            service.validateForStaging(
                workspaceId,
                VisualizationDocument(export.name, export.body),
                TemplateContractFacts.over(overlayRenderer, overlayStatuses),
            )
        }
    }

    fun prepareDashboardLookup(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        service: DashboardService,
        export: ArtifactExport<DashboardBody>,
    ): LookupPreparation? =
        withTemplateOverlay(workspaceId, registry) { overlayRenderer, _ ->
            val combinedPipelines = combinedPipelineResolver(registry)
            val pipelineFacts =
                PipelineReleaseFactsReader(
                    combinedPipelines,
                    ReadOnlyPipelineRule(combinedPipelines, maxCompositionDepth),
                    overlayRenderer::scriptContract,
                )
            val setsOverlay = combinedParameterSetFacts(workspaceId, registry, overlayRenderer)
            val vizOverlay = combinedVisualizationPins(workspaceId, registry)
            service.prepareImportLookupForStaging(
                workspaceId,
                DashboardDocument(export.name, export.body),
                pipelineFacts,
                setsOverlay,
                vizOverlay,
            )
        }

    fun validateDashboard(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        service: DashboardService,
        export: ArtifactExport<DashboardBody>,
        lookup: LookupPreparation?,
    ) {
        withTemplateOverlay(workspaceId, registry) { overlayRenderer, overlayStatuses ->
            val combinedPipelines = combinedPipelineResolver(registry)
            val pipelineFacts =
                PipelineReleaseFactsReader(
                    combinedPipelines,
                    ReadOnlyPipelineRule(combinedPipelines, maxCompositionDepth),
                    overlayRenderer::scriptContract,
                )
            val setsOverlay = combinedParameterSetFacts(workspaceId, registry, overlayRenderer)
            val vizOverlay = combinedVisualizationPins(workspaceId, registry)
            ArtifactImportReleaseRules(overlayStatuses, setsOverlay, vizOverlay).judgeDashboard(workspaceId, export.body)
            service.validateForStaging(
                workspaceId,
                DashboardDocument(export.name, export.body),
                pipelineFacts,
                setsOverlay,
                vizOverlay,
                lookup,
            )
        }
    }

    /** Resolves staged-only pipelines (including renamed staged identities) for staging pin validation. */
    fun stagedOnlyPipelineResolver(registry: PromotableFamilyRegistry): PipelineResolver {
        val deserializer = PipelineDeserializer()
        return PipelineResolver { wsId, name, version ->
            val identity =
                stagedVersions
                    .findByName(wsId, FamilyKey.PIPELINE, name)
                    .maxByOrNull { it.version }
                    ?.canonicalIdentity
                    ?: pipelineRepository
                        .findByNameAnyStatus(wsId, name)
                        ?.id
                        ?.let { PromotionIdentities.logicalKeyOf(FamilyKey.PIPELINE, it.toString()) }
                    ?: return@PipelineResolver null
            val staged =
                stagedVersions.findExact(wsId, FamilyKey.PIPELINE, identity, version)
                    ?: return@PipelineResolver null
            val fam = registry.requirePortable(FamilyKey.PIPELINE)
            val decoded =
                fam.decode(staged.portableBytes, staged.formatVersion, PromotionWireLimits.CODEC) as? PipelineReleasedDef
                    ?: return@PipelineResolver null
            ResolvedPipeline(
                pipeline = deserializer.readOrThrow(decoded.bodyJson),
                entityDiscarded = false,
                callerOutputJson = decoded.callerOutputJson,
            )
        }
    }

    private fun combinedPipelineResolver(registry: PromotableFamilyRegistry): PipelineResolver {
        val stagedOnly = stagedOnlyPipelineResolver(registry)
        return PipelineResolver { wsId, name, version ->
            stagedOnly.resolve(wsId, name, version) ?: livePipelines.resolve(wsId, name, version)
        }
    }

    private fun combinedPipelineNames(): PipelineNames =
        PipelineNames { wsId, name ->
            stagedVersions.findByName(wsId, FamilyKey.PIPELINE, name).isNotEmpty() ||
                pipelineRepository.findByNameAnyStatus(wsId, name) != null
        }

    private fun combinedParameterSetFacts(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        overlayRenderer: TemplateDryRenderer,
    ): ParameterSetFacts {
        val stagedSets = stagedVersions.listByWorkspace(workspaceId).filter { it.family == FamilyKey.PARAMETER_SET }
        val fam = registry.requirePortable(FamilyKey.PARAMETER_SET)
        val endUserReadings = EndUserReadings(overlayRenderer)
        return ParameterSetFacts { wsId, ref ->
            val row = stagedSets.firstOrNull { it.workspaceId == wsId && it.logicalName == ref.name && it.version == ref.version }
            if (row != null) {
                val decoded = fam.decode(row.portableBytes, row.formatVersion, PromotionWireLimits.CODEC) as? ParameterSetReleasedDef
                if (decoded != null) {
                    val params = decoded.body.parameters
                    return@ParameterSetFacts ParameterSetFact(
                        status = PipelineVersionStatus.RELEASED,
                        parameters =
                            params.map { param ->
                                SetParameterFact(
                                    param.name,
                                    params.filter { param.name in it.dependsOn }.map { it.name }.toSet(),
                                )
                            },
                        readsEndUser = ParameterSetFacts.readsEndUser(endUserReadings.of(wsId, decoded.body)),
                        endUserUnsupported =
                            EndUserDatasources.unsupported(wsId, decoded.body, datasources) { tplRef ->
                                overlayRenderer.bindReading(wsId, tplRef, SetEndUser.NAME)
                            },
                    )
                }
            }
            parameterSetFacts.setOf(wsId, ref)
        }
    }

    private fun combinedVisualizationPins(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
    ): VisualizationPins {
        val stagedViz = stagedVersions.listByWorkspace(workspaceId).filter { it.family == FamilyKey.VISUALIZATION }
        val fam = registry.requirePortable(FamilyKey.VISUALIZATION)
        return VisualizationPins { wsId, ref ->
            val row = stagedViz.firstOrNull { it.workspaceId == wsId && it.logicalName == ref.name && it.version == ref.version }
            if (row != null) {
                val decoded = fam.decode(row.portableBytes, row.formatVersion, PromotionWireLimits.CODEC) as? VisualizationReleasedDef
                if (decoded != null) {
                    return@VisualizationPins PinnedVisualization(PipelineVersionStatus.RELEASED, decoded.body)
                }
            }
            visualizationRepository.pins.pinOf(wsId, ref)
        }
    }

    /** [block] over a template registry answering staged releases first, and a caller-owned engine over it, closed on return. */
    fun <R> withTemplateView(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        block: (TemplateRegistry, TemplateEngine) -> R,
    ): R {
        val overlay = StagedTemplateRegistry(stagedTemplateVersions(workspaceId, registry), engines.registryFor(workspaceId))
        return engines.engineOver(overlay).use { engine -> block(overlay, engine) }
    }

    private fun <R> withTemplateOverlay(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
        block: (TemplateDryRenderer, TemplateVersionStatuses) -> R,
    ): R {
        val staged = stagedTemplateVersions(workspaceId, registry)
        val overlayRegistry = StagedTemplateRegistry(staged, engines.registryFor(workspaceId))
        return engines.engineOver(overlayRegistry).use { engine ->
            val overlayRenderer = StagedTemplateDryRenderer(staged, engine, templateRenderer, overlayRegistry)
            val overlayStatuses =
                TemplateVersionStatuses { wsId, id, version ->
                    if (staged["$id@$version"] != null) {
                        PipelineVersionStatus.RELEASED
                    } else {
                        templateStatuses.statusOf(wsId, id, version)
                    }
                }
            block(overlayRenderer, overlayStatuses)
        }
    }

    private fun stagedTemplateVersions(
        workspaceId: UUID,
        registry: PromotableFamilyRegistry,
    ): Map<String, TemplateVersion> {
        val fam = registry.requirePortable(FamilyKey.TEMPLATE)
        val result = LinkedHashMap<String, TemplateVersion>()
        stagedVersions
            .listByWorkspace(workspaceId)
            .filter { it.family == FamilyKey.TEMPLATE }
            .forEach { row ->
                val decoded = fam.decode(row.portableBytes, row.formatVersion, PromotionWireLimits.CODEC) as? TemplateReleasedDef
                val tpl = decoded?.template ?: return@forEach
                result["${tpl.id}@${row.version}"] =
                    TemplateVersion(
                        id = tpl.id,
                        version = row.version,
                        engine = tpl.engine,
                        type = tpl.type,
                        dialect = tpl.dialect,
                        isLibrary = tpl.isLibrary,
                        imports = tpl.imports,
                        body = tpl.body,
                        createdAt = Instant.EPOCH,
                        createdBy = UUID(0L, 0L),
                        // Blank hash keeps the caller-owned engine from caching parsed staged trees.
                        bodyHash = "",
                        contractJson = ScriptBlocks.writeContract(tpl.contract),
                    )
            }
        return result
    }
}

private class StagedTemplateRegistry(
    private val staged: Map<String, TemplateVersion>,
    private val stored: TemplateRegistry,
) : TemplateRegistry {
    override fun lookup(
        id: String,
        version: Int,
    ): TemplateVersion? = staged["$id@$version"] ?: stored.lookup(id, version)

    override fun existsId(id: String): Boolean = staged.keys.any { it.substringBeforeLast('@') == id } || stored.existsId(id)
}

private class StagedTemplateDryRenderer(
    private val staged: Map<String, TemplateVersion>,
    private val engine: TemplateEngine,
    private val stored: TemplateDryRenderer,
    private val overlay: TemplateRegistry,
) : TemplateDryRenderer {
    override fun lookup(
        workspaceId: UUID,
        ref: TemplateRef,
    ): TemplateLookup =
        staged["${ref.id}@${ref.version}"]?.let { TemplateLookup.Found(it.dialect, it.type) }
            ?: stored.lookup(workspaceId, ref)

    override fun dryRender(
        workspaceId: UUID,
        ref: TemplateRef,
        context: Map<String, Any?>,
    ): DryRenderOutcome =
        if (staged["${ref.id}@${ref.version}"] != null) {
            try {
                engine.render(ref, context)
                DryRenderOutcome.Success
            } catch (e: TemplateRenderException) {
                DryRenderOutcome.RenderFailed((e.details["detail"] as? String) ?: e.message.orEmpty())
            }
        } else {
            stored.dryRender(workspaceId, ref, context)
        }

    override fun interpolatedParameters(
        workspaceId: UUID,
        ref: TemplateRef,
        declared: Set<String>,
        guarded: Set<String>,
    ): List<String> =
        staged["${ref.id}@${ref.version}"]?.let { InterpolatedParameterScanner.scan(it.body, declared, guarded) }
            ?: stored.interpolatedParameters(workspaceId, ref, declared, guarded)

    override fun interpolatedParametersInClosure(
        workspaceId: UUID,
        ref: TemplateRef,
        declared: Set<String>,
        guarded: Set<String>,
    ): List<String> = ClosureInterpolationScan.scan(overlay, ref, declared, guarded)

    override fun boundParameters(
        workspaceId: UUID,
        ref: TemplateRef,
    ): List<String> =
        staged["${ref.id}@${ref.version}"]?.let { SqlBindScanner.scan(it.body) }
            ?: stored.boundParameters(workspaceId, ref)

    override fun boundParametersInClosure(
        workspaceId: UUID,
        refs: Collection<TemplateRef>,
    ): List<String> = ClosureBindScan.scan(overlay, refs)

    override fun bindReading(
        workspaceId: UUID,
        ref: TemplateRef,
        name: String,
    ): BindReading = BindReadings.over(overlay, ref, name)

    override fun scriptContract(
        workspaceId: UUID,
        ref: TemplateRef,
    ): ScriptContractView? =
        staged["${ref.id}@${ref.version}"]?.let { ScriptBlocks.readContract(it.contractJson)?.view() }
            ?: stored.scriptContract(workspaceId, ref)
}
