package co.datapipelines.web.config

import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.pages.ContentStoreCredentialAdapter
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorShapeMappingService
import co.datapipelines.application.pages.EditorialFormReader
import co.datapipelines.application.pages.EditorialRecheckObserver
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.JdbcWorkingEditorMappingLookup
import co.datapipelines.application.pages.LivePreviewCommand
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.application.pages.PagesCertificationLookupService
import co.datapipelines.application.pages.PagesContentStorePools
import co.datapipelines.application.pages.PagesExecutionAdmission
import co.datapipelines.application.pages.PagesGraphAdmission
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.application.pages.PagesSourceReader
import co.datapipelines.application.pages.PagesWriterAdapter
import co.datapipelines.application.pages.PagesWriterInventory
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.application.pages.RefusingPagesExecutionAdmission
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.SessionLivePreviewAuthorizationPort
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.application.pages.SiteCommands
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.application.pages.SiteManagementService
import co.datapipelines.application.pages.SiteReconciliation
import co.datapipelines.application.pages.SiteStatusReader
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceLifecycleFence
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceGrantFence
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.ScriptSupport
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.OriginVerificationPort
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RefusingLivePreviewAuthorizationPort
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.WorkingEditorMappingLookup
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelinePageReferences
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.WorkspaceTemplateEngines
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/** The pre-migration inventory is provisional. No private Pages consumer can bypass this bean on normal boot. */
@Configuration(proxyBeanMethods = false)
@Suppress("TooManyFunctions")
class PagesAdmissionConfiguration {
    @Bean
    @ConditionalOnMissingBean(PagesExecutionAdmission::class)
    fun pagesExecutionAdmission(): PagesExecutionAdmission = RefusingPagesExecutionAdmission

    @Bean
    @Suppress("LongParameterList")
    fun pagesGraphAdmission(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        datasources: DatasourceRepository,
        dryRenderer: TemplateDryRenderer,
        readOnlyRule: ReadOnlyPipelineRule,
        executorConfig: ExecutorConfig,
        guard: AuthoringGuard,
    ): PagesGraphAdmission =
        PagesGraphAdmission(
            pipelines = pipelines,
            templates = templates,
            datasources = datasources,
            dryRenderer = dryRenderer,
            readOnlyRule = readOnlyRule,
            maxCompositionDepth = executorConfig.maxCompositionDepth,
            allowDraftForAuthoring = { guard.developmentPosture },
        )

    @Bean
    @Suppress("LongParameterList")
    fun pagesUnrecordedExecutorFactory(
        pipelines: PipelineRepository,
        templateEngines: WorkspaceTemplateEngines,
        datasourceRegistry: DatasourceRegistry,
        stagingFactory: StagingFactory,
        writebackRunner: WritebackRunner,
        resultStore: ResultStore,
        cancellationRegistry: CancellationRegistry,
        cancellationFlags: CancellationFlags,
        executionSlots: ExecutionSlots,
        dispatcher: ExecutorDispatcher,
        config: ExecutorConfig,
        resultUrls: ResultUrlFactory,
        metrics: ExecutorMetrics,
        scriptSupport: ScriptSupport,
    ): PagesUnrecordedExecutorFactory =
        PagesUnrecordedExecutorFactory(
            pipelines = pipelines,
            templateEngines = templateEngines,
            datasourceRegistry = datasourceRegistry,
            stagingFactory = stagingFactory,
            writebackRunner = writebackRunner,
            resultStore = resultStore,
            cancellationRegistry = cancellationRegistry,
            cancellationFlags = cancellationFlags,
            executionSlots = executionSlots,
            dispatcher = dispatcher,
            config = config,
            resultUrls = resultUrls,
            metrics = metrics,
            scriptSupport = scriptSupport,
        )

    @Bean
    fun pagesSourceReader(
        graphAdmission: PagesGraphAdmission,
        unrecordedExecutors: PagesUnrecordedExecutorFactory,
        admission: PagesExecutionAdmission,
        datasourceRegistry: DatasourceRegistry,
    ): SourceReader =
        PagesSourceReader(
            graphAdmission = graphAdmission,
            executorFactory = unrecordedExecutors::executorFor,
            subPipelineRunner = unrecordedExecutors.subPipelineRunner,
            admission = admission,
            datasourceRegistry = datasourceRegistry,
        )

    @Bean
    fun pagesReadCoordinator(
        sourceReader: SourceReader,
        admission: PagesExecutionAdmission,
        graphAdmission: PagesGraphAdmission,
    ): PagesReadCoordinator = PagesReadCoordinator(sourceReader, admission, graphAdmission = graphAdmission)

    @Bean
    fun pagesCertificationLookupService(datasourceRegistry: DatasourceRegistry): PagesCertificationLookupService =
        PagesCertificationLookupService(datasourceRegistry)

    @Bean
    @Suppress("LongParameterList")
    fun designCompilation(
        pipelines: PipelineRepository,
        sourceReader: SourceReader,
        properties: PagesProperties,
        org: OrgContext,
        coordinator: PagesReadCoordinator,
        graphAdmission: PagesGraphAdmission,
        datasourceRegistry: DatasourceRegistry,
    ): DesignCompilation =
        DesignCompilation(
            compiler = Pages.compiler(),
            pipelines = pipelines,
            reader = sourceReader,
            limits = properties.designLimits(),
            presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String),
            coordinator = coordinator,
            graphAdmission = graphAdmission,
            datasourceRegistry = datasourceRegistry,
        )

    @Bean
    @ConditionalOnMissingBean(PagesTextProvider::class)
    fun pagesTextProvider(): PagesTextProvider = PagesTextProvider.ENGLISH

    @Bean
    fun editorialFormReader(jdbc: NamedParameterJdbcTemplate): EditorialFormReader = EditorialFormReader(jdbc)

    @Bean
    @ConditionalOnMissingBean(WorkingEditorMappingLookup::class)
    fun workingEditorMappingLookup(jdbc: NamedParameterJdbcTemplate): WorkingEditorMappingLookup =
        JdbcWorkingEditorMappingLookup(jdbc.jdbcOperations)

    @Bean
    @ConditionalOnMissingBean(LivePreviewAuthorizationPort::class)
    @Suppress("LongParameterList")
    fun sessionLivePreviewAuthorizationPort(
        userRepository: UserRepository,
        workspaceRepository: WorkspaceRepository,
        jdbc: NamedParameterJdbcTemplate,
        mfaRepository: MfaRepository,
        jwtService: JwtService,
        providerRepository: ObjectProvider<AuthProviderRepository>,
        datasourceRegistry: DatasourceRegistry,
        graphAdmission: PagesGraphAdmission,
        guard: AuthoringGuard,
        editorMappingLookup: WorkingEditorMappingLookup,
    ): SessionLivePreviewAuthorizationPort =
        SessionLivePreviewAuthorizationPort(
            userRepository = userRepository,
            workspaceRepository = workspaceRepository,
            jdbc = jdbc.jdbcOperations,
            mfaRepository = mfaRepository,
            jwtService = jwtService,
            providerRepository = providerRepository.ifAvailable,
            datasourceRegistry = datasourceRegistry,
            graphAdmission = graphAdmission,
            authoringEnabled = guard.developmentPosture,
            editorMappingLookup = editorMappingLookup,
        )

    /** Resolves a production [SessionLivePreviewAuthorizationPort] from an active [org.springframework.context.ApplicationContext]. */
    fun buildSessionLivePreviewAuthorizationPort(
        context: org.springframework.context.ApplicationContext,
    ): SessionLivePreviewAuthorizationPort =
        SessionLivePreviewAuthorizationPort(
            userRepository = context.getBean(UserRepository::class.java),
            workspaceRepository = context.getBean(WorkspaceRepository::class.java),
            jdbc = context.getBean(NamedParameterJdbcTemplate::class.java).jdbcOperations,
            mfaRepository = context.getBean(MfaRepository::class.java),
            jwtService = context.getBean(JwtService::class.java),
            providerRepository = context.getBeanProvider(AuthProviderRepository::class.java).ifAvailable,
            datasourceRegistry = context.getBean(DatasourceRegistry::class.java),
            graphAdmission = context.getBean(PagesGraphAdmission::class.java),
            authoringEnabled = context.getBean(AuthoringGuard::class.java).developmentPosture,
            editorMappingLookup = context.getBean(WorkingEditorMappingLookup::class.java),
        )

    @Bean
    @Suppress("LongParameterList")
    fun livePreviewCommand(
        jdbc: NamedParameterJdbcTemplate,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        ingress: ObjectProvider<PagesIngressConfig>,
        properties: PagesProperties,
        org: OrgContext,
        guard: AuthoringGuard,
        handoff: ObjectProvider<PreviewHandoffPort>,
        previewAuth: ObjectProvider<LivePreviewAuthorizationPort>,
    ): LivePreviewCommand {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        val cfg = ingress.ifAvailable
        val configuredOrigin = properties.normalizedPreviewOrigin()
        val effectivePreviewOrigin = if (cfg != null && configuredOrigin != null) cfg.previewOrigin else null
        return LivePreviewCommand(
            jdbc = jdbc.jdbcOperations,
            compilation = compilation,
            compatibility = compatibility,
            presentation = presentation,
            authoringEnabled = guard.developmentPosture,
            installationId = cfg?.installationId,
            previewOrigin = effectivePreviewOrigin,
            handoffPort = handoff.ifAvailable,
            authPort = previewAuth.ifAvailable ?: RefusingLivePreviewAuthorizationPort,
            continuity = compatibility.continuity,
        )
    }

    @Bean
    @ConditionalOnMissingBean(ReconcileAuthority::class)
    fun reconcileAuthority(): ReconcileAuthority = ReconcileAuthority { ReconcileAuthority.Decision.UNAVAILABLE }

    @Bean
    @Suppress("LongParameterList")
    fun siteReconciliation(
        compatibility: DesignCompatibility,
        metadataTransactionManager: ObjectProvider<PlatformTransactionManager>,
        jdbc: NamedParameterJdbcTemplate,
        reconcileAuthority: ReconcileAuthority,
        properties: PagesProperties,
    ): SiteReconciliation? {
        val continuity = compatibility.continuity
        val witnessAuth = compatibility.authority
        if (continuity == null || witnessAuth == null) return null
        val evidence = compatibility.recoveryEvidence
        val txMgr = metadataTransactionManager.ifAvailable
        if (evidence == null || txMgr == null) return null
        val probe =
            compatibility.contentStores?.asLazyMarkerProbe()
                ?: co.datapipelines.pages.ContentMarkerProbe { _, _ -> null }
        return SiteReconciliation(
            continuity = continuity,
            witness = witnessAuth,
            transaction = TransactionTemplate(txMgr),
            jdbc = jdbc.jdbcOperations,
            authority = reconcileAuthority,
            evidence = evidence,
            reconciliationPort = compatibility.reconciliationPort,
            contentProbe = probe,
            authorityTimeoutMs = properties.deadlineMs,
        )
    }

    @Bean
    @Suppress("LongParameterList")
    fun pagesAuthoringService(
        jdbc: NamedParameterJdbcTemplate,
        designCommands: DesignCommands,
        selectionService: SelectionService,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        writer: DesignWriter,
        policyPort: PolicyPort,
        protectedSelection: ProtectedSelectionPort,
        properties: PagesProperties,
        org: OrgContext,
        guard: AuthoringGuard,
    ): PagesAuthoringService {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return PagesAuthoringService(
            jdbc = jdbc.jdbcOperations,
            designCommands = designCommands,
            selectionService = selectionService,
            compilation = compilation,
            compatibility = compatibility,
            writer = writer,
            policyPort = policyPort,
            protectedSelection = protectedSelection,
            limits = properties.designLimits(),
            presentation = presentation,
            authoringEnabled = guard.developmentPosture,
        )
    }

    @Bean
    @Suppress("LongParameterList")
    fun siteStatusReader(
        jdbc: NamedParameterJdbcTemplate,
        compatibility: DesignCompatibility,
        certificationLookup: PagesCertificationLookupService,
        reconcileAuthority: ReconcileAuthority,
        properties: PagesProperties,
        org: OrgContext,
    ): SiteStatusReader {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return SiteStatusReader(
            jdbc = jdbc.jdbcOperations,
            compatibility = compatibility,
            certificationLookup = certificationLookup,
            reconcileAuthority = reconcileAuthority,
            limits = properties.designLimits(),
            presentation = presentation,
            authorityTimeoutMs = properties.deadlineMs,
        )
    }

    @Bean
    @Suppress("LongParameterList")
    fun siteManagementService(
        jdbc: NamedParameterJdbcTemplate,
        writer: DesignWriter,
        siteCommands: SiteCommands,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        graphAdmission: PagesGraphAdmission,
        datasourceRegistry: DatasourceRegistry,
        policyPort: PolicyPort,
        protectedSelection: ProtectedSelectionPort,
        org: OrgContext,
        statusReader: SiteStatusReader,
        editorShapeMapping: ObjectProvider<EditorShapeMappingService>,
        reconciliation: ObjectProvider<SiteReconciliation>,
    ): SiteManagementService {
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return SiteManagementService(
            jdbc = jdbc.jdbcOperations,
            writer = writer,
            siteCommands = siteCommands,
            compilation = compilation,
            compatibility = compatibility,
            graphAdmission = graphAdmission,
            datasourceRegistry = datasourceRegistry,
            policyPort = policyPort,
            protectedSelection = protectedSelection,
            presentation = presentation,
            statusReader = statusReader,
            editorShapeMapping = editorShapeMapping.ifAvailable,
            reconciliation = reconciliation.ifAvailable,
        )
    }

    @Bean
    fun designCommands(
        writer: DesignWriter,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        guard: AuthoringGuard,
        selection: ProtectedSelectionPort,
    ): DesignCommands = DesignCommands(writer, compilation, compatibility, guard.developmentPosture, selection, compatibility.contentStores)

    @Bean
    fun recordService(): RecordService = RecordService()

    @Bean
    fun editorialSessionAuthority(
        userRepository: UserRepository,
        workspaceRepository: WorkspaceRepository,
        mfaRepository: MfaRepository,
        authCache: AuthCache,
        providerRepository: ObjectProvider<AuthProviderRepository>,
        recheckObserver: ObjectProvider<EditorialRecheckObserver>,
    ): EditorialSessionAuthority =
        EditorialSessionAuthority(
            userRepository = userRepository,
            workspaceRepository = workspaceRepository,
            mfaRepository = mfaRepository,
            authCache = authCache,
            providerRepository = providerRepository.ifAvailable,
            recheckObserver = recheckObserver.ifAvailable,
        )

    @Bean
    @Suppress("LongParameterList")
    fun pagesWriterInventory(
        startup: PagesStartup,
        compatibility: DesignCompatibility,
        lifecycleFence: ObjectProvider<WorkspaceLifecycleFence>,
        grantFence: ObjectProvider<DatasourceGrantFence>,
        pipelinePins: ObjectProvider<PipelinePageReferences>,
        selectionService: ObjectProvider<SelectionService>,
        editorShapeMappingService: ObjectProvider<EditorShapeMappingService>,
        editorialRecordService: ObjectProvider<EditorialRecordService>,
    ): PagesWriterInventory {
        val installed =
            listOfNotNull(
                lifecycleFence.ifAvailable as? PagesWriterAdapter,
                grantFence.ifAvailable as? PagesWriterAdapter,
                pipelinePins.ifAvailable as? PagesWriterAdapter,
                selectionService.ifAvailable,
                compatibility.contentStores,
                editorShapeMappingService.ifAvailable,
                editorialRecordService.ifAvailable,
            )
        val inventory = PagesWriterInventory.fromAdapters(installed, compatibility.fleet)
        if (startup.enrolled) inventory.verifyAllRequired(compatibility.fleet)
        return inventory
    }

    @Bean
    fun siteCommands(
        writer: DesignWriter,
        writerInventory: PagesWriterInventory,
        policyPort: PolicyPort,
        originVerifier: ObjectProvider<OriginVerificationPort>,
    ): SiteCommands =
        SiteCommands(
            writer,
            writerInventory,
            policyPort,
            originVerifier.ifAvailable ?: OriginVerificationPort { _, _, origins ->
                if (origins.isEmpty()) {
                    OriginVerificationResult.Verified
                } else {
                    OriginVerificationResult.Unverified("origin verification is not configured")
                }
            },
        )

    @Bean
    @Suppress("LongParameterList")
    fun editorialRecordService(
        compatibility: DesignCompatibility,
        metadataTransactionManager: ObjectProvider<PlatformTransactionManager>,
        jdbc: NamedParameterJdbcTemplate,
        sessionAuthority: EditorialSessionAuthority,
        recordService: RecordService,
        properties: PagesProperties,
        requestLimits: ObjectProvider<RequestLimitsProperties>,
        org: OrgContext,
    ): EditorialRecordService? {
        val continuity = compatibility.continuity
        val witnessAuth = compatibility.authority
        val stores = compatibility.contentStores
        val txMgr = metadataTransactionManager.ifAvailable
        val enrolledReady = continuity != null && witnessAuth != null && stores != null
        if (!enrolledReady || txMgr == null) return null
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        val maxBytes = requestLimits.ifAvailable?.maxRequestBytes ?: co.datapipelines.pipeline.RequestLimits.DEFAULT_MAX_REQUEST_BYTES
        return EditorialRecordService(
            continuity = continuity,
            authority = witnessAuth,
            transaction = TransactionTemplate(txMgr),
            jdbc = jdbc.jdbcOperations,
            contentStores = stores,
            sessionAuthority = sessionAuthority,
            presentation = presentation,
            recordService = recordService,
            maxRequestBytes = maxBytes,
            defaultDeadlineMs = properties.deadlineMs,
        )
    }

    @Bean
    @Suppress("LongParameterList")
    fun editorShapeMappingService(
        compatibility: DesignCompatibility,
        sessionAuthority: EditorialSessionAuthority,
        metadataTransactionManager: ObjectProvider<PlatformTransactionManager>,
        jdbc: NamedParameterJdbcTemplate,
        properties: PagesProperties,
        org: OrgContext,
    ): EditorShapeMappingService? {
        val continuity = compatibility.continuity ?: return null
        val witnessAuth = compatibility.authority ?: return null
        val txMgr = metadataTransactionManager.ifAvailable ?: return null
        val presentation = PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String)
        return EditorShapeMappingService(
            continuity = continuity,
            authority = witnessAuth,
            transaction = TransactionTemplate(txMgr),
            jdbc = jdbc.jdbcOperations,
            contentStores = compatibility.contentStores,
            presentation = presentation,
            sessionAuthority = sessionAuthority,
            defaultDeadlineMs = properties.deadlineMs,
        )
    }

    @Bean
    fun pageReleaseService(commands: DesignCommands): PageReleaseService = PageReleaseService(commands)

    @Bean
    fun shapeReleaseService(commands: DesignCommands): ShapeReleaseService = ShapeReleaseService(commands)

    @Bean
    fun selectionService(
        commands: DesignCommands,
        pages: PageReleaseService,
        shapes: ShapeReleaseService,
    ): SelectionService = SelectionService(commands, pages, shapes)

    @Bean
    @org.springframework.context.annotation.DependsOn("designCompatibility")
    fun designBrowser(
        jdbc: NamedParameterJdbcTemplate,
        guard: AuthoringGuard,
        compatibility: DesignCompatibility,
    ): DesignBrowser = DesignBrowser(jdbc.jdbcOperations, guard.developmentPosture, compatibility.continuity)

    @Bean
    @org.springframework.context.annotation.DependsOn("designCompatibility")
    fun pipelinePageReferences(
        jdbc: NamedParameterJdbcTemplate,
        guard: AuthoringGuard,
        lens: PromoterLens,
        editorialSessionAuthority: EditorialSessionAuthority,
    ): PipelinePageReferences =
        DesignPinLookup(
            jdbc = jdbc.jdbcOperations,
            authoring = guard.developmentPosture,
            siteGrantsVisible = { workspace ->
                val actor = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
                editorialSessionAuthority.hasVerifiedSiteManage(actor, workspace)
            },
        ) { workspace ->
            val actor = SecurityContextHolder.getContext().authentication?.principal
            if (actor is AuthenticatedPrincipal && actor.workspace?.id == workspace && actor.authMethod == AuthMethod.OIDC) {
                lens.viewFor(actor).pages
            } else {
                ReadLens.NOTHING
            }
        }

    @Bean
    fun designDraftInventory(jdbc: NamedParameterJdbcTemplate): DesignDraftInventory = DesignDraftInventory(jdbc.jdbcOperations)

    @Bean(destroyMethod = "close")
    fun pagesContentStorePools(properties: PagesProperties): PagesContentStorePools =
        PagesContentStorePools(
            connectionLimit = properties.connectionLimit.toInt(),
            defaultDeadlineMs = properties.deadlineMs,
        )

    @Bean
    fun contentStoreCredentials(encryptor: ObjectProvider<CredentialEncryptor>): ContentStoreCredentials? =
        encryptor.ifAvailable?.let { ContentStoreCredentialAdapter(it) }

    @Bean
    @DependsOnDatabaseInitialization
    @Suppress("LongParameterList")
    fun designCompatibility(
        startup: PagesStartup,
        properties: PagesProperties,
        jdbc: NamedParameterJdbcTemplate,
        staged: PromotionStagedVersionRepository,
        pools: PagesContentStorePools,
        credentials: ObjectProvider<ContentStoreCredentials>,
        metadataTransactionManager: ObjectProvider<PlatformTransactionManager>,
    ): DesignCompatibility {
        val supported = startup.verified()
        val admission =
            if (startup.enrolled) {
                val pins = checkNotNull(properties.enrollment())
                val enrolledStartup = EnrolledStartup(pins.installation, pins.target, pins.file)
                var storesRef: SiteContentStoreService? = null
                val lazyProbe =
                    co.datapipelines.pages.ContentMarkerProbe { scope, bindingId ->
                        val svc = storesRef
                        if (svc != null) {
                            svc.asLazyMarkerProbe().readMarker(scope, bindingId)
                        } else {
                            pools.asMarkerProbe().readMarker(scope, bindingId)
                        }
                    }
                val continuity = enrolledStartup.continuity(supported, jdbc.jdbcOperations, lazyProbe)
                val witnessAuth = enrolledStartup.authority()
                val reconPort = enrolledStartup.reconciliationPort(supported)
                val evidence = enrolledStartup.recoveryEvidence(supported)
                val creds = credentials.ifAvailable
                val txMgr = metadataTransactionManager.ifAvailable
                val stores =
                    if (creds != null && txMgr != null) {
                        SiteContentStoreService(
                            continuity,
                            witnessAuth,
                            TransactionTemplate(txMgr),
                            jdbc.jdbcOperations,
                            creds,
                            pools,
                            enrolledStartup::verifiedRegistry,
                        )
                    } else {
                        null
                    }
                storesRef = stores
                val enrolled = DesignCompatibility(supported, continuity, witnessAuth, reconPort, evidence, stores)
                enrolledStartup.verifyWithStores(
                    supported,
                    jdbc.jdbcOperations,
                    stores?.let { lazyProbe },
                    { stores?.verifyStartupBindings(supported) },
                    { enrolled.verifyRetained(jdbc.jdbcOperations, staged) },
                )
                enrolled
            } else {
                check(properties.enrollment() == null)
                DesignCompatibility(supported).also {
                    it.verifyStock(jdbc.jdbcOperations)
                    it.verifyRetained(jdbc.jdbcOperations, staged)
                }
            }
        return admission
    }
}

/** Only after retained admission can the authoring-off check inspect ordinary working versions. */
class DesignDraftInventory(
    private val jdbc: JdbcOperations,
) {
    fun read(): Map<String, List<String>> =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    mapOf(
                        "page" to DesignInventory.draftNames(db, DesignKind.PAGE),
                        "shape" to DesignInventory.draftNames(db, DesignKind.SHAPE),
                    )
                },
            ),
        )
}
