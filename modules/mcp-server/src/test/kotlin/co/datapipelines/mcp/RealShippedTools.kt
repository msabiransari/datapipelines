package co.datapipelines.mcp

import co.datapipelines.application.ExecutionLauncher
import co.datapipelines.application.endpoints.EndpointPublishService
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.SchemaIntrospector
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import io.mockk.every
import io.mockk.mockk
import org.springframework.beans.factory.ObjectProvider
import org.springframework.core.env.StandardEnvironment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/**
 * The REAL `mcpTools` `@Bean` method's output, with mocked collaborators (033/C2).
 *
 * Every pre-033 test fixture hand-rebuilt the tool list next to the autoconfiguration and
 * claimed to match it — a claim, not a constraint: a 19th tool added to the bean left each
 * fixture's copy (and every guard asserting against it) silently stale. Tests that need the
 * shipped tool list call THIS, so the bean method itself is the only list under test.
 *
 * #1245: the parameters are the collaborators a test drives THROUGH a tool of that list — the
 * deployment's [org] among them, whose wiring into the bean is itself under test.
 */
fun realShippedTools(
    org: OrgContext = OrgContext.DEFAULTS,
    pipelines: PipelineRepository = mockk<PipelineRepository>(),
    templates: TemplateRepository = mockk<TemplateRepository>(),
    templateEngines: WorkspaceTemplateEngines = mockk<WorkspaceTemplateEngines>(),
    datasources: DatasourceRegistry = mockk<DatasourceRegistry>(),
): List<McpTool> {
    val executionRunner = mockk<ObjectProvider<McpExecutionRunner>>()
    every { executionRunner.getIfAvailable() } returns null
    val launcher = mockk<ObjectProvider<ExecutionLauncher>>()
    every { launcher.getIfAvailable() } returns null
    return McpServerAutoConfiguration().mcpTools(
        pipelines = pipelines,
        pipelineService = McpFixtures.pipelineService(pipelines),
        templates = templates,
        datasources = datasources,
        introspector = mockk<SchemaIntrospector>(),
        executions = mockk<ExecutionRepository>(),
        executor = mockk<PipelineExecutor>(),
        results = ownedResults(mockk()),
        resultUrls = ResultUrlFactory { "https://dp.test/api/v1/executions/$it/result" },
        executorConfig = ExecutorConfig(),
        templateValidator = mockk<TemplateValidator>(),
        templateEngines = templateEngines,
        environment = StandardEnvironment(),
        executionRunner = executionRunner,
        launcher = launcher,
        endpointPublishService = mockk<EndpointPublishService>(),
        lakeTableRegistryService = mockk<co.datapipelines.application.datasources.LakeTableRegistryService>(),
        cancellationService = mockk<co.datapipelines.executor.ExecutionCancellationService>(),
        mcpCallAudit = mockk<co.datapipelines.application.mcp.McpCallAudit>(),
        // 139 — the entry-point checks' audit reader; a bare mock jdbc is fine, the tools
        // under these tests never reach the queries.
        jdbc = NamedParameterJdbcTemplate(mockk<javax.sql.DataSource>()),
        auditSink = mockk<co.datapipelines.auth.AuditEventSink>(),
        org = org,
        semanticsService = mockk<co.datapipelines.application.semantics.SemanticsService>(),
        factEnrichment = co.datapipelines.application.semantics.FactEnrichment.NONE,
        checkRunner = mockk<co.datapipelines.application.checks.PipelineCheckRunner>(),
        // #194 lane D — the parameter-set tools' collaborators; the tools under these tests
        // never reach them (a bare mock is the pattern this fixture already uses).
        parameterSets = mockk<co.datapipelines.parameters.ParameterSetService>(),
        parameterSetRepository = mockk<co.datapipelines.parameters.ParameterSetRepository>(),
        parameterEvaluator = mockk<co.datapipelines.parameters.ParameterEvaluator>(),
        parametersProperties = co.datapipelines.parameters.ParametersProperties(),
        lens = McpFixtures.EVERYTHING_LENS,
        templateService = McpFixtures.templateService(mockk<TemplateRepository>()),
        templateEvaluateService = mockk<co.datapipelines.application.templates.TemplateEvaluateService>(),
        templateDrafts = mockk<co.datapipelines.templates.TemplateDraftService>(),
        // 242a — the docs tools' set, passed as the deferred provider the bean now takes (the
        // 056/D6 pattern); the tools-only callers never resolve it, so a minimal set here
        // keeps this fixture acyclic with DocSetTestSupport.
        docSet =
            mockk<ObjectProvider<co.datapipelines.mcp.docs.DocSetSource>>().also { provider ->
                every { provider.getObject() } returns
                    co.datapipelines.mcp.docs
                        .DocSetSource { DocSetTestSupport.minimalDocSet() }
            },
        // #10 L1b — the visualization/dashboard tools' collaborators; the tools under these tests never reach them.
        visualizationService = mockk<co.datapipelines.visualization.VisualizationService>(),
        dashboardService = mockk<co.datapipelines.visualization.DashboardService>(),
        visualizationReader = co.datapipelines.visualization.VisualizationReader(),
        dashboardReader = co.datapipelines.visualization.DashboardReader(),
        pipelineReleaseFacts = co.datapipelines.visualization.PipelineReleaseFacts { _, _ -> null },
        dashboardRefreshHistory = mockk<co.datapipelines.visualization.DashboardRefreshHistory>(),
        // #353 — the two test-session tools' collaborators; never reached by these callers.
        visualizationTestSessions = mockk<co.datapipelines.visualization.VisualizationTestSessionService>(),
        visualizationTestLinks = co.datapipelines.visualization.TestSessionLinks(null),
        // #877 §C — the ONE TemplateUsage bean the tools take; the tools under these tests never reach it.
        usage = mockk<co.datapipelines.application.templates.TemplateUsage>(),
        bodyDecoder = mockk { every { getIfAvailable(any()) } returns StructuredBodyDecoder() },
    )
}
