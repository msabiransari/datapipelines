package co.datapipelines.web.config

import co.datapipelines.application.checks.PipelineCheckRunner
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParameterSetService
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.ArtifactImportReleaseRules
import co.datapipelines.visualization.ArtifactTransferService
import co.datapipelines.visualization.DashboardReader
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.VisualizationReader
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.visualization.VisualizationService
import co.datapipelines.web.parameters.ParameterSetPromotion
import co.datapipelines.web.pipelines.DashboardStepPort
import co.datapipelines.web.pipelines.ParameterSetStepPort
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.pipelines.PipelineStepPort
import co.datapipelines.web.pipelines.PlannedRelease
import co.datapipelines.web.pipelines.PromotionStepFamilies
import co.datapipelines.web.pipelines.PromotionStepPort
import co.datapipelines.web.pipelines.PromotionWebFamilyAdapter
import co.datapipelines.web.pipelines.StepPortSaveHooks
import co.datapipelines.web.pipelines.TemplateStepPort
import co.datapipelines.web.pipelines.VisualizationStepPort
import co.datapipelines.web.templates.TemplateImportService
import co.datapipelines.web.visualizations.DashboardPromotion
import co.datapipelines.web.visualizations.VisualizationPromotion
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import java.util.UUID

/**
 * The six portable System families' providers, the ONE [PromotableFamilyRegistry] assembled from every declaration,
 * provider and graph descriptor bean, and the receiver's web adapters (#1290 P01a A1, A3).
 *
 * A provider is built over repositories and pure readers only. Its save hooks reach the family's receiver port through an
 * [ObjectProvider], at the first save: the services behind that port guard a restore with the dependency graph, which is a
 * projection of the registry the provider is assembled into. [promotionFamilyWriters] resolves them once every singleton
 * exists, so a missing collaborator still fails startup.
 */
@Configuration
@Import(PromotionFamilyDeclarations::class, DesignFamilyConfiguration::class)
class PromotionFamilyConfiguration {
    @Bean
    fun templatePromotableFamily(
        templates: TemplateRepository,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): PromotableFamily<*> = StepPortSaveHooks.family(portOf(ports, FamilyKey.TEMPLATE)) { TemplatePromotableFamily(templates, it) }

    @Bean
    fun parameterSetPromotableFamily(
        parameterSets: ParameterSetRepository,
        templates: TemplateRepository,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): PromotableFamily<*> =
        StepPortSaveHooks.family(portOf(ports, FamilyKey.PARAMETER_SET)) { ParameterSetPromotableFamily(parameterSets, templates, it) }

    @Bean
    fun pipelinePromotableFamily(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): PromotableFamily<*> =
        StepPortSaveHooks.family(portOf(ports, FamilyKey.PIPELINE)) { PipelinePromotableFamily(pipelines, templates, it) }

    @Bean
    fun visualizationPromotableFamily(
        visualizations: VisualizationRepository,
        templates: TemplateRepository,
        reader: VisualizationReader,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): PromotableFamily<*> =
        StepPortSaveHooks.family(portOf(ports, FamilyKey.VISUALIZATION)) {
            VisualizationPromotableFamily(visualizations, templates, reader, it)
        }

    @Bean
    @Suppress("LongParameterList") // the repositories of the families a dashboard pins
    fun dashboardPromotableFamily(
        dashboards: DashboardRepository,
        templates: TemplateRepository,
        parameterSets: ParameterSetRepository,
        pipelines: PipelineRepository,
        visualizations: VisualizationRepository,
        reader: DashboardReader,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): PromotableFamily<*> =
        StepPortSaveHooks.family(portOf(ports, FamilyKey.DASHBOARD)) {
            DashboardPromotableFamily(dashboards, templates, parameterSets, pipelines, visualizations, reader, it)
        }

    @Bean
    fun endpointPromotableFamily(
        endpoints: PublishedEndpointVersionRepository,
        pipelines: PipelineRepository,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): PromotableFamily<*> =
        StepPortSaveHooks.family(portOf(ports, FamilyKey.API_ENDPOINT)) { EndpointPromotableFamily(endpoints, pipelines, it) }

    /** The ONE authority: declarations, providers and graph descriptors one to one, every portable family able to save. */
    @Bean
    fun promotableFamilyRegistry(
        declarations: List<PromotableFamilyDescriptor>,
        providers: List<PromotableFamily<*>>,
        graphDescriptors: List<FamilyDescriptor<*>>,
    ): PromotableFamilyRegistry =
        PromotableFamilyRegistry.assemble(
            declarations,
            providers,
            graphDescriptors,
            requireBuiltIns = true,
            requireUsableStorage = true,
        )

    /** Resolves what the save hooks resolve lazily, once every singleton exists. */
    @Bean
    fun promotionFamilyWriters(
        registry: PromotableFamilyRegistry,
        ports: ObjectProvider<PromotionStepFamilies>,
    ): SmartInitializingSingleton =
        SmartInitializingSingleton {
            val families = ports.getObject()
            registry.portableKeys.forEach(families::of)
        }

    /** #523 (promotion-tree-walk R7) — one step port per registered portable family: its web adapter's, or its storage's. */
    @Bean
    fun promotionStepFamilies(
        adapters: List<PromotionWebFamilyAdapter>,
        registry: PromotableFamilyRegistry,
    ): PromotionStepFamilies = PromotionStepFamilies.assemble(adapters, registry)

    @Bean
    fun templateWebAdapter(
        imports: TemplateImportService,
        templates: TemplateRepository,
    ): PromotionWebFamilyAdapter = PromotionWebFamilyAdapter(TemplateStepPort(imports, templates))

    @Bean
    fun parameterSetWebAdapter(
        promotion: ParameterSetPromotion,
        sets: ParameterSetService,
        repository: ParameterSetRepository,
    ): PromotionWebFamilyAdapter =
        PromotionWebFamilyAdapter(ParameterSetStepPort(promotion, sets, repository)) { workspaceId, release ->
            promotion.entryAt(workspaceId, idOf(release), release.version)
        }

    /** The 140 release-check gate rides this port (one shared runner). */
    @Bean
    fun pipelineWebAdapter(
        imports: PipelineImportService,
        pipelines: PipelineRepository,
        checkRunner: PipelineCheckRunner,
    ): PromotionWebFamilyAdapter = PromotionWebFamilyAdapter(PipelineStepPort(imports, pipelines, checkRunner))

    @Bean
    fun visualizationWebAdapter(
        repository: VisualizationRepository,
        service: VisualizationService,
        transfer: ArtifactTransferService,
        releaseRules: ArtifactImportReleaseRules,
        promotion: VisualizationPromotion,
    ): PromotionWebFamilyAdapter =
        PromotionWebFamilyAdapter(VisualizationStepPort(repository, service, transfer, releaseRules)) { workspaceId, release ->
            promotion.entryAt(workspaceId, idOf(release), release.version)
        }

    @Bean
    fun dashboardWebAdapter(
        repository: DashboardRepository,
        service: DashboardService,
        transfer: ArtifactTransferService,
        releaseRules: ArtifactImportReleaseRules,
        promotion: DashboardPromotion,
    ): PromotionWebFamilyAdapter =
        PromotionWebFamilyAdapter(DashboardStepPort(repository, service, transfer, releaseRules)) { workspaceId, release ->
            promotion.entryAt(workspaceId, idOf(release), release.version)
        }

    private fun portOf(
        ports: ObjectProvider<PromotionStepFamilies>,
        family: FamilyKey,
    ): () -> PromotionStepPort = { ports.getObject().of(family) }

    private fun idOf(release: PlannedRelease): UUID = UUID.fromString(release.id)
}
