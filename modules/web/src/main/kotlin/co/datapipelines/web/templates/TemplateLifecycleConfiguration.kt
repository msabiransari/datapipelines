package co.datapipelines.web.templates

import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.templates.TemplateDraftService
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidator
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate

/**
 * The version-lifecycle services of the template surface (versioning.md §5/§6).
 *
 * Lives here rather than in `web/config` because that package is owned by a parallel lane
 * this round; the beans are exactly what `DomainConfiguration` would declare for these
 * services — constructor wiring of existing beans, no new dependencies — and the placement
 * is a named crossing in the round's handback, to be normalized into `web/config` when the
 * lanes merge.
 */
@Configuration
class TemplateLifecycleConfiguration {
    @Bean
    fun templateDraftService(
        templates: TemplateRepository,
        authoring: AuthoringGuard,
        // 7e — the citation rows the write lands `implements` in (inherit or replace).
        citations: co.datapipelines.templates.TemplateImplementsRepository,
        // #841 (G0, #744) — the reference re-check, the metadata transaction and the workspace writer guard every
        // create and draft write (and the MCP sole-draft purge) acquires first.
        validator: TemplateValidator,
        transactionManager: org.springframework.transaction.PlatformTransactionManager,
        guard: co.datapipelines.pipeline.release.ReleaseMutationGuard,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): TemplateDraftService =
        TemplateDraftService(
            templates,
            authoring,
            citations,
            validator = validator,
            transactions =
                org.springframework.transaction.support
                    .TransactionTemplate(transactionManager),
            guard = guard,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )

    @Bean
    fun parameterSetTemplatePins(jdbc: NamedParameterJdbcTemplate): co.datapipelines.parameters.ParameterSetTemplatePins =
        co.datapipelines.parameters.ParameterSetTemplatePins(jdbc)

    /**
     * #194 lane D — the COMBINED reverse arrow as ONE bean: the template screen's model, the
     * web delete guards and the MCP tool bean all consume it (the record's §8.4). Since #877 §C
     * an adapter over the template family's inverse arms (`findIncoming`, the registry read at
     * the first question — no bean cycle); [usage] answers only its not-found refusal.
     */
    @Bean
    fun templateUsage(
        dependencyFamilyRegistry: org.springframework.beans.factory.ObjectProvider<co.datapipelines.dependencies.FamilyRegistry>,
        usage: co.datapipelines.templates.TemplateUsageService,
    ): co.datapipelines.application.templates.TemplateUsage =
        co.datapipelines.application.templates.TemplateUsage(
            co.datapipelines.application.dependencies
                .RegistryIncomingRows(dependencyFamilyRegistry::getObject),
            usage,
        )

    @Bean
    @Suppress("LongParameterList") // a bean factory: one parameter per injected collaborator of the service
    fun templateReleaseService(
        templates: TemplateRepository,
        validator: TemplateValidator,
        authoring: AuthoringGuard,
        // The guards cover pipeline, parameter-set (#194 lane D) and visualization (#320) pins — one composed answer.
        usage: co.datapipelines.application.templates.TemplateUsage,
        // #517 — the workspace writer guard every lifecycle verb acquires first.
        guard: co.datapipelines.pipeline.release.ReleaseMutationGuard,
        // #873 §C.1 — the shared release planner, read per release (it holds this service's participant: no cycle).
        coordinator: org.springframework.beans.factory.ObjectProvider<co.datapipelines.web.release.ReleaseCoordinator>,
        // #873 §D.2 — a restore rechecks the stored body's whole import closure (the shared port) and its blocker bound.
        restoreGuard: co.datapipelines.pipeline.release.RestoreDependencyGuard,
        bounds: co.datapipelines.pipeline.release.ReleaseBounds,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): TemplateReleaseService =
        TemplateReleaseService(
            templates,
            validator,
            authoring,
            usage,
            guard,
            coordination =
                co.datapipelines.web.release.TemplateReleaseParticipant
                    .coordination { coordinator.getObject() },
            restoreGuard = restoreGuard,
            maxBlockers = bounds.maxBlockers,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )
}
