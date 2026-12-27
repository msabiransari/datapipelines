package co.datapipelines.web.config

import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.endpoints.EndpointRegistry
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.promotion.JdbcStagedVersionReservation
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.application.promotion.PromotionSendRepository
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PrincipalLiveness
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.web.pipelines.EndpointPromotion
import co.datapipelines.web.pipelines.OverlayStagedLakeScan
import co.datapipelines.web.pipelines.PromotableViews
import co.datapipelines.web.pipelines.PromotionExposureClassifier
import co.datapipelines.web.pipelines.PromotionExposureWalk
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionReceiveService
import co.datapipelines.web.pipelines.PromotionSendAuthority
import co.datapipelines.web.pipelines.PromotionSendFence
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionSourceReads
import co.datapipelines.web.pipelines.PromotionStagingValidation
import co.datapipelines.web.pipelines.PromotionStepPayloads
import co.datapipelines.web.pipelines.PromotionStoredReleases
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.pipelines.PromotionWebFamilyAdapter
import co.datapipelines.web.pipelines.PromotionWireLimits
import co.datapipelines.web.pipelines.RetainedPageInventory
import co.datapipelines.web.pipelines.SessionPromotionAuthority
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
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
@Import(PromotionFamilyConfiguration::class, PromotionStorageConfiguration::class, PromotionExposureConfiguration::class)
class PromotionConfiguration {
    @Bean
    fun promotionExposureClassifier(
        dashboardKeyBindings: DashboardKeyBindingRepository,
        exposureWalk: PromotionExposureWalk,
    ): PromotionExposureClassifier = PromotionExposureClassifier(dashboardKeyBindings, exposureWalk)

    @Bean
    @Suppress("LongParameterList")
    fun promotionStagingValidation(
        stagedVersions: PromotionStagedVersionRepository,
        engines: co.datapipelines.templates.WorkspaceTemplateEngines,
        templateRenderer: co.datapipelines.pipeline.TemplateDryRenderer,
        templateStatuses: co.datapipelines.pipeline.TemplateVersionStatuses,
        livePipelines: co.datapipelines.pipeline.PipelineResolver,
        pipelineRepository: PipelineRepository,
        datasources: co.datapipelines.pipeline.DatasourceRegistry,
        parameterSetFacts: co.datapipelines.visualization.ParameterSetFacts,
        visualizationRepository: co.datapipelines.visualization.VisualizationRepository,
        pipelineProperties: PipelineProperties,
    ): PromotionStagingValidation =
        PromotionStagingValidation(
            stagedVersions = stagedVersions,
            engines = engines,
            templateRenderer = templateRenderer,
            templateStatuses = templateStatuses,
            livePipelines = livePipelines,
            pipelineRepository = pipelineRepository,
            datasources = datasources,
            parameterSetFacts = parameterSetFacts,
            visualizationRepository = visualizationRepository,
            maxCompositionDepth = pipelineProperties.maxCompositionDepth,
        )

    @Bean
    @Suppress("LongParameterList")
    fun promotionInventoryService(
        environment: Environment,
        workspaces: WorkspaceRepository,
        datasources: DatasourceRegistry,
        storedReleases: PromotionStoredReleases,
        receiveRepository: PromotionReceiveRepository,
        retained: RetainedPageInventory,
        transactionManager: PlatformTransactionManager,
        compatibility: ObjectProvider<DesignCompatibility>,
    ): PromotionInventoryService =
        PromotionInventoryService(
            workspaces = workspaces,
            datasources = datasources,
            deploymentName = deploymentName(environment),
            authoringEnabled = authoringEnabled(environment),
            storedReleases = storedReleases,
            receiveRepository = receiveRepository,
            continuity = compatibility.ifAvailable?.continuity,
            retained = retained,
            snapshot =
                TransactionTemplate(transactionManager).apply {
                    isReadOnly = true
                    isolationLevel = TransactionTemplate.ISOLATION_REPEATABLE_READ
                },
        )

    @Bean
    fun promotionStoredReleases(
        registry: PromotableFamilyRegistry,
        stagedVersions: PromotionStagedVersionRepository,
    ): PromotionStoredReleases = PromotionStoredReleases(registry, stagedVersions)

    @Bean
    @Suppress("LongParameterList")
    fun promotionReceiveService(
        environment: Environment,
        inventory: PromotionInventoryService,
        promotionStepFamilies: co.datapipelines.web.pipelines.PromotionStepFamilies,
        auditLogger: AuditLogger,
        transactionManager: PlatformTransactionManager,
        guard: co.datapipelines.pipeline.release.ReleaseMutationGuard,
        lakeCheck: co.datapipelines.application.lake.LakePromotionCheck,
        receiveRepository: PromotionReceiveRepository,
        stagedVersions: PromotionStagedVersionRepository,
        exposureClassifier: PromotionExposureClassifier,
        endpointRegistry: EndpointRegistry,
        stagingValidation: PromotionStagingValidation,
        lakeScanner: co.datapipelines.application.lake.LakeReferenceScanService,
        requestLimits: RequestLimitsProperties,
        designWriter: co.datapipelines.application.pages.DesignWriter,
    ): PromotionReceiveService =
        PromotionReceiveService(
            inventory = inventory,
            families = promotionStepFamilies,
            auditLogger = auditLogger,
            transactionTemplate = TransactionTemplate(transactionManager),
            authoringEnabled = authoringEnabled(environment),
            guard = guard,
            lakeCheck = lakeCheck,
            deploymentName = deploymentName(environment),
            receiveRepository = receiveRepository,
            stagedVersionRepository = stagedVersions,
            exposureClassifier = exposureClassifier,
            afterCommitInvalidator = { _, family ->
                if (family == FamilyKey.API_ENDPOINT) endpointRegistry.invalidate()
            },
            stagingValidation = stagingValidation,
            stagedLakeScan = OverlayStagedLakeScan(lakeScanner, stagingValidation),
            wireLimits = PromotionWireLimits(requestLimits.maxRequestBytes),
            designFence =
                co.datapipelines.application.promotion
                    .DesignReceiveFence(designWriter),
        )

    /**
     * The API family's web adapter (level 2), over the receiver-only import. Here, beside [endpointPromotion], because that
     * import is handed to nothing else.
     */
    @Bean
    fun endpointWebAdapter(endpointPromotion: EndpointPromotion): PromotionWebFamilyAdapter =
        PromotionWebFamilyAdapter(endpointPromotion.stepPort())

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
        stagedReservation: StagedVersionReservation,
    ): EndpointPromotion =
        EndpointPromotion(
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
                stagedReservation = stagedReservation,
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
        designs: co.datapipelines.application.pages.DesignBrowser,
    ): PromotableViews = PromotableViews(storedReleases, client, dashboards, dashboardKeyBindings, registry, designs)

    /**
     * #523 (§B) — the planner's reads of this server for one press: names, RELEASED numbers, one release's raw tree. The
     * two reads outside the walk run as the walk's do (R1 (1)): the planning transaction on `metadataTransactionManager`,
     * the ONE statement ceiling, each statement bounded by `statement-timeout-seconds` and the press's time left.
     */
    @Bean
    fun promotionSourceReads(
        storedReleases: PromotionStoredReleases,
        walk: co.datapipelines.application.dependencies.ReleasePlanningWalk,
        ceiling: co.datapipelines.application.dependencies.PostgresStatementCeiling,
        metadataTransactionManager: PlatformTransactionManager,
        releaseDependencies: ReleaseDependencyProperties,
    ): PromotionSourceReads =
        PromotionSourceReads(
            storedReleases,
            walk,
            ceiling = ceiling,
            transactions =
                co.datapipelines.application.dependencies.ReleasePlanningWalk
                    .planningTransaction(metadataTransactionManager),
            statementLimit = releaseDependencies.toPlanningLimits().statementTimeout,
        )

    /** #1291 — each planned release as an envelope v1 step entry, via registered family codecs and staged fallback. */
    @Bean
    fun promotionStepPayloads(
        registry: PromotableFamilyRegistry,
        stagedVersions: PromotionStagedVersionRepository,
    ): PromotionStepPayloads = PromotionStepPayloads(registry, stagedVersions)

    @Bean
    @Suppress("LongParameterList")
    fun promotionService(
        environment: Environment,
        client: PromotionTargetClient,
        promotionProperties: PromotionProperties,
        views: PromotableViews,
        sourceReads: PromotionSourceReads,
        payloads: PromotionStepPayloads,
        lakeReferences: co.datapipelines.web.pipelines.PromotionLakeReferences,
        lakeTablesQuestion: co.datapipelines.web.pipelines.PromotionLakeTablesQuestion,
        registry: PromotableFamilyRegistry,
        sendRepository: PromotionSendRepository,
        exposureClassifier: PromotionExposureClassifier,
        requestLimits: RequestLimitsProperties,
        compatibility: ObjectProvider<DesignCompatibility>,
        sendAuthority: ObjectProvider<PromotionSendAuthority>,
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
            sendRepository = sendRepository,
            exposureClassifier = exposureClassifier,
            wireLimits = PromotionWireLimits(requestLimits.maxRequestBytes),
            // On an enrolled deployment the authority is required: a missing bean fails the boot, never the check.
            sendFence = compatibility.ifAvailable?.continuity?.let { PromotionSendFence(it, sendAuthority.getObject()) },
        )

    /** #1349 A2: the sender's authority read before each page or shape step. Lazy, because only an enrolled deployment asks it. */
    @Bean
    @Lazy
    fun promotionSendAuthority(
        users: UserService,
        workspaces: WorkspaceService,
        workspaceRows: WorkspaceRepository,
        liveness: PrincipalLiveness,
    ): PromotionSendAuthority = SessionPromotionAuthority(users, workspaces, workspaceRows, liveness)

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

@Configuration(proxyBeanMethods = false)
class PromotionStorageConfiguration {
    @Bean
    fun promotionSendRepository(jdbc: NamedParameterJdbcTemplate): PromotionSendRepository = PromotionSendRepository(jdbc)

    @Bean
    fun promotionReceiveRepository(jdbc: NamedParameterJdbcTemplate): PromotionReceiveRepository = PromotionReceiveRepository(jdbc)

    @Bean
    fun promotionStagedVersionRepository(jdbc: NamedParameterJdbcTemplate): PromotionStagedVersionRepository =
        PromotionStagedVersionRepository(jdbc)

    @Bean
    fun stagedVersionReservation(stagedVersions: PromotionStagedVersionRepository): StagedVersionReservation =
        JdbcStagedVersionReservation(stagedVersions)
}
