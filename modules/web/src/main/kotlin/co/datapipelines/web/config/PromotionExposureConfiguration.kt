package co.datapipelines.web.config

import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.RegistryIncomingRows
import co.datapipelines.application.dependencies.SchedulePipelineConsumers
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.pipelines.PromotionExposureWalk
import co.datapipelines.web.pipelines.RetainedPageInventory
import co.datapipelines.web.pipelines.RetainedPageRoots
import co.datapipelines.web.release.ReleaseConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

/** The receiver's exposure readers issue each statement through the same ceiling as the release walks. */
@Configuration
class PromotionExposureConfiguration {
    /** Stock has no route writer in P2. An enrolled deployment needs the continuity participant's root reader. */
    @Bean
    fun retainedPageRoots(startup: PagesStartup): RetainedPageRoots =
        RetainedPageRoots { _, _ ->
            startup.verified()
            !startup.enrolled
        }

    @Bean
    fun retainedPageInventory(
        roots: RetainedPageRoots,
        ceiling: PostgresStatementCeiling,
        properties: ReleaseDependencyProperties,
    ): RetainedPageInventory {
        val duration = Duration.ofSeconds(properties.metadataTimeoutSeconds.toLong())
        return RetainedPageInventory(roots, PromotionExposureWalk.Bound(duration, ceiling), properties.maxVersions)
    }

    @Bean
    fun promotionExposureWalk(
        ceiling: PostgresStatementCeiling,
        graph: FamilyRegistry,
        properties: ReleaseDependencyProperties,
    ): PromotionExposureWalk = postgresWalk(ceiling, graph, Duration.ofSeconds(properties.metadataTimeoutSeconds.toLong()))

    companion object {
        internal fun postgresWalk(
            ceiling: PostgresStatementCeiling,
            graph: FamilyRegistry,
            budget: Duration,
            clock: Clock = Clock.systemUTC(),
        ): PromotionExposureWalk {
            val jdbc = ceiling.jdbc
            return PromotionExposureWalk(
                DashboardKeyBindingRepository(jdbc),
                SchedulePipelineConsumers(RegistryIncomingRows(graph), jdbc, ReleaseConfiguration.SCHEDULE_TARGET),
                PromotionExposureWalk.Bound(budget, ceiling, clock),
                BuiltInPromotableFamilies.readOnlyRegistry(
                    PipelineRepository(jdbc),
                    TemplateRepository(jdbc),
                    ParameterSetRepository(jdbc),
                    VisualizationRepository(jdbc),
                    DashboardRepository(jdbc),
                    PublishedEndpointVersionRepository(jdbc),
                ),
            )
        }
    }
}
