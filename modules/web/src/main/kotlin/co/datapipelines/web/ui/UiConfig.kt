package co.datapipelines.web.ui

import co.datapipelines.auth.UserRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.web.ui.site.SiteDemoData
import org.springframework.boot.autoconfigure.web.WebProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.webmvc.autoconfigure.error.DefaultErrorViewResolver
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository

/**
 * UI configuration — enables [UiProperties] property binding and declares the UI
 * collaborators explicitly (015, module-structure.md §8.4).
 * Thymeleaf is auto-configured by Spring Boot; the `error/` templates
 * in `templates/error/` are picked up by [org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration].
 *
 * One bean per UI collaborator, the DomainConfiguration shape (015 / module-structure §8.4): the
 * count grows with the screens, not with any complexity here — hence the function-count
 * suppression. The 20th arrived at the 348 merge: L3b's dashboards model and #348's workspace
 * model each added one.
 */
@Suppress("TooManyFunctions")
@Configuration
@EnableConfigurationProperties(UiProperties::class)
class UiConfig {
    @Bean
    fun oidcRegistrations(repository: ClientRegistrationRepository): OidcRegistrations = OidcRegistrations(repository)

    /**
     * #782: the browser-shaped CSRF refusal's resolver — first claimant of error renderings
     * carrying the stash (see [CsrfErrorPageResolver]); method-level `@Order` is what Boot's
     * `errorViewResolvers.orderedStream()` sorts on.
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    fun csrfErrorPageResolver(uiProperties: UiProperties): CsrfErrorPageResolver = CsrfErrorPageResolver(uiProperties)

    /** Boot backs off its conventional resolver when any custom ErrorViewResolver exists. */
    @Bean
    fun conventionErrorViewResolver(
        applicationContext: ApplicationContext,
        webProperties: WebProperties,
    ): DefaultErrorViewResolver = DefaultErrorViewResolver(applicationContext, webProperties.resources)

    /** Bean name pinned: it is the name the scanned stereotype carried (see [ThemeResolver]). */
    @Bean(name = ["uiThemeResolver"])
    fun themeResolver(
        userRepository: UserRepository,
        uiProperties: UiProperties,
    ): ThemeResolver = ThemeResolver(userRepository, uiProperties)

    /** 033: the memoized in-product spec set (renders once at startup; see [DocsCatalog]). */
    @Bean
    fun docsCatalog(): DocsCatalog = DocsCatalog(javaClass.classLoader)

    /**
     * 116: the demo-data page's facts — the three vendored sample-data manifests, parsed
     * once at startup and failing fast when one is missing or unparsable (see [SiteDemoData]).
     */
    @Bean
    fun siteDemoData(): SiteDemoData = SiteDemoData(javaClass.classLoader)

    /**
     * 091: the API-key table's row model, shared by the page and BOTH partial responses —
     * the post-create refresh and the rows a revoke swaps in (see [ApiKeyRows]).
     */
    @Bean
    fun apiKeyRows(
        bindings: co.datapipelines.application.endpoints.EndpointKeyBindingRepository,
        // L5 — a `dashboard` key's folders read from their own table.
        dashboardBindings: co.datapipelines.application.dashboards.DashboardKeyBindingRepository,
    ): ApiKeyRows = ApiKeyRows(bindings, dashboardBindings)

    /** 047: the templates screen's one model, shared by the page and the partial controllers. */
    @Bean
    fun templateBrowseModel(
        templates: co.datapipelines.templates.TemplateService,
        // 194d — the COMPOSED reverse arrow: the screen's in-use counts cover parameter sets
        // too (the record's §8.4).
        usage: co.datapipelines.application.templates.TemplateUsage,
        executions: co.datapipelines.executor.ExecutionRepository,
        actorNames: ActorNames,
    ): TemplateBrowseModel = TemplateBrowseModel(templates, usage, executions, actorNames)

    /** 089 §A: the LAKE datasource detail's read-only tree model — stateless, one shared instance. */
    @Bean
    fun lakeTableBrowseModel(): LakeTableBrowseModel = LakeTableBrowseModel()

    /** 162 (#156): the Tables view's schemas→tables→columns tree model, every other dialect. */
    @Bean
    fun datasourceSchemaTreeBrowseModel(introspector: co.datapipelines.datasources.SchemaIntrospector): DatasourceSchemaTreeBrowseModel =
        DatasourceSchemaTreeBrowseModel(introspector)

    /** 079 §A, #554: the resource browser's per-family header counts, read on every shell render (#574, see [NavCounts]). */
    @Bean
    fun navCounts(
        pipelines: co.datapipelines.pipeline.PipelineRepository,
        templates: TemplateRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
        designs: co.datapipelines.application.pages.DesignBrowser,
    ): NavCounts =
        NavCounts(
            mapOf(
                co.datapipelines.pipeline.NavigationFamily.PIPELINES to { pipelines.countAll(it) },
                co.datapipelines.pipeline.NavigationFamily.TEMPLATES to { templates.count(it) },
                co.datapipelines.pipeline.NavigationFamily.DASHBOARDS to { dashboards.countAll(it) },
                co.datapipelines.pipeline.NavigationFamily.VISUALIZATIONS to { visualizations.countAll(it) },
                co.datapipelines.pipeline.NavigationFamily.PARAMETER_SETS to { parameterSets.countAll(it) },
                co.datapipelines.pipeline.NavigationFamily.PAGES to { designs.count(it) },
            ),
        )

    /** #553: one authorization-scoped inventory model for every family overview. */
    @Bean
    fun familyInventory(
        pipelines: co.datapipelines.pipeline.PipelineRepository,
        templates: TemplateRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
    ): FamilyInventory = FamilyInventory(pipelines, templates, dashboards, visualizations, parameterSets)

    /** #556: the overviews' Recently updated lists — one adapter per family that has one. */
    @Bean
    fun familyRecent(
        pipelines: co.datapipelines.pipeline.PipelineRepository,
        templates: TemplateRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
    ): FamilyRecent = FamilyRecent(pipelines, templates, dashboards, visualizations, parameterSets)

    /** #585: the API home's two reads — the console's endpoints behind the lens, the Keys page's keys. */
    @Bean
    fun apiHomeReads(
        publishing: co.datapipelines.application.endpoints.EndpointPublishService,
        pipelineNames: PipelineNames,
        apiKeys: co.datapipelines.auth.ApiKeyRepository,
        lens: co.datapipelines.application.lens.PromoterLens,
    ): ApiHomeReads = ApiHomeReads(publishing, pipelineNames, apiKeys, lens)

    /** #585: the MCP connection card's model, stamped by the API console and the API home alike. */
    @Bean
    fun mcpConnectionCard(authProperties: co.datapipelines.auth.AuthProperties): McpConnectionCard = McpConnectionCard(authProperties)

    /** 106: the version/execution actor lookup both explorer details render. */
    @Bean
    fun actorNames(jdbc: org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate): ActorNames = ActorNames(jdbc)

    /** 106: per-version run counts for the acting column's Versions tab. */
    @Bean
    fun pipelineRunStats(jdbc: org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate): PipelineRunStats =
        PipelineRunStats(jdbc)

    /**
     * 097 §A: the datasources screen's one model, shared by the page and the partial
     * controllers — the projection this screen had been building twice (see
     * [DatasourceBrowseModel]).
     */
    @Bean
    fun datasourceBrowseModel(datasources: co.datapipelines.datasources.DatasourceRegistry): DatasourceBrowseModel =
        DatasourceBrowseModel(datasources)

    /**
     * 097 §B: the execution-history screen's one model, shared by the page and the partial —
     * which is what let `/executions` render its first fragment instead of a spinner.
     */
    @Bean
    fun executionHistoryBrowseModel(
        executions: co.datapipelines.executor.ExecutionRepository,
        pipelineNames: PipelineNames,
        pipelines: co.datapipelines.pipeline.PipelineRepository,
        actorNames: ActorNames,
        results: co.datapipelines.executor.ExecutionResults,
    ): ExecutionHistoryBrowseModel = ExecutionHistoryBrowseModel(executions, pipelineNames, pipelines, actorNames, results)

    /** 097 §C: the admin user table's row model, shared by the page and the partial. */
    @Bean
    fun adminUsersBrowseModel(users: co.datapipelines.auth.UserService): AdminUsersBrowseModel = AdminUsersBrowseModel(users)

    /** #10 L3b: the dashboards screens' one model, shared by the page controller and the partials. */
    @Bean
    fun dashboardBrowseModel(
        dashboards: co.datapipelines.visualization.DashboardService,
        runtime: co.datapipelines.web.dashboards.runtime.DashboardRuntime,
        pipelines: co.datapipelines.visualization.PipelineReleaseFacts,
        sets: co.datapipelines.visualization.ParameterSetFacts,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        apiKeys: co.datapipelines.auth.ApiKeyRepository,
        dashboardBindings: co.datapipelines.application.dashboards.DashboardKeyBindingRepository,
    ): DashboardBrowseModel = DashboardBrowseModel(dashboards, runtime, pipelines, sets, visualizations.pins, apiKeys, dashboardBindings)

    /** #374: the Parameter Sets screens' browse model — the rail tree's levels and the catalog's flat list. */
    @Bean
    fun parameterSetsBrowseModel(sets: co.datapipelines.parameters.ParameterSetService): ParameterSetsBrowseModel =
        ParameterSetsBrowseModel(sets)

    /** #376: the Parameter Sets workspace's History tab — the page's first page and its pager partial, one model. */
    @Bean
    fun parameterSetEvaluationsBrowseModel(
        sets: co.datapipelines.parameters.ParameterSetService,
        evaluations: co.datapipelines.parameters.ParameterEvaluationRepository,
    ): ParameterSetEvaluationsBrowseModel = ParameterSetEvaluationsBrowseModel(sets, evaluations)

    /** #374: the canonical Parameter Sets workspace page's version-resolution model. */
    @Bean
    fun parameterSetsWorkspaceModel(sets: co.datapipelines.parameters.ParameterSetService): ParameterSetsWorkspaceModel =
        ParameterSetsWorkspaceModel(sets)

    /**
     * 161: the shell search palette's one model (#155) — pipelines, templates and executions,
     * each group read through the query the group's own screen already answers with.
     */
    @Bean
    fun searchBrowseModel(
        pipelines: co.datapipelines.pipeline.PipelineService,
        templates: co.datapipelines.templates.TemplateService,
        executions: co.datapipelines.executor.ExecutionRepository,
        pipelineNames: PipelineNames,
        lens: co.datapipelines.application.lens.PromoterLens,
    ): SearchBrowseModel = SearchBrowseModel(pipelines, templates, executions, pipelineNames, lens)

    /** #348: the canonical pipeline workspace read page's version-resolution model. */
    @Bean
    fun pipelineWorkspaceModel(pipelines: co.datapipelines.pipeline.PipelineService): PipelineWorkspaceModel =
        PipelineWorkspaceModel(pipelines)

    /** #398: the canonical template workspace read page's version-resolution model. */
    @Bean
    fun templateWorkspaceModel(
        reads: co.datapipelines.templates.TemplateService,
        usage: co.datapipelines.application.templates.TemplateUsage,
        actors: ActorNames,
    ): TemplateWorkspaceModel = TemplateWorkspaceModel(reads, usage, actors)

    /** #400: the canonical dashboard workspace read page's version-resolution model. */
    @Bean
    fun dashboardWorkspaceModel(dashboards: co.datapipelines.visualization.DashboardService): DashboardWorkspaceModel =
        DashboardWorkspaceModel(dashboards)

    /** #400: the dashboard lifecycle dialogs' facts — the same dependency reads the release guard runs. */
    @Bean
    fun dashboardLifecycleDialogModel(
        dashboards: co.datapipelines.visualization.DashboardService,
        pipelines: co.datapipelines.visualization.PipelineReleaseFacts,
        sets: co.datapipelines.visualization.ParameterSetFacts,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        actorNames: ActorNames,
        authoring: co.datapipelines.pipeline.AuthoringGuard,
    ): DashboardLifecycleDialogModel =
        DashboardLifecycleDialogModel(dashboards, pipelines, sets, visualizations.pins, actorNames, authoring)

    /** #399: the Visualizations screens' browse model — the rail tree's levels, its search and the catalog. */
    @Bean
    fun visualizationBrowseModel(visualizations: co.datapipelines.visualization.VisualizationService): VisualizationBrowseModel =
        VisualizationBrowseModel(visualizations)

    /** #399: the canonical visualization workspace page's version-resolution model. */
    @Bean
    fun visualizationWorkspaceModel(visualizations: co.datapipelines.visualization.VisualizationService): VisualizationWorkspaceModel =
        VisualizationWorkspaceModel(visualizations)

    /**
     * #399: the visualization workspace's read tabs — the Preview evaluates cases through the SAME
     * [co.datapipelines.visualization.PreviewCaseEvaluator] the capability preview builds over the fixture port.
     */
    @Bean
    fun visualizationTabModel(
        visualizations: co.datapipelines.visualization.VisualizationService,
        workspace: VisualizationWorkspaceModel,
        fixtures: co.datapipelines.visualization.TestFixtureEvaluator,
        sessions: co.datapipelines.visualization.VisualizationTestSessionService,
        dashboards: co.datapipelines.visualization.DashboardService,
        templateStatuses: co.datapipelines.pipeline.TemplateVersionStatuses,
    ): VisualizationTabModel =
        VisualizationTabModel(
            visualizations,
            workspace,
            co.datapipelines.visualization.PreviewCaseEvaluator(fixtures),
            sessions,
            dashboards,
            templateStatuses,
        )

    /** #399: the visualization lifecycle dialogs' facts — the same reads the service's guards and the release gate make. */
    @Bean
    @Suppress("LongParameterList") // one collaborator per guard the dialogs pre-read
    fun visualizationLifecycleDialogModel(
        visualizations: co.datapipelines.visualization.VisualizationService,
        dashboards: co.datapipelines.visualization.DashboardService,
        evidence: co.datapipelines.visualization.ReleaseEvidence,
        actorNames: ActorNames,
        authoring: co.datapipelines.pipeline.AuthoringGuard,
    ): VisualizationLifecycleDialogModel = VisualizationLifecycleDialogModel(visualizations, dashboards, evidence, actorNames, authoring)

    /** 067: the pipelines screen's one model, shared by the page and the partial controllers. */
    @Bean
    @Suppress("LongParameterList") // one collaborator per read the screen's fragments make
    fun pipelineBrowseModel(
        pipelines: co.datapipelines.pipeline.PipelineService,
        repository: co.datapipelines.pipeline.PipelineRepository,
        executions: co.datapipelines.executor.ExecutionRepository,
        endpoints: co.datapipelines.application.endpoints.PublishedEndpointRepository,
        datasources: co.datapipelines.pipeline.DatasourceRegistry,
        actorNames: ActorNames,
        runStats: PipelineRunStats,
        schedules: co.datapipelines.scheduler.ScheduleService,
        // #320 — the dashboards that pin a release; the Usage tab lists what the discard would be refused over.
        dashboards: co.datapipelines.pipeline.PipelineVersionConsumers,
    ): PipelineBrowseModel =
        PipelineBrowseModel(
            pipelines,
            repository,
            executions,
            endpoints,
            datasources,
            actorNames,
            runStats,
            schedules,
            dashboards,
        )

    /** 102: the lifecycle dialogs' facts — the same scans the services' own guards read. */
    @Bean
    @Suppress("LongParameterList") // one collaborator per §4.3d fact, exactly like the browse models
    fun pipelineLifecycleDialogModel(
        repository: co.datapipelines.pipeline.PipelineRepository,
        templates: co.datapipelines.pipeline.TemplateVersionStatuses,
        exclusiveTemplates: co.datapipelines.pipeline.ExclusiveDraftTemplates,
        runStats: PipelineRunStats,
        actorNames: ActorNames,
        authoring: co.datapipelines.pipeline.AuthoringGuard,
        usage: co.datapipelines.templates.TemplateUsageService,
        // 7e — the release dialog's needs-review rows read the SAME port the release warning does.
        reviewMarks: co.datapipelines.pipeline.TemplateReviewMarks,
        // #273 — the discard dialog's schedules evidence, the Usage tab's by-target read.
        schedules: co.datapipelines.scheduler.ScheduleService,
        // #320 — the dashboards that pin a release, the port the service's discard guard asks.
        dashboards: co.datapipelines.pipeline.PipelineVersionConsumers,
        // #786 B.4 — the live API versions and schedules that pin a version: the guard's two new ports.
        endpointVersions: co.datapipelines.pipeline.EndpointVersionConsumers,
        scheduleConsumers: co.datapipelines.pipeline.ScheduleConsumers,
        pages: co.datapipelines.pipeline.PipelinePageReferences,
    ): PipelineLifecycleDialogModel =
        PipelineLifecycleDialogModel(
            repository,
            templates,
            exclusiveTemplates,
            runStats,
            actorNames,
            authoring,
            usage,
            reviewMarks,
            co.datapipelines.pipeline.PipelineDeserializer(),
            schedules,
            dashboards,
            endpointVersions,
            scheduleConsumers,
            pages,
        )

    /** #786 B.3: the API versions page and its dialogs, over the services the REST routes call. */
    @Bean
    @Suppress("LongParameterList") // the page model's collaborators, one per concern
    fun endpointVersionsPageModel(
        publishing: co.datapipelines.application.endpoints.EndpointPublishService,
        versions: co.datapipelines.application.endpoints.EndpointVersionService,
        bindings: co.datapipelines.application.endpoints.EndpointKeyBindingRepository,
        apiKeys: co.datapipelines.auth.ApiKeyRepository,
        pipelines: co.datapipelines.pipeline.PipelineRepository,
        pins: co.datapipelines.application.endpoints.EndpointPinValidator,
        authoring: co.datapipelines.pipeline.AuthoringGuard,
        coordinator: co.datapipelines.web.release.ReleaseCoordinator,
    ): EndpointVersionsPageModel =
        EndpointVersionsPageModel(publishing, versions, bindings, apiKeys, pipelines, pins, authoring, coordinator)

    /** 102: the template twin of [pipelineLifecycleDialogModel]. */
    @Bean
    fun templateLifecycleDialogModel(
        templates: TemplateRepository,
        // #320 — the SAME composed reverse arrow the release service's guards refuse with.
        usage: co.datapipelines.application.templates.TemplateUsage,
        actorNames: ActorNames,
        authoring: co.datapipelines.pipeline.AuthoringGuard,
    ): TemplateLifecycleDialogModel = TemplateLifecycleDialogModel(templates, usage, actorNames, authoring)

    /** #876 §F.3: the parameter-set release dialog's root facts (the plan is [releasePreviews]'s). */
    @Bean
    fun parameterSetLifecycleDialogModel(
        sets: co.datapipelines.parameters.ParameterSetService,
        actorNames: ActorNames,
    ): ParameterSetLifecycleDialogModel = ParameterSetLifecycleDialogModel(sets, actorNames)

    /**
     * #876 §F.2: the release dialogs' planning read — the session plan and its datasource prerequisites from ONE
     * read-only planning transaction, the read every release dialog GET renders (never the interactive tree route).
     */
    @Bean
    fun releasePreviews(
        planning: co.datapipelines.application.dependencies.ReleasePlanningWalk,
        bounds: co.datapipelines.pipeline.release.ReleaseBounds,
    ): ReleasePreviews = ReleasePreviews(planning, bounds)

    /**
     * #407 — the release flash's one-shot, session-held cascade names, shared by the
     * lifecycle dialog's release POST (the hold) and [ReleaseFlashAdvice] (the consume).
     */
    @Bean
    fun releaseFlash(): ReleaseFlash = ReleaseFlash()

    /** #523 (§F) — the promotion page's held result: the press holds it, the next GET of the same session takes it. */
    @Bean
    fun promotionRunFlash(): PromotionRunFlash = PromotionRunFlash()
}
