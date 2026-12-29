package co.datapipelines.web.config

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.ContentStoreCredentialAdapter
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PagesContentStorePools
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.ProtectedSelectionPort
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
    ): DesignCommands = DesignCommands(writer, compilation, compatibility, guard.developmentPosture, selection)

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
                val continuity = enrolledStartup.continuity(supported, jdbc.jdbcOperations, pools.asMarkerProbe())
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
                val enrolled = DesignCompatibility(supported, continuity, witnessAuth, reconPort, evidence, stores)
                enrolledStartup.verifyWithStores(
                    supported,
                    jdbc.jdbcOperations,
                    stores?.let { pools.asMarkerProbe() },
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
