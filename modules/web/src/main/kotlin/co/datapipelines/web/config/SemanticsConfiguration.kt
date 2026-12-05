package co.datapipelines.web.config

import co.datapipelines.application.semantics.FactEnrichment
import co.datapipelines.application.semantics.LearnedFactsEnricher
import co.datapipelines.application.semantics.SemanticsService
import co.datapipelines.application.templates.TemplateImplementsService
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.SchemaIntrospector
import co.datapipelines.datasources.SqlProbe
import co.datapipelines.datasources.semantics.LearnedFactRecorder
import co.datapipelines.datasources.semantics.LearnedFactRepository
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateImplementsRepository
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/**
 * The learned semantic layer's beans (metadata-db §4.18, round 118) — the [LakeConfiguration]
 * shape: the store, the recorder below the principal, the service above it, and the enrichment
 * the three introspection surfaces (MCP and REST alike) attach their facts through.
 */
@Configuration
class SemanticsConfiguration {
    /** The `learned_facts` rows. */
    @Bean
    fun learnedFactRepository(jdbc: NamedParameterJdbcTemplate): LearnedFactRepository = LearnedFactRepository(jdbc)

    /**
     * The recorder: ref validation through the SAME introspector the schema endpoints use, and
     * evidence through its own [SqlProbe] over the same registry — the probe class is stateless,
     * so a second instance beside the MCP tool's shares every pool and every rule.
     */
    @Bean
    fun learnedFactRecorder(
        repository: LearnedFactRepository,
        introspector: SchemaIntrospector,
        datasources: DatasourceRegistry,
        executorConfig: ExecutorConfig,
    ): LearnedFactRecorder =
        LearnedFactRecorder(
            repository,
            introspector,
            // #167: the probe's timeout ceiling is the node's statement timeout, per dialect.
            SqlProbe(datasources, executorConfig.nodeQueryTimeoutSeconds, executorConfig.nodeQueryTimeoutSecondsByDialect),
        )

    /**
     * 7e — the semantic link's application half (transform-nodes design §2.3/§8.3): the citation
     * rule the template validator asks through the `CitableFacts` port (declared by `templates`,
     * found here by type), and the `implemented_by` reverse read the fact surfaces decorate with.
     */
    @Bean
    fun templateImplementsService(
        repository: LearnedFactRepository,
        citations: TemplateImplementsRepository,
    ): TemplateImplementsService = TemplateImplementsService(repository, citations)

    /** The three verbs above the principal, sharing the application's audit sink. */
    @Bean
    fun semanticsService(
        repository: LearnedFactRepository,
        recorder: LearnedFactRecorder,
        pipelines: PipelineRepository,
        auditSink: AuditEventSink,
        datasources: DatasourceRegistry,
        implementations: TemplateImplementsService,
    ): SemanticsService = SemanticsService(repository, recorder, pipelines, auditSink, datasources, implementations)

    /** D-S7 — the facts merged into every introspection response, with the D-S9 pipeline predicate. */
    @Bean
    fun factEnrichment(
        repository: LearnedFactRepository,
        pipelines: PipelineRepository,
        implementations: TemplateImplementsService,
    ): FactEnrichment = LearnedFactsEnricher(repository, pipelines, implementations)
}
