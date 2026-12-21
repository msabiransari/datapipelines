package co.datapipelines.web.lake

import co.datapipelines.application.lake.LakeDefaultCatalogs
import co.datapipelines.application.lake.LakeNameStates
import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.lake.LakeReferenceIndexRepository
import co.datapipelines.application.lake.LakeReferenceScanService
import co.datapipelines.application.lake.LakeTableAvailability
import co.datapipelines.application.lake.RegisteredLakeTableAvailability
import co.datapipelines.datasources.DuckDbDefaultCatalog
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.datasources.SqlTableReferenceExtractor
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.SelectorProbe
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.NodeSqlResolver
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.web.config.LakeReferenceBackfill
import co.datapipelines.web.config.ReleaseDependencyProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * The lake reference scanner's beans (#778, slice D-A…D-F; dp-lake design record §7): the parse-only extractor, the
 * index, the scanner as THE [co.datapipelines.pipeline.release.ReleasedVersionObserver] the release and import writers
 * call inside their transactions (the owner's 2026-11-02 seam ruling), the promotion check and its availability
 * predicate, and the boot backfill. A file of its own so no existing configuration class grows.
 */
@Configuration
@EnableConfigurationProperties(ReleaseDependencyProperties::class)
class LakeReferenceConfiguration {
    /**
     * The ONE parse-only DuckDB connection (`enable_external_access=false`, nothing attached), shared by every scan.
     * Spring's inferred destroy method calls [SqlTableReferenceExtractor.close] at shutdown.
     */
    @Bean
    fun sqlTableReferenceExtractor(): SqlTableReferenceExtractor = SqlTableReferenceExtractor()

    @Bean
    fun lakeReferenceIndexRepository(jdbc: NamedParameterJdbcTemplate): LakeReferenceIndexRepository = LakeReferenceIndexRepository(jdbc)

    /**
     * The scanner. The SQL a node runs comes from the SAME [NodeSqlResolver] the node-SQL view uses (constructed here,
     * as that controller does, over the workspace engines); a selector's from the [SelectorProbe] the receive
     * validation renders through. Both render only — no customer datasource is opened.
     *
     * A site's default catalog (#790) is its datasource's, through the ONE [lakeDefaultCatalogs] provider.
     */
    @Bean
    @Suppress("LongParameterList") // one collaborator per seam the scan reads
    fun lakeReferenceScanService(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        engines: WorkspaceTemplateEngines,
        parameterSets: ParameterSetRepository,
        selectors: SelectorProbe,
        datasources: DatasourceRegistry,
        defaultCatalogs: LakeDefaultCatalogs,
        registry: LakeTableCatalog,
        extractor: SqlTableReferenceExtractor,
        index: LakeReferenceIndexRepository,
        org: OrgContext,
    ): LakeReferenceScanService =
        LakeReferenceScanService(
            pipelines = pipelines,
            nodeSql = NodeSqlResolver(pipelines, templates, engines, org),
            templates = templates,
            parameterSets = parameterSets,
            selectors = selectors,
            datasources = datasources,
            defaultCatalogs = defaultCatalogs,
            registry = registry,
            extractor = extractor,
            index = index,
            org = org,
        )

    /**
     * A LAKE datasource's default catalog (#790), the ONE provider the scan and the lake question (#792) share: the
     * registry of record's live, workspace-scoped row — the same read the admitting lookup makes — and the catalog its
     * URL text names ([DuckDbDefaultCatalog]); no connection.
     */
    @Bean
    fun lakeDefaultCatalogs(datasourcesOfRecord: co.datapipelines.datasources.DatasourceRegistry): LakeDefaultCatalogs =
        LakeDefaultCatalogs { name, workspaceId ->
            datasourcesOfRecord.getVisibleLive(name, workspaceId)?.jdbcUrl?.let(DuckDbDefaultCatalog::of)
        }

    /**
     * #792 §B — the receiver's answer to the lake question, over the SAME beans the scan resolves with: the contract's
     * workspace-scoped lookup, the lake registry, the default-catalog provider and the one parse-only extractor.
     */
    @Bean
    fun lakeNameStates(
        datasources: DatasourceRegistry,
        registry: LakeTableCatalog,
        defaultCatalogs: LakeDefaultCatalogs,
        extractor: SqlTableReferenceExtractor,
    ): LakeNameStates = LakeNameStates(datasources, registry, defaultCatalogs, extractor)

    /** "Row present" today; dp-lake P3 swaps in the lifecycle-aware predicate behind the same port. */
    @Bean
    fun lakeTableAvailability(registry: LakeTableCatalog): LakeTableAvailability = RegisteredLakeTableAvailability(registry)

    @Bean
    fun lakePromotionCheck(
        index: LakeReferenceIndexRepository,
        availability: LakeTableAvailability,
    ): LakePromotionCheck = LakePromotionCheck(index, availability)

    /** Indexes the RELEASED versions that predate V52 (or an older scanner) once, at boot, after Flyway. */
    @Bean
    fun lakeReferenceBackfill(
        index: LakeReferenceIndexRepository,
        scanner: LakeReferenceScanService,
        metadataTransactionManager: PlatformTransactionManager,
        properties: ReleaseDependencyProperties,
    ): LakeReferenceBackfill =
        LakeReferenceBackfill(
            index = index,
            scanner = scanner,
            transactions = TransactionTemplate(metadataTransactionManager),
            pageSize = properties.lakeReferenceBackfillPageSize,
        )
}
