package co.datapipelines.mcp

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.SchemaIntrospector
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.WorkspaceTemplateEngines
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import io.modelcontextprotocol.server.McpStatelessSyncServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.web.servlet.ServletRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The wiring `McpAuthFilterTest` cannot see.
 *
 * That test drives the filter with a **pre-populated** `SecurityContext`, so it proves the filter's
 * logic and nothing about whether the running application ever populates one first. The
 * load-bearing facts live in the registration beans: the filter runs **after** the Spring Security
 * chain (order), it runs on `/mcp` **only** (url pattern), and the servlet is registered against a
 * server that has already installed its request handler. A wrong order here would make every MCP
 * request look unauthenticated; a wrong pattern would put an auth gate on unrelated endpoints.
 */
class McpServerAutoConfigurationTest {
    private val runner =
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(McpServerAutoConfiguration::class.java))
            .withUserConfiguration(EngineStubs::class.java)

    @Test
    fun `the filter is registered on mcp only, after the security chain`() {
        runner.run { context ->
            @Suppress("UNCHECKED_CAST")
            val registration = context.getBean(FilterRegistrationBean::class.java) as FilterRegistrationBean<McpAuthFilter>

            assertAll(
                { registration.urlPatterns shouldContainExactly listOf(McpServerFactory.ENDPOINT) },
                { (registration.order > SecurityFilterProperties.DEFAULT_FILTER_ORDER) shouldBe true },
                { registration.filter.shouldNotBeNull()::class shouldBe McpAuthFilter::class },
            )
        }
    }

    @Test
    fun `the transport servlet is mapped at mcp and the server installed its handler`() {
        runner.run { context ->
            @Suppress("UNCHECKED_CAST")
            val servlet =
                context.getBean(ServletRegistrationBean::class.java) as ServletRegistrationBean<DashboardMcpServlet>

            assertAll(
                { servlet.urlMappings shouldContainExactly listOf(McpServerFactory.ENDPOINT) },
                { context.getBean(McpStatelessSyncServer::class.java).listTools().size shouldBe McpToolCatalog.NAMES.size },
                { context.getBean(McpToolDispatcher::class.java).toolNames().size shouldBe McpToolCatalog.NAMES.size },
            )
        }
    }

    @Test
    fun `the whole surface stays out of a context that has no executor`() {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(McpServerAutoConfiguration::class.java))
            .run { context ->
                context.getBeanProvider(McpToolDispatcher::class.java).ifAvailable shouldBe null
            }
    }

    /**
     * 780 — the script budgets the manual's `scripts-evaluation` quotes are the WIRED ones:
     * the stub supplies non-defaults (1234/7/65/99) and the rendered document carries exactly
     * them, proving the `ScriptDocValues` bean flows through `DocContext.of` into the prose.
     * A render that fell back to `DocContext.DEFAULTS` (100000/4/64/100) is red here — which
     * is the guard a golden under the defaults cannot be (a planted literal renders
     * identically when the default equals the literal).
     */
    @Test
    fun `the rendered scripts-evaluation carries the wired script budgets, not the defaults`() {
        runner.run { context ->
            val markdown =
                context
                    .getBean(co.datapipelines.mcp.docs.DocRenderer::class.java)
                    .render()
                    .get("scripts-evaluation")
                    .markdown
            // the renderer re-wraps prose to its own width; compare on one line (DocSetStructureTest's pattern)
            val oneLine = markdown.replace(Regex("\\s+"), " ")
            assertAll(
                { oneLine shouldContain "(`1234` rows) before any evaluation" },
                { oneLine shouldContain "At most `7` evaluations run at once" },
                { oneLine shouldContain "at most `65` are admitted in total" },
                { oneLine shouldContain "(default `99`)" },
                { oneLine shouldNotContain "100000" },
            )
        }
    }

    /** The collaborator beans `app` supplies; mocked, since none of them is under test here. */
    @Configuration(proxyBeanMethods = false)
    internal class EngineStubs {
        @Bean
        fun docSetSource(renderer: co.datapipelines.mcp.docs.DocRenderer): co.datapipelines.mcp.docs.DocSetSource =
            co.datapipelines.mcp.docs
                .DocSetSource { renderer.render() }

        @Bean fun pipelines(): PipelineRepository = mockk()

        // #1245 — the deployment's org tier, `web`'s OrgConfiguration in the assembled application.
        @Bean fun orgContext(): co.datapipelines.pipeline.OrgContext = co.datapipelines.pipeline.OrgContext.DEFAULTS

        @Bean fun templates(): TemplateRepository = mockk()

        @Bean fun datasources(): DatasourceRegistry = mockk()

        // 068: the shared registration path `web`'s DomainConfiguration declares in the
        // assembled application. Mocked here like every other collaborator.
        @Bean fun datasourceCreateService(): co.datapipelines.application.datasources.DatasourceCreateService = mockk()

        // 074 — the publish service the endpoints_* tools call.
        @Bean fun endpointPublishService(): co.datapipelines.application.endpoints.EndpointPublishService = mockk()

        // 089 §A — the shared lake-table registry `web`'s DomainConfiguration declares in the
        // assembled application; the lake_tables_* tools take it.
        @Bean fun lakeTableRegistryService(): co.datapipelines.application.datasources.LakeTableRegistryService = mockk()

        // 118 — the learned semantic layer's service and enrichment, declared by `web`'s
        // SemanticsConfiguration in the assembled application.
        @Bean fun semanticsService(): co.datapipelines.application.semantics.SemanticsService = mockk()

        @Bean fun factEnrichment(): co.datapipelines.application.semantics.FactEnrichment =
            co.datapipelines.application.semantics.FactEnrichment.NONE

        // 140 — the check runner `web`'s ChecksConfiguration declares in the assembled
        // application; pipelines_run_checks takes it.
        @Bean fun checkRunner(): co.datapipelines.application.checks.PipelineCheckRunner = mockk()

        // #194 lane D — the parameter-set tools' collaborators (declared by `web`'s
        // ParametersConfiguration in the assembled application). Mocked like every other one.
        @Bean fun parameterSetService(): co.datapipelines.parameters.ParameterSetService = mockk()

        @Bean fun parameterSetRepository(): co.datapipelines.parameters.ParameterSetRepository = mockk()

        @Bean fun parameterEvaluator(): co.datapipelines.parameters.ParameterEvaluator = mockk()

        @Bean fun parametersProperties() = co.datapipelines.parameters.ParametersProperties()

        // #10 L1b — the visualization and dashboard tools' collaborators (declared by `web`'s
        // VisualizationConfiguration in the assembled application). Mocked like every other one.
        @Bean fun visualizationService(): co.datapipelines.visualization.VisualizationService = mockk()

        @Bean fun dashboardService(): co.datapipelines.visualization.DashboardService = mockk()

        @Bean fun visualizationReader() = co.datapipelines.visualization.VisualizationReader()

        @Bean fun dashboardReader() = co.datapipelines.visualization.DashboardReader()

        @Bean fun pipelineReleaseFacts(): co.datapipelines.visualization.PipelineReleaseFacts = mockk()

        @Bean fun dashboardRefreshHistory(): co.datapipelines.visualization.DashboardRefreshHistory = mockk()

        // #353 — the test-session tools' collaborators (declared by `web` in the assembled application).
        @Bean fun visualizationTestSessions(): co.datapipelines.visualization.VisualizationTestSessionService = mockk()

        @Bean fun visualizationTestLinks() = co.datapipelines.visualization.TestSessionLinks(null)

        @Bean fun mcpToolLearnings(): co.datapipelines.application.mcp.McpToolLearnings = mockk()

        @Bean fun schemaIntrospector(): SchemaIntrospector = mockk()

        @Bean fun executions(): ExecutionRepository = mockk()

        @Bean fun events(): ExecutionEventRepository = mockk()

        @Bean fun executor(): PipelineExecutor = mockk()

        @Bean fun executionResults(): ExecutionResults = mockk()

        @Bean fun resultUrls(): ResultUrlFactory = ResultUrlFactory { "https://dp.test/api/v1/executions/$it/result" }

        @Bean fun executorConfig(): ExecutorConfig = ExecutorConfig()

        // 780 — the script numbers the served manual's `scripts-evaluation` quotes. NON-default
        // on purpose: the wiring test above asserts the rendered prose carries exactly these,
        // so a docSet that fell back to DocContext.DEFAULTS (100000/4/64/100) is red.
        @Bean fun scriptDocValues(): co.datapipelines.mcp.docs.ScriptDocValues =
            co.datapipelines.mcp.docs
                .ScriptDocValues(maxInputRows = 1234, poolSize = 7, poolQueue = 65, maxDepth = 99)

        // 242a — the served manual's §13 port (`web`'s DocsConfiguration declares the real
        // implementation in the assembled application). The set renders from the packaged
        // resources and the fixture rows.
        @Bean fun docErrorCatalog(): co.datapipelines.mcp.docs.DocErrorCatalog = DocSetTestSupport.FixtureDocErrorCatalog()

        @Bean fun pipelineValidator(): PipelineValidator = mockk()

        // 056: the pipeline tools take the SERVICE, which `web`'s PipelineLifecycleConfiguration
        // declares in the assembled application. Mocked here like every other collaborator —
        // this suite is about the registration beans, not about what a tool does.
        @Bean fun pipelineService(): co.datapipelines.pipeline.PipelineService = mockk()

        // 178 — the promoter lens port (`web` declares the real bean) and the template read façade.
        @Bean fun promoterLens(): co.datapipelines.application.lens.PromoterLens = McpFixtures.EVERYTHING_LENS

        @Bean fun templateService(): co.datapipelines.templates.TemplateService = mockk()

        // 7b — the evaluate tool's collaborator (declared by web's EngineConfiguration in the
        // assembled application). Mocked like every other collaborator.
        @Bean fun templateEvaluateService(): co.datapipelines.application.templates.TemplateEvaluateService = mockk()

        @Bean fun templateValidator(): TemplateValidator = mockk()

        // 117/7e — the template draft write (declared by web's TemplateLifecycleConfiguration in
        // the assembled application; it carries the citation store since 7e).
        @Bean fun templateDraftService(): co.datapipelines.templates.TemplateDraftService = mockk()

        @Bean fun workspaceTemplateEngines(): WorkspaceTemplateEngines = mockk()

        @Bean fun auditLogger(): AuditLogger = mockk(relaxed = true)

        // 107 — the cancellation service and the audit-join reader `executions_cancel` takes.
        // Mocking `mcpCallAudit` also keeps the autoconfiguration's @Bean (which needs the
        // metadata NamedParameterJdbcTemplate) out of this stub context via @ConditionalOnMissingBean.
        @Bean fun executionCancellationService(): co.datapipelines.executor.ExecutionCancellationService = mockk()

        @Bean fun mcpCallAudit(): co.datapipelines.application.mcp.McpCallAudit = mockk()

        // #877 §C — the ONE combined reverse arrow `web` declares; the tools take the bean, never build their own.
        @Bean fun templateUsage(): co.datapipelines.application.templates.TemplateUsage = mockk()

        // 139 — the entry-point checks read the audit log through this jdbc; `mcpTools`
        // now takes it directly (the same collaborator the mcpCallAudit bean wraps, which
        // this stub context keeps out the same way).
        @Bean fun jdbc(): org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate =
            mockk<org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate>(relaxed = true)

        @Bean fun authErrorWriter(): AuthErrorWriter = AuthErrorWriter(ObjectMapper())
    }
}
