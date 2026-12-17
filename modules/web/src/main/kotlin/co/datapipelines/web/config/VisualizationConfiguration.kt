package co.datapipelines.web.config

import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.application.visualization.PipelineReleaseFactsReader
import co.datapipelines.parameters.EndUserReadings
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateReleaser
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.visualization.DashboardLookupPreparation
import co.datapipelines.visualization.DashboardReader
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.DashboardValidator
import co.datapipelines.visualization.ParameterSetFacts
import co.datapipelines.visualization.PipelineReleaseFacts
import co.datapipelines.visualization.ReleaseEvidence
import co.datapipelines.visualization.RendererConfigValidator
import co.datapipelines.visualization.RendererConfigValidators
import co.datapipelines.visualization.TemplateContractFacts
import co.datapipelines.visualization.VisualizationConfig
import co.datapipelines.visualization.VisualizationProperties
import co.datapipelines.visualization.VisualizationReader
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.visualization.VisualizationService
import co.datapipelines.visualization.VisualizationValidator
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionTemplate

/**
 * The visualization module's surface wiring (#10 L1b; the implementation spec's §1) — `web` is the assembling
 * layer and `visualization` ships no Spring configuration of its own, the [ParametersConfiguration] shape.
 *
 * ONE [VisualizationConfig], bound from `datapipelines.visualization.*` ([VisualizationProperties] — its
 * `toConfig()` enforces every bound, naming the key), feeds BOTH readers: the seven document bounds live in the
 * readers, so every surface that reads a body through these beans — REST and MCP alike — is bounded by the same
 * numbers.
 *
 * The ports are the product's existing answers, never a second copy:
 * - the template facts are `TemplateContractFacts.over(templateDryRenderer, templateVersionStatuses)` — the
 *   registry lookup and the status read the pipeline save path uses;
 * - the pipeline facts are [PipelineReleaseFactsReader] over the save-time [PipelineResolver], the published-
 *   endpoint [ReadOnlyPipelineRule] and the registry's script contract;
 * - the set facts read the one [ParameterSetRepository]; the visualization pins are the repository's own;
 * - the release cascade releases a DRAFT transform pin through the template's OWN [TemplateReleaser], and both
 *   services run their atomic work in a [TransactionTemplate] over the metadata transaction manager.
 *
 * The release gate (#352): the factory consumes the `ReleaseEvidence` bean [VisualizationTestConfiguration]
 * declares — [co.datapipelines.visualization.VisualizationReleaseEvidence], the production §11.4 gate. The
 * renderer validator is `RendererConfigValidators.default()` (`table`/`kpi` the house schemas) and a `chart`
 * document is judged whole by the validator's and the mechanical test's shared
 * [co.datapipelines.visualization.ChartDocumentRules] (the v1 JSON Schema, the save rules, the D-A table) — so save,
 * submit and release refuse the same documents.
 */
@Configuration
@EnableConfigurationProperties(VisualizationProperties::class)
class VisualizationConfiguration {
    @Bean
    fun visualizationConfig(properties: VisualizationProperties): VisualizationConfig = properties.toConfig()

    @Bean
    fun visualizationReader(config: VisualizationConfig): VisualizationReader = VisualizationReader(config)

    @Bean
    fun dashboardReader(config: VisualizationConfig): DashboardReader = DashboardReader(config)

    @Bean
    fun visualizationRepository(jdbc: NamedParameterJdbcTemplate): VisualizationRepository = VisualizationRepository(jdbc)

    @Bean
    fun dashboardRepository(jdbc: NamedParameterJdbcTemplate): DashboardRepository = DashboardRepository(jdbc)

    @Bean
    fun visualizationValidator(
        renderer: TemplateDryRenderer,
        statuses: TemplateVersionStatuses,
        renderers: RendererConfigValidator,
    ): VisualizationValidator = VisualizationValidator(TemplateContractFacts.over(renderer, statuses), renderers)

    /** The renderer config rules (`table`/`kpi`) behind the same port the mechanical test reads. */
    @Bean
    fun rendererConfigValidator(): RendererConfigValidator = RendererConfigValidators.default()

    /** The dashboard validator's pipeline port — [PipelineReleaseFactsReader], `application`'s implementation. */
    @Bean
    fun pipelineReleaseFacts(
        pipelines: PipelineResolver,
        readOnly: ReadOnlyPipelineRule,
        renderer: TemplateDryRenderer,
    ): PipelineReleaseFacts = PipelineReleaseFactsReader(pipelines, readOnly, renderer::scriptContract)

    /**
     * The pinned set's facts — #1135 D3: with its end-user reading, from the parameter engine's [EndUserReadings] over the
     * one dry-renderer bean the set validator reads (no service bean, so no cycle through the set's consumers); #1135 r5
     * F3: with the pickers an H2 datasource cannot serve, over the same bean and the contract's datasource port.
     */
    @Bean
    fun parameterSetFacts(
        sets: ParameterSetRepository,
        renderer: TemplateDryRenderer,
        datasources: co.datapipelines.pipeline.DatasourceRegistry,
    ): ParameterSetFacts =
        ParameterSetFacts.over(sets, EndUserReadings(renderer)::of) { workspaceId, body ->
            // #1135 r5 F3: each picker's own closure and datasource, read through the same dry-renderer bean.
            co.datapipelines.parameters.EndUserDatasources.unsupported(workspaceId, body, datasources) { ref ->
                renderer.bindReading(workspaceId, ref, co.datapipelines.parameters.SetEndUser.NAME)
            }
        }

    @Bean
    fun dashboardValidator(
        pipelines: PipelineReleaseFacts,
        sets: ParameterSetFacts,
        visualizations: VisualizationRepository,
        runtime: DashboardRuntimeConfig,
    ): DashboardValidator = dashboardRules(pipelines, sets, visualizations.pins, runtime)

    /**
     * O2 of the L1c pass — an import that lands RELEASED judges its pins by the RELEASE rules: the same
     * status read, set facts and pin facts the validators and the release paths use, one judge beside them.
     */
    @Bean
    fun artifactImportReleaseRules(
        statuses: TemplateVersionStatuses,
        sets: ParameterSetFacts,
        visualizations: VisualizationRepository,
    ): co.datapipelines.visualization.ArtifactImportReleaseRules =
        co.datapipelines.visualization.ArtifactImportReleaseRules(statuses, sets, visualizations.pins)

    @Bean
    @Suppress("LongParameterList") // the aggregate's ports ARE the wiring
    fun visualizationService(
        repository: VisualizationRepository,
        validator: VisualizationValidator,
        dashboards: DashboardRepository,
        authoring: AuthoringGuard,
        statuses: TemplateVersionStatuses,
        releaser: TemplateReleaser,
        evidence: ReleaseEvidence,
        transactionManager: PlatformTransactionManager,
        // #517 — every pin-affecting write under the workspace writer guard (release-dependencies §4.3).
        guard: ReleaseMutationGuard,
        // #873 §C.1 — the shared release planner, read per release (it holds this service's participant: no cycle).
        coordinator: org.springframework.beans.factory.ObjectProvider<co.datapipelines.web.release.ReleaseCoordinator>,
        // #873 §D.1 — the restore recheck walks the stored body's whole closure (the shared port) and its blocker bound.
        restoreGuard: co.datapipelines.pipeline.release.RestoreDependencyGuard,
        bounds: co.datapipelines.pipeline.release.ReleaseBounds,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): VisualizationService =
        VisualizationService(
            repository,
            validator,
            dashboards,
            authoring,
            statuses,
            templateReleaser = releaser,
            evidence = evidence,
            transactions = TransactionTemplate(transactionManager) as TransactionOperations,
            guard = guard,
            coordination =
                co.datapipelines.web.release.VisualizationReleaseParticipant
                    .coordination { coordinator.getObject() },
            restoreGuard = restoreGuard,
            maxBlockers = bounds.maxBlockers,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )

    @Bean
    @Suppress("LongParameterList") // the aggregate's ports ARE the wiring
    fun dashboardService(
        repository: DashboardRepository,
        validator: DashboardValidator,
        visualizations: VisualizationService,
        sets: ParameterSetFacts,
        authoring: AuthoringGuard,
        transactionManager: PlatformTransactionManager,
        guard: ReleaseMutationGuard,
        // #873 §C.1 — the shared release planner, read per release (it holds this service's participant: no cycle).
        coordinator: org.springframework.beans.factory.ObjectProvider<co.datapipelines.web.release.ReleaseCoordinator>,
        // #873 §D.1 — the restore recheck walks the stored body's whole closure (the shared port) and its blocker bound.
        restoreGuard: co.datapipelines.pipeline.release.RestoreDependencyGuard,
        bounds: co.datapipelines.pipeline.release.ReleaseBounds,
        lookupPreparation: DashboardLookupPreparation,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): DashboardService =
        DashboardService(
            repository,
            validator,
            visualizations,
            sets,
            authoring,
            transactions = TransactionTemplate(transactionManager) as TransactionOperations,
            guard = guard,
            coordination =
                co.datapipelines.web.release.DashboardReleaseParticipant
                    .coordination { coordinator.getObject() },
            restoreGuard = restoreGuard,
            maxBlockers = bounds.maxBlockers,
            lookupPreparation = lookupPreparation,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )

    /**
     * The transfer's template half (#10 L1c) — the port's web composition over [TemplateImportService], the
     * parameter-set transfer's composition. The transfer SERVICE lives in `modules/visualization`; only this
     * adapter needs the `web`-owned template import.
     */
    @Bean
    fun templateBundle(
        templates: co.datapipelines.templates.TemplateRepository,
        templateImport: co.datapipelines.web.templates.TemplateImportService,
        // #1234 — the trial of a lookup whose templates a dashboard import brings.
        lookupTrial: co.datapipelines.web.dashboards.LookupTrial,
    ): co.datapipelines.visualization.TemplateBundle =
        co.datapipelines.web.visualizations
            .TemplateBundleAdapter(templates, templateImport, lookupTrial)

    /**
     * The export/import acts of both families (rest-api §22/§23) — the import and the promotion receive bind
     * through BOTH readers, so the document bounds hold off the save path too (the L1c HIGH item). The
     * dashboard import runs in ONE transaction over the metadata manager (F1 of the L1c pass). The envelope
     * arrays' count ceiling is the operator's configured [VisualizationConfig] (C1 of the L1c-c round: the
     * constructor's default would silently stand in for the operator's value — the bean passes it explicitly,
     * and [co.datapipelines.web.config.ArtifactTransferConfigWiringTest] proves the override both ways
     * through this factory).
     */
    @Bean
    @Suppress("LongParameterList") // the aggregate's ports ARE the wiring
    fun artifactTransferService(
        visualizations: VisualizationService,
        dashboards: DashboardService,
        bundle: co.datapipelines.visualization.TemplateBundle,
        visualizationReader: VisualizationReader,
        dashboardReader: DashboardReader,
        transactionManager: PlatformTransactionManager,
        releaseRules: co.datapipelines.visualization.ArtifactImportReleaseRules,
        config: VisualizationConfig,
        guard: ReleaseMutationGuard,
        // #1234 — a lookup's import judges its dashboard over the visualizations it brings: the same ports, its own pins.
        pipelines: PipelineReleaseFacts,
        sets: ParameterSetFacts,
        runtime: DashboardRuntimeConfig,
    ): co.datapipelines.visualization.ArtifactTransferService =
        co.datapipelines.visualization
            .ArtifactTransferService(
                visualizations,
                dashboards,
                bundle,
                visualizationReader,
                dashboardReader,
                transactions = TransactionTemplate(transactionManager) as TransactionOperations,
                releaseRules = releaseRules,
                config = config,
                guard = guard,
                dashboardRules = { pins -> dashboardRules(pipelines, sets, pins, runtime) },
            )

    // L2: the validator's two runtime limits — the refresh deadline cap and the most distinct executions a refresh runs.
    private fun dashboardRules(
        pipelines: PipelineReleaseFacts,
        sets: ParameterSetFacts,
        pins: co.datapipelines.visualization.VisualizationPins,
        runtime: DashboardRuntimeConfig,
    ) = DashboardValidator(pipelines, sets, pins, runtime.maxRefreshSeconds, runtime.maxExecutionsPerRefresh)
}
