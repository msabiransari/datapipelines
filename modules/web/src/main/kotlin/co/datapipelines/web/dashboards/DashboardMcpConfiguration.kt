package co.datapipelines.web.dashboards

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.mcp.DashboardMcpRuntime
import co.datapipelines.mcp.DashboardTestCancellationRegistry
import co.datapipelines.mcp.McpToolContext
import co.datapipelines.parameters.EndUserReadings
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.DashboardService
import co.datapipelines.web.config.WebSurfaceConfiguration
import co.datapipelines.web.dashboards.runtime.DashboardMetrics
import co.datapipelines.web.dashboards.runtime.DashboardRuntime
import co.datapipelines.web.dashboards.runtime.DashboardRuntimeResolver
import co.datapipelines.web.dashboards.runtime.DashboardTestPins
import co.datapipelines.web.dashboards.runtime.DashboardTestRun
import co.datapipelines.web.dashboards.runtime.WebDashboardTransformer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@Configuration(proxyBeanMethods = false)
internal class DashboardMcpConfiguration {
    @Bean
    @Suppress("LongParameterList") // the runtime adapter uses the same collaborators as the dashboard routes
    fun dashboardMcpRuntime(
        dashboards: DashboardService,
        lens: PromoterLens,
        resolver: DashboardRuntimeResolver,
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        lookups: LookupQueries,
        lookup: DashboardEndUserSearch,
        renderer: TemplateDryRenderer,
        runtime: DashboardRuntime,
        transformer: WebDashboardTransformer,
        runtimeConfig: DashboardRuntimeConfig,
        executorConfig: ExecutorConfig,
        scope: WebSurfaceConfiguration.ExecutionCoroutineScope,
        metadataTransactionManager: PlatformTransactionManager,
        metrics: DashboardMetrics,
    ): DashboardMcpRuntime {
        val search = DashboardMcpSearch(dashboards, lens, lookup)
        val residual = AtomicInteger()
        metrics.bindTestResidual(residual)
        val tests =
            DashboardTestRun(
                dashboards,
                lens,
                resolver,
                DashboardTestPins(pipelines, PipelineDeserializer(), templates),
                lookups,
                EndUserReadings(renderer),
                runtime,
                transformer,
                runtimeConfig,
                executorConfig,
                scope,
                metadataTransactionManager,
                residual,
            )
        return object : DashboardMcpRuntime {
            override suspend fun search(
                ctx: McpToolContext,
                id: UUID,
                term: String?,
            ): Any = search.search(ctx, id, term)

            override suspend fun testRun(
                ctx: McpToolContext,
                id: UUID,
                endUserId: Any?,
                selections: String?,
                cancellation: DashboardTestCancellationRegistry.Handle,
            ): Any = tests.run(ctx, id, endUserId, selections, cancellation)
        }
    }
}
