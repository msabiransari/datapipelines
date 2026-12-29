package co.datapipelines.web.config

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.pages.BoundWriterAdapter
import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.ContentStoreCredentialAdapter
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorShapeMappingService
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PagesContentStorePools
import co.datapipelines.application.pages.PagesWriterInventory
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.application.pages.SiteCommands
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceLifecycleFence
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceGrantFence
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.RecordService
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelinePageReferences
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
import org.springframework.beans.factory.ObjectProvider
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
class PagesAdmissionConfiguration {
    @Bean
    fun designCompilation(
        pipelines: PipelineRepository,
        properties: PagesProperties,
        org: OrgContext,
    ): DesignCompilation =
        DesignCompilation(
            Pages.compiler(),
            pipelines,
            ClosedDesignReader(),
            properties.designLimits(),
            PagesPresentations.productionDefault(org.values[OrgContext.CURRENCY_CODE] as? String),
        )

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
    ): EditorialSessionAuthority = EditorialSessionAuthority(userRepository, workspaceRepository, mfaRepository, authCache)

    @Bean
    @Suppress("LongParameterList")
    fun pagesWriterInventory(
        startup: PagesStartup,
        lifecycleFence: ObjectProvider<WorkspaceLifecycleFence>,
        grantFence: ObjectProvider<DatasourceGrantFence>,
        pipelinePins: ObjectProvider<PipelinePageReferences>,
        designWriter: ObjectProvider<DesignWriter>,
        recordService: ObjectProvider<RecordService>,
    ): PagesWriterInventory {
        val adapters = linkedMapOf<String, BoundWriterAdapter>()
        if (lifecycleFence.ifAvailable != null) {
            adapters[PagesWriterInventory.WORKSPACE_LIFECYCLE] = BoundWriterAdapter(PagesWriterInventory.WORKSPACE_LIFECYCLE, 1)
        }
        if (grantFence.ifAvailable != null) {
            adapters[PagesWriterInventory.DATASOURCE_GRANTS] = BoundWriterAdapter(PagesWriterInventory.DATASOURCE_GRANTS, 1)
        }
        if (pipelinePins.ifAvailable != null) {
            adapters[PagesWriterInventory.PIPELINE_LIFECYCLE] = BoundWriterAdapter(PagesWriterInventory.PIPELINE_LIFECYCLE, 1)
        }
        if (designWriter.ifAvailable != null) {
            adapters[PagesWriterInventory.DESIGN_WRITER] = BoundWriterAdapter(PagesWriterInventory.DESIGN_WRITER, 1)
        }
        if (recordService.ifAvailable != null) {
            adapters[PagesWriterInventory.EDITORIAL_RECORD_WRITER] =
                BoundWriterAdapter(PagesWriterInventory.EDITORIAL_RECORD_WRITER, RecordService.WRITER_PROTOCOL_VERSION)
        }
        val inventory = PagesWriterInventory(adapters)
        if (startup.enrolled) inventory.verifyAllRequired()
        return inventory
    }

    @Bean
    fun siteCommands(
        writer: DesignWriter,
        writerInventory: PagesWriterInventory,
        policyPort: PolicyPort,
    ): SiteCommands = SiteCommands(writer, writerInventory, policyPort)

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
    ): PipelinePageReferences =
        DesignPinLookup(jdbc.jdbcOperations, guard.developmentPosture) { workspace ->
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
