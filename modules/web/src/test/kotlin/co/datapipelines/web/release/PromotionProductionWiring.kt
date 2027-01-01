package co.datapipelines.web.release

import co.datapipelines.application.checks.PipelineCheckRunner
import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.endpoints.EndpointKeyBindingRepository
import co.datapipelines.application.endpoints.EndpointPinValidator
import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.lake.LakeNameStates
import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParametersConfig
import co.datapipelines.parameters.SelectorProbe
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.ScheduleConsumers
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.scheduler.JobExecutor
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.visualization.ArtifactImportReleaseRules
import co.datapipelines.visualization.ArtifactTransferService
import co.datapipelines.visualization.DashboardReader
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.ParameterSetFacts
import co.datapipelines.visualization.VisualizationReader
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.config.DependencyGraphNonArtifactConfiguration
import co.datapipelines.web.config.EndpointsConfiguration
import co.datapipelines.web.config.EndpointsProperties
import co.datapipelines.web.config.PipelineProperties
import co.datapipelines.web.config.PromotionConfiguration
import co.datapipelines.web.config.RequestLimitsProperties
import co.datapipelines.web.pipelines.InMemoryExtensionBridge
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.schedules.PipelineJobExecutor
import co.datapipelines.web.templates.TemplateImportService
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkClass
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import kotlin.reflect.KClass

/**
 * The application's own promotion and dependency-graph composition: the real `ReleaseConfiguration`,
 * `PromotionConfiguration`, `DependencyGraphNonArtifactConfiguration` and the API family's bean method. Only what those
 * configurations are handed from elsewhere — repositories, services, properties — is a double; every family declaration,
 * provider, graph descriptor, web adapter and registry is the one production builds.
 */
internal object PromotionProductionWiring {
    fun context(): ApplicationContextRunner =
        COLLABORATORS.fold(
            ApplicationContextRunner().withUserConfiguration(
                ReleaseConfiguration::class.java,
                ReleaseWiringCollaborators::class.java,
                PromotionConfiguration::class.java,
                DependencyGraphNonArtifactConfiguration::class.java,
                EndpointFamilyBean::class.java,
                Values::class.java,
            ),
        ) { runner, type -> runner.withDouble(type) }

    /** Adds one extension family's three beans, as a module that owns a family adds them. */
    fun ApplicationContextRunner.withExtension(spi: PromotableExtensionTestSpi): ApplicationContextRunner {
        val bridge = InMemoryExtensionBridge(spi.declaration().key)
        return withDeclaration(spi.declaration())
            .withProvider(spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge)))
            .withGraph(spi.createGraphDescriptor(bridge))
    }

    fun ApplicationContextRunner.withDeclaration(declaration: PromotableFamilyDescriptor): ApplicationContextRunner =
        withBean("extensionDeclaration", PromotableFamilyDescriptor::class.java, { declaration })

    fun ApplicationContextRunner.withProvider(provider: PromotableFamily<*>): ApplicationContextRunner =
        withBean("extensionProvider", PromotableFamily::class.java, { provider })

    fun ApplicationContextRunner.withGraph(descriptor: FamilyDescriptor<*>): ApplicationContextRunner =
        withBean("extensionGraph", FamilyDescriptor::class.java, { descriptor })

    private fun <T : Any> ApplicationContextRunner.withDouble(type: KClass<T>): ApplicationContextRunner =
        withBean("double${type.qualifiedName}", type.java, { mockkClass(type, relaxed = true) })

    private val COLLABORATORS: List<KClass<*>> =
        listOf(
            co.datapipelines.application.pages.DesignCommands::class,
            co.datapipelines.application.pages.DesignBrowser::class,
            co.datapipelines.application.pages.DesignWriter::class,
            co.datapipelines.application.pages.DesignCompatibility::class,
            co.datapipelines.web.config.PagesStartup::class,
            WorkspaceRepository::class,
            ParameterSetRepository::class,
            VisualizationRepository::class,
            DashboardRepository::class,
            PublishedEndpointRepository::class,
            PublishedEndpointVersionRepository::class,
            EndpointKeyBindingRepository::class,
            DashboardKeyBindingRepository::class,
            LakeReferenceIndexRepository::class,
            LakeNameStates::class,
            LakePromotionCheck::class,
            DatasourceRegistry::class,
            co.datapipelines.pipeline.DatasourceRegistry::class,
            TemplateImportService::class,
            PipelineImportService::class,
            PipelineCheckRunner::class,
            ArtifactTransferService::class,
            ArtifactImportReleaseRules::class,
            WorkspaceTemplateEngines::class,
            TemplateValidator::class,
            TemplateDryRenderer::class,
            TemplateVersionStatuses::class,
            SelectorProbe::class,
            EndpointPinValidator::class,
            EndpointRegistry::class,
            ApiKeyService::class,
            AuditLogger::class,
            co.datapipelines.auth.UserService::class,
            co.datapipelines.auth.WorkspaceService::class,
            co.datapipelines.auth.PrincipalLiveness::class,
            ScheduleConsumers::class,
            PipelineResolver::class,
            ParameterSetFacts::class,
        )

    @Configuration
    @Suppress("unused") // read by the context runner
    class EndpointFamilyBean {
        @Bean
        fun endpointDependencyFamily(ceiling: PostgresStatementCeiling): FamilyDescriptor<*> =
            EndpointsConfiguration().endpointDependencyFamily(ceiling)

        @Bean
        fun pipelineJobExecutor(): JobExecutor =
            mockk<PipelineJobExecutor>(relaxed = true) { every { executorId } returns PipelineJobExecutor.EXECUTOR_ID }
    }

    /** The configuration values and pure readers, at their shipped defaults. */
    @Configuration
    @Suppress("unused") // read by the context runner
    class Values {
        @Bean
        fun promotionProperties(): PromotionProperties = PromotionProperties()

        @Bean
        fun endpointsProperties(): EndpointsProperties = EndpointsProperties()

        @Bean
        fun pipelineProperties(): PipelineProperties = PipelineProperties()

        @Bean
        fun parametersConfig(): ParametersConfig = ParametersConfig()

        @Bean
        fun requestLimits(): RequestLimitsProperties = RequestLimitsProperties()

        @Bean
        fun orgContext(): OrgContext = OrgContext.DEFAULTS

        @Bean
        fun visualizationReader(): VisualizationReader = VisualizationReader()

        @Bean
        fun dashboardReader(): DashboardReader = DashboardReader()

        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
    }
}
