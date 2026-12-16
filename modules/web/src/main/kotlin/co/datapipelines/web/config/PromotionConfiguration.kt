package co.datapipelines.web.config

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.web.pipelines.EndpointPromotion
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.pipelines.PromotableViews
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionReceiveService
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionSourceReads
import co.datapipelines.web.pipelines.PromotionStepPayloads
import co.datapipelines.web.pipelines.PromotionStoredReleases
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.templates.TemplateImportService
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * Promotion's beans (versioning §10) — the sender, the receiver and the credential-derived
 * client, wired explicitly like every other module here (module-structure §8.4: no component
 * scanning anywhere).
 *
 * The deployment's own posture is read once, here, off the `Environment`, through the
 * constants that own those keys ([DeploymentEnv] and [AuthoringGuard.CONFIG_KEY]) rather than
 * as fresh string literals. That is not tidiness: the env key has exactly ONE spelling in
 * production sources and `DeploymentNameBranchingGuardTest` pins it there. Promotion carries
 * the env label as DATA — the `source_env` a receiver records — and never branches on it,
 * which is the invariant that guard exists to protect. The 039 spelling
 * ([DeploymentEnv.LEGACY_ENV_KEY]) is resolved as that object's one-release alias, so a
 * deployment that has not yet renamed the variable keeps promoting under its own name.
 */
@Configuration
class PromotionConfiguration {
    @Bean
    // A DI factory's arity is the container's business: every parameter is a bean the inventory genuinely
    // needs (the receive-service bean's own suppression states the same for its factory).
    @Suppress("LongParameterList")
    fun promotionInventoryService(
        environment: Environment,
        workspaces: WorkspaceRepository,
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        datasources: DatasourceRegistry,
        // #194 lane D — the set arm of the inventory (§8.3).
        repository: co.datapipelines.parameters.ParameterSetRepository,
        // #10 L1c — the two transfer families' current releases.
        visualizations: co.datapipelines.visualization.VisualizationService,
        dashboards: co.datapipelines.visualization.DashboardService,
        // #523 — the stored-release read (`stored_releases`), the same reader the sender projects its source with.
        storedReleases: PromotionStoredReleases,
    ): PromotionInventoryService =
        PromotionInventoryService(
            workspaces,
            pipelines,
            templates,
            datasources,
            deploymentName(environment),
            authoringEnabled(environment),
            parameterSets = repository,
            visualizations,
            dashboards,
            storedReleases,
        )

    /**
     * P01a (#1290) — the ONE unified promotion & release family registry, assembled explicitly from the eight built-in
     * System declarations/providers (six portable + schedule/datasource local-only) plus any explicitly declared
     * extension contributions, validated 1-to-1 before map construction and checked against [FamilyRegistry].
     */
    @Bean
    @Suppress("LongParameterList") // composition root wiring the six built-in repositories and explicit extensions
    fun promotableFamilyRegistry(
        templates: TemplateRepository,
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
        pipelines: PipelineRepository,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        endpoints: co.datapipelines.application.endpoints.PublishedEndpointVersionRepository,
        transfer: co.datapipelines.visualization.ArtifactTransferService,
        graphRegistry: FamilyRegistry,
        extensionDeclarationsProvider: ObjectProvider<PromotableFamilyDescriptor>,
        extensionFamiliesProvider: ObjectProvider<PromotableFamily<*>>,
    ): PromotableFamilyRegistry {
        val extensionDeclarations = extensionDeclarationsProvider.orderedStream().toList()
        val extensionFamilies = extensionFamiliesProvider.orderedStream().toList()
        val declarations = BuiltInPromotableFamilies.ALL + extensionDeclarations
        val providers: List<PromotableFamily<*>> =
            listOf(
                TemplatePromotableFamily(templates),
                ParameterSetPromotableFamily(parameterSets, templates),
                PipelinePromotableFamily(pipelines, templates),
                VisualizationPromotableFamily(visualizations, templates, transfer),
                DashboardPromotableFamily(dashboards, templates, parameterSets, pipelines, visualizations, transfer),
                EndpointPromotableFamily(endpoints, pipelines),
            ) + BuiltInPromotableFamilies.localOnlyProviders() + extensionFamilies
        val graphDescriptors = graphRegistry.keys.mapNotNull { graphRegistry[it] }
        return PromotableFamilyRegistry.assemble(declarations, providers, graphDescriptors, requireBuiltIns = true)
    }

    /**
     * #523 (promotion-tree-walk R10, §A, §E) — the five grouped stored-release reads (level 2: and the API's, the
     * sixth): the target's `stored_releases` and the source projection the listing, the lens and the planner read. ONE
     * bean for both roles.
     */
    @Bean
    @Suppress("LongParameterList")
    fun promotionStoredReleases(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        endpoints: co.datapipelines.application.endpoints.PublishedEndpointVersionRepository,
        registry: PromotableFamilyRegistry,
    ): PromotionStoredReleases =
        PromotionStoredReleases(pipelines, templates, parameterSets, visualizations, dashboards, endpoints, registry)

    /**
     * The receiver. Its `TransactionTemplate` is built over the injected
     * **`PlatformTransactionManager`** — since 056 the explicitly declared
     * `metadataTransactionManager` (`app`'s `TransactionConfiguration`), the manager both
     * import services' `NamedParameterJdbcTemplate` writes through. Named here because §10.4's
     * all-or-nothing rule is only true if this is the right manager.
     *
     * **056 (R6) pointer:** when `PipelineService` lands, this demarcation moves onto it and
     * this bean should take the service instead of a transaction template.
     */
    @Bean
    // A DI factory's arity is the container's business, not a design smell: every parameter is a
    // bean this service genuinely needs, and collapsing them into a holder purely to satisfy the
    // rule would add a type that exists only to be counted.
    @Suppress("LongParameterList")
    fun promotionReceiveService(
        environment: Environment,
        inventory: PromotionInventoryService,
        // #523 — the five families' step ports (promotion-tree-walk R7).
        promotionStepFamilies: co.datapipelines.web.pipelines.PromotionStepFamilies,
        auditLogger: AuditLogger,
        transactionManager: PlatformTransactionManager,
        // #517 — the workspace writer guard the step's transaction acquires first.
        guard: co.datapipelines.pipeline.release.ReleaseMutationGuard,
        // #778 — the promotion-time lake check, run inside the step's transaction after the saves (slice D-E).
        lakeCheck: co.datapipelines.application.lake.LakePromotionCheck,
    ): PromotionReceiveService =
        PromotionReceiveService(
            inventory,
            promotionStepFamilies,
            auditLogger,
            TransactionTemplate(transactionManager),
            authoringEnabled(environment),
            guard,
            lakeCheck = lakeCheck,
        )

    /**
     * #523 (promotion-tree-walk R7) — one step port per promotion family (level 2: the API's too, through
     * [EndpointPromotion]), each over that family's own import code. The
     * pipeline port carries the 140 release-check gate (one shared runner); the set port the #302 validation.
     */
    @Bean
    @Suppress("LongParameterList")
    fun promotionStepFamilies(
        pipelineImportService: PipelineImportService,
        templateImportService: TemplateImportService,
        pipelines: co.datapipelines.pipeline.PipelineRepository,
        templates: co.datapipelines.templates.TemplateRepository,
        checkRunner: co.datapipelines.application.checks.PipelineCheckRunner,
        parameterSetPromotion: co.datapipelines.web.parameters.ParameterSetPromotion,
        parameterSets: co.datapipelines.parameters.ParameterSetService,
        parameterSetRepository: co.datapipelines.parameters.ParameterSetRepository,
        visualizationRepository: co.datapipelines.visualization.VisualizationRepository,
        visualizations: co.datapipelines.visualization.VisualizationService,
        dashboardRepository: co.datapipelines.visualization.DashboardRepository,
        dashboards: co.datapipelines.visualization.DashboardService,
        transfer: co.datapipelines.visualization.ArtifactTransferService,
        releaseRules: co.datapipelines.visualization.ArtifactImportReleaseRules,
        // level 2 — the API family's port, over the receiver-only import.
        endpointPromotion: EndpointPromotion,
        registry: PromotableFamilyRegistry,
    ): co.datapipelines.web.pipelines.PromotionStepFamilies {
        val builtInPorts =
            listOf(
                co.datapipelines.web.pipelines
                    .TemplateStepPort(templateImportService, templates),
                co.datapipelines.web.pipelines
                    .ParameterSetStepPort(parameterSetPromotion, parameterSets, parameterSetRepository),
                co.datapipelines.web.pipelines
                    .PipelineStepPort(pipelineImportService, pipelines, checkRunner),
                co.datapipelines.web.pipelines
                    .VisualizationStepPort(visualizationRepository, visualizations, transfer, releaseRules),
                co.datapipelines.web.pipelines
                    .DashboardStepPort(dashboardRepository, dashboards, transfer, releaseRules),
                endpointPromotion.stepPort(),
            )
        val builtInKeys = builtInPorts.mapTo(HashSet()) { it.family }
        val extensionPorts =
            registry.portable
                .filter { it.descriptor.key !in builtInKeys }
                .map {
                    co.datapipelines.web.pipelines.PromotionStepFamilies
                        .portFor(it)
                }
        return co.datapipelines.web.pipelines.PromotionStepFamilies(
            builtInPorts + extensionPorts,
            registry.portableKeys.toSet(),
        )
    }

    /**
     * #194 lane D — the sender's set payloads and the receiver's validation-and-landing, ONE
     * collaborator. The receiver's validation (#302, C36) rides [ParameterSetReceiveValidation]:
     * the SAME ports the save-time validator uses, with the batch's template payloads overlaying
     * the receiver's registry for the out-of-transaction probe. The org tier is THIS deployment's
     * (#1245), the production `parameterSetValidator` bean's wiring, copied exactly.
     */
    @Bean
    // A DI factory's arity is the container's business, not a design smell: every parameter is a
    // port the receive validation genuinely needs (the validator's five, plus the service).
    @Suppress("LongParameterList")
    fun parameterSetPromotion(
        repository: co.datapipelines.parameters.ParameterSetRepository,
        sets: co.datapipelines.parameters.ParameterSetService,
        templates: TemplateRepository,
        engines: co.datapipelines.templates.WorkspaceTemplateEngines,
        renderer: co.datapipelines.pipeline.TemplateDryRenderer,
        statuses: co.datapipelines.pipeline.TemplateVersionStatuses,
        datasources: co.datapipelines.pipeline.DatasourceRegistry,
        probe: co.datapipelines.parameters.SelectorProbe,
        config: co.datapipelines.parameters.ParametersConfig,
        templateValidator: co.datapipelines.templates.TemplateValidator,
        org: co.datapipelines.pipeline.OrgContext,
    ): co.datapipelines.web.parameters.ParameterSetPromotion =
        co.datapipelines.web.parameters
            .ParameterSetPromotion(
                repository,
                sets,
                templates,
                co.datapipelines.web.parameters
                    .ParameterSetReceiveValidation(engines, renderer, statuses, datasources, probe, config, templateValidator, org),
            )

    /**
     * #10 L1c — the transfer families' sender payloads and the receiver's bind-and-landing, ONE
     * collaborator per family (the `parameterSetPromotion` mould). Both bind through the transfer
     * service's ONE entry bind — the family READER, so the document bounds hold on receive as on
     * save (the L1c HIGH item) — and land through the family service's `import` INSIDE the
     * receive's transaction (D61's order; no customer datasource is opened, so there is no #302
     * wall for these two families).
     */
    @Bean
    fun visualizationPromotion(
        repository: co.datapipelines.visualization.VisualizationRepository,
        visualizations: co.datapipelines.visualization.VisualizationService,
        transfer: co.datapipelines.visualization.ArtifactTransferService,
        releaseRules: co.datapipelines.visualization.ArtifactImportReleaseRules,
    ): co.datapipelines.web.visualizations.VisualizationPromotion =
        co.datapipelines.web.visualizations
            .VisualizationPromotion(repository, visualizations, transfer, releaseRules)

    /** #10 L1c — the dashboard twin of [visualizationPromotion]. */
    @Bean
    fun dashboardPromotion(
        repository: co.datapipelines.visualization.DashboardRepository,
        dashboards: co.datapipelines.visualization.DashboardService,
        transfer: co.datapipelines.visualization.ArtifactTransferService,
        releaseRules: co.datapipelines.visualization.ArtifactImportReleaseRules,
    ): co.datapipelines.web.visualizations.DashboardPromotion =
        co.datapipelines.web.visualizations
            .DashboardPromotion(repository, dashboards, transfer, releaseRules)

    /**
     * level 2 — the API as a promotion row: the sender's entry builder and the receiver's port, one collaborator.
     *
     * #786 F.2: the receiver-only import is constructed HERE, for this one collaborator — it is no bean, so no route, MCP
     * tool or other service can be handed it (the reachability test and the handback's caller grep pin that).
     *
     * #1153 — a promotion binds no key on this deployment: the collaborator holds no key service and no write of a
     * binding. R9 — it answers the two numbers of a created GET route by [co.datapipelines.application.endpoints.EndpointKeyCount],
     * which READS the workspace's GET bindings and asks [ApiKeyService.wouldBeServed] with the endpoint-serve permission.
     */
    @Bean
    @Suppress("LongParameterList") // a DI factory's arity is the container's business
    fun endpointPromotion(
        endpoints: co.datapipelines.application.endpoints.PublishedEndpointRepository,
        pipelines: PipelineRepository,
        versions: co.datapipelines.application.endpoints.PublishedEndpointVersionRepository,
        pins: co.datapipelines.application.endpoints.EndpointPinValidator,
        registry: co.datapipelines.application.endpoints.EndpointRegistry,
        endpointsProperties: EndpointsProperties,
        writeGuard: co.datapipelines.typesystem.guard.MetadataWriterGuard,
        bindings: co.datapipelines.application.endpoints.EndpointKeyBindingRepository,
        apiKeys: ApiKeyService,
    ): EndpointPromotion =
        EndpointPromotion(
            versions,
            co.datapipelines.application.endpoints.EndpointPromotionImport(
                endpoints = endpoints,
                versions = versions,
                pipelines = pipelines,
                pins = pins,
                registry = registry,
                timeouts =
                    co.datapipelines.application.endpoints.EndpointPublishService.TimeoutBounds(
                        defaultSeconds = endpointsProperties.timeoutDefaultSeconds,
                        minSeconds = endpointsProperties.timeoutMinSeconds,
                        maxSeconds = endpointsProperties.timeoutMaxSeconds,
                    ),
                writeGuard = writeGuard,
            ),
            co.datapipelines.application.endpoints.EndpointKeyCount(
                bindings = bindings,
                served = { keyId, uri, at -> apiKeys.wouldBeServed(keyId, Permission.ENDPOINT_SERVE, uri, at) },
            ),
        )

    /**
     * 178 — the lens's inventory counter rides the real registry; the cache's clock is the JVM's. #1168 — the answer
     * ceiling is `max-target-response-bytes`. #1169 — the client owns a deadline timer: Spring infers its `close()` as
     * the bean's destroy method (`AvatarImageFetcher`'s way), so the context's close stops the timer and refuses new
     * exchanges, while a deadline already armed still fires.
     */
    @Bean
    fun promotionTargetClient(
        promotionProperties: PromotionProperties,
        meterRegistry: MeterRegistry,
    ): PromotionTargetClient =
        PromotionTargetClient(
            promotionProperties,
            meterRegistry = meterRegistry,
            maxResponseBytes = promotionProperties.maxTargetResponseBytes,
        )

    /**
     * 178 — §10.2 computed once for the promotion page AND the promoter lens. ONE bean: it is
     * the `application` port ([co.datapipelines.application.lens.PromoterLens]) by type, so the
     * MCP read tools (which `web` depends on, not the reverse) and every controller resolve
     * their view through the same object the page plans with — a second `PromoterLens`-typed
     * bean would make every injection ambiguous (the sweep's context refused to start on one).
     */
    @Bean
    fun promotableViews(
        // #523 (§E) — R2a reads the SOURCE projection (§A's stored-release read), not the family repositories.
        storedReleases: PromotionStoredReleases,
        client: PromotionTargetClient,
        // #10 L1b — the dashboard lens's walk reads the current released dashboards.
        dashboards: co.datapipelines.visualization.DashboardService,
        // L5 — the `dashboard` key's bindings: the walk's only read behind the lens.
        dashboardKeyBindings: co.datapipelines.application.dashboards.DashboardKeyBindingRepository,
        registry: PromotableFamilyRegistry,
    ): PromotableViews = PromotableViews(storedReleases, client, dashboards, dashboardKeyBindings, registry)

    /**
     * #523 (§B) — the planner's reads of this server for one press: names, RELEASED numbers, one release's raw tree. The
     * two reads outside the walk run as the walk's do (R1 (1)): the planning transaction on `metadataTransactionManager`,
     * the ONE statement ceiling, each statement bounded by `statement-timeout-seconds` and the press's time left.
     */
    @Bean
    @Suppress("LongParameterList") // a DI factory's arity is the container's business
    fun promotionSourceReads(
        storedReleases: PromotionStoredReleases,
        walk: co.datapipelines.application.dependencies.ReleasePlanningWalk,
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        ceiling: co.datapipelines.application.dependencies.PostgresStatementCeiling,
        metadataTransactionManager: PlatformTransactionManager,
        releaseDependencies: ReleaseDependencyProperties,
        registry: PromotableFamilyRegistry,
    ): PromotionSourceReads =
        PromotionSourceReads(
            storedReleases,
            walk,
            pipelines,
            templates,
            parameterSets,
            visualizations,
            dashboards,
            ceiling = ceiling,
            transactions =
                co.datapipelines.application.dependencies.ReleasePlanningWalk
                    .planningTransaction(metadataTransactionManager),
            statementLimit = releaseDependencies.toPlanningLimits().statementTimeout,
            registry = registry,
        )

    /** #523 (§C) — each planned release as the step entry the receiver reads, `pins` included. */
    @Bean
    @Suppress("LongParameterList")
    fun promotionStepPayloads(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        parameterSetPromotion: co.datapipelines.web.parameters.ParameterSetPromotion,
        visualizationPromotion: co.datapipelines.web.visualizations.VisualizationPromotion,
        dashboardPromotion: co.datapipelines.web.visualizations.DashboardPromotion,
        endpointPromotion: EndpointPromotion,
        registry: PromotableFamilyRegistry,
    ): PromotionStepPayloads =
        PromotionStepPayloads(
            pipelines,
            templates,
            parameterSetPromotion,
            visualizationPromotion,
            dashboardPromotion,
            endpointPromotion,
            registry,
        )

    @Bean
    @Suppress("LongParameterList")
    fun promotionService(
        environment: Environment,
        client: PromotionTargetClient,
        promotionProperties: PromotionProperties,
        views: PromotableViews,
        sourceReads: PromotionSourceReads,
        payloads: PromotionStepPayloads,
        // #791 §B — the sender's own lake resolutions ride every step (`lake_references`); always wired here.
        lakeReferences: co.datapipelines.web.pipelines.PromotionLakeReferences,
        // #792 §C — the lake question asked once per press, after planning and before the first push; always wired here.
        lakeTablesQuestion: co.datapipelines.web.pipelines.PromotionLakeTablesQuestion,
        registry: PromotableFamilyRegistry,
    ): PromotionService =
        PromotionService(
            client = client,
            promotionProperties = promotionProperties,
            deploymentName = deploymentName(environment),
            views = views,
            sourceReads = sourceReads,
            payloads = payloads,
            lakeReferences = lakeReferences,
            lakeTablesQuestion = lakeTablesQuestion,
            registry = registry,
        )

    /**
     * #791 §B — the sender's reader of its own lake reference index: the rows of the versions a batch carries, read
     * through the workspace-scoped, parameterised `references` query.
     */
    @Bean
    fun promotionLakeReferences(
        index: co.datapipelines.application.lake.LakeReferenceIndexRepository,
    ): co.datapipelines.web.pipelines.PromotionLakeReferences =
        co.datapipelines.web.pipelines
            .PromotionLakeReferences(index)

    /**
     * #792 §C — the SENDER's lake question: this server's index rows of the planned versions, asked of the configured
     * target through the one client (`POST /api/v1/promotion/lake-table-states`).
     */
    @Bean
    fun promotionLakeTablesQuestion(
        index: co.datapipelines.application.lake.LakeReferenceIndexRepository,
        client: PromotionTargetClient,
    ): co.datapipelines.web.pipelines.PromotionLakeTablesQuestion =
        co.datapipelines.web.pipelines
            .PromotionLakeTablesQuestion(index, client)

    /**
     * #792 §B — the RECEIVER's answer to the lake question (rest-api §18.3): the inventory's workspace lookup, then the
     * application's [co.datapipelines.application.lake.LakeNameStates].
     */
    @Bean
    fun promotionLakeTableStatesService(
        inventory: PromotionInventoryService,
        states: co.datapipelines.application.lake.LakeNameStates,
    ): co.datapipelines.web.pipelines.PromotionLakeTableStatesService =
        co.datapipelines.web.pipelines
            .PromotionLakeTableStatesService(inventory, states)

    /** The deployment LABEL, carried as data (never branched on) — see the class KDoc. */
    private fun deploymentName(environment: Environment): String =
        DeploymentEnv.resolveEnv(
            environment.getProperty(DeploymentEnv.ENV_KEY),
            environment.getProperty(DeploymentEnv.LEGACY_ENV_KEY),
        )

    private fun authoringEnabled(environment: Environment): Boolean =
        environment.getProperty(AuthoringGuard.CONFIG_KEY, Boolean::class.java) ?: true
}
