package co.datapipelines.web.pipelines

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.templates.TemplateUsage
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.ExclusiveDraftTemplates
import co.datapipelines.pipeline.KeptDraftTemplate
import co.datapipelines.pipeline.PipelineDraftService
import co.datapipelines.pipeline.PipelineReleaseService
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.PipelineVersionConsumers
import co.datapipelines.pipeline.ReleaseCheckGate
import co.datapipelines.pipeline.TemplateIds
import co.datapipelines.pipeline.TemplateReleaser
import co.datapipelines.pipeline.TemplateReviewMarks
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.pipeline.release.PipelineReleaseCoordination
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.templates.TemplateRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The pipeline aggregate's service and the version-lifecycle collaborators it composes
 * (versioning.md §5/§9, ARCH-AUDIT S5).
 *
 * All three classes live in `pipeline-contract` since 056; this is the assembly, and it lives in
 * `web` because `web` is the aggregation layer (module-structure §5.9) — `pipeline-contract`
 * ships no Spring configuration of its own, exactly as `DomainConfiguration` already declares its
 * repository.
 *
 * [PipelineService] is a **single bean shared by both surfaces**: the REST controllers, the UI
 * controllers and — through `mcp-server`'s autoconfiguration — the pipeline MCP tools all take
 * this one instance. That sharing is what makes S2's D1/D2/D6 duplication structurally impossible
 * to reintroduce rather than merely absent today.
 */
@Configuration
class PipelineLifecycleConfiguration {
    @Bean
    fun pipelineDraftService(
        pipelines: PipelineRepository,
        authoring: AuthoringGuard,
    ): PipelineDraftService = PipelineDraftService(pipelines, authoring)

    /**
     * The `templates` half of the release gate (versioning §6), as the port `pipeline-contract`
     * declares: `templates` depends on `pipeline-contract`, so the arrow cannot be reversed and
     * the aggregation layer supplies the one fact the gate needs.
     */
    @Bean
    fun templateVersionStatuses(templates: TemplateRepository): TemplateVersionStatuses =
        TemplateVersionStatuses { workspaceId, templateId, version ->
            templates.findVersionStatus(workspaceId, templateId, version)
        }

    /**
     * #733 — a restore tells a missing template from a missing version by the ENTITY row, as the port
     * `pipeline-contract` declares: the [templateVersionStatuses] arrangement, over `templates.existsId`.
     */
    @Bean
    fun templateIds(templates: TemplateRepository): TemplateIds =
        TemplateIds { workspaceId, templateId ->
            templates.existsId(workspaceId, templateId)
        }

    /**
     * The release cascade's write (versioning §5.3 precondition 2, 142), as the port
     * `pipeline-contract` declares — the same module-arrow arrangement as
     * [templateVersionStatuses], now for the one WRITE the parameter-set and visualization
     * releases ask of `templates` (the pipeline's own release cascades through the release
     * coordinator's template participant since #877 §E.3). It rides [TemplateReleaseService.releasePinned], i.e. the template's own
     * release path: one implementation of "release a template", so the direct verb
     * (`POST /api/v1/templates/release`, the template dialog) and the cascaded one cannot
     * drift. Wrapped here rather than moved down to `application`: that module is for
     * cross-aggregate use cases and does not depend on `templates` today, and the service
     * is a single-aggregate lifecycle service exactly like `PipelineReleaseService` — the
     * port is the seam, not a relocation.
     */
    @Bean
    fun templateReleaser(releases: co.datapipelines.web.templates.TemplateReleaseService): TemplateReleaser =
        TemplateReleaser { workspaceId, templateId, version, actor ->
            val released = releases.releasePinned(workspaceId, templateId, version, actor)
            co.datapipelines.pipeline.TemplateRef(released.detail.templateId, released.detail.version)
        }

    /**
     * 7e — "which pinned template versions cite a retired fact?" (transform-nodes design §8.2),
     * as the port `pipeline-contract` declares — the [templateVersionStatuses] arrangement. It
     * rides the templates module's citation read, whose SQL is the SAME expression every template
     * projection's `needs_review` comes from, so the release warning, the dialog row and the
     * explorer's marker cannot disagree.
     */
    @Bean
    fun templateReviewMarks(citations: co.datapipelines.templates.TemplateImplementsRepository): TemplateReviewMarks =
        TemplateReviewMarks { workspaceId, pins -> citations.retiredCitations(workspaceId, pins) }

    @Bean
    @Suppress("LongParameterList") // one collaborator per release precondition and port
    fun pipelineReleaseService(
        pipelines: PipelineRepository,
        validator: PipelineValidator,
        authoring: AuthoringGuard,
        checkGate: ReleaseCheckGate,
        reviewMarks: TemplateReviewMarks,
        dashboards: PipelineVersionConsumers,
        // #786 B.4 — the live API versions and schedules that pin a draft refuse its purge (record §14, A39).
        endpointVersions: co.datapipelines.pipeline.EndpointVersionConsumers,
        schedules: co.datapipelines.pipeline.ScheduleConsumers,
        pages: co.datapipelines.pipeline.PipelinePageReferences,
        resultPolicyGate: co.datapipelines.pipeline.ResultPolicyGate,
    ): PipelineReleaseService =
        PipelineReleaseService(
            pipelines,
            validator,
            authoring,
            checkGate = checkGate,
            reviewMarks = reviewMarks,
            dashboards = dashboards,
            endpointVersions = endpointVersions,
            schedules = schedules,
            pages = pages,
            resultPolicyGate = resultPolicyGate,
        )

    /**
     * The entity purge's exclusive-draft-templates offer (versioning §3.5, 101), as the port
     * `pipeline-contract` declares — the same module-arrow arrangement as
     * [templateVersionStatuses] above.
     */
    @Bean
    fun exclusiveDraftTemplates(
        templates: TemplateRepository,
        usage: TemplateUsage,
    ): ExclusiveDraftTemplates =
        object : ExclusiveDraftTemplates {
            /**
             * The templates module's statement answers "no OTHER PIPELINE pins it" (R12: every stored version of
             * every other pipeline). A parameter set or a visualization that pins the draft template is an inbound
             * edge that statement cannot see — #320 found the offer deleting a set's template — so the candidates
             * are judged here, over the whole workspace, by the same [TemplateUsage] evidence every other guard reads —
             * since #877 §D the importing templates' arm as well.
             */
            private fun blockers(
                workspaceId: java.util.UUID,
                templateId: String,
            ): Map<String, List<String>> =
                buildMap {
                    usage
                        .referencedAnywhere(workspaceId, LensedView.EVERYTHING, templateId)
                        .map { it.setName }
                        .distinct()
                        .takeIf { it.isNotEmpty() }
                        ?.let { put("referencing_parameter_sets", it) }
                    usage
                        .visualizationsReferencedAnywhere(workspaceId, LensedView.EVERYTHING, templateId)
                        .map { it.name }
                        .distinct()
                        .takeIf { it.isNotEmpty() }
                        ?.let { put("referencing_visualizations", it) }
                    // #877 §D: a template version that imports ANY version of the draft is an inbound edge too (rule 3,
                    // a discarded importer included — a restore would dangle its import).
                    usage
                        .importedBy(workspaceId, templateId, null, co.datapipelines.pipeline.inverse.InverseScope.ANY)
                        .map { it.importerName }
                        .distinct()
                        .takeIf { it.isNotEmpty() }
                        ?.let { put("referencing_templates", it) }
                    usage
                        .dashboardsReferencedAnywhere(workspaceId, LensedView.EVERYTHING, templateId)
                        .map { it.name }
                        .distinct()
                        .takeIf { it.isNotEmpty() }
                        ?.let { put("referencing_dashboards", it) }
                }

            override fun exclusiveIds(
                workspaceId: java.util.UUID,
                pipelineId: java.util.UUID,
            ) = templates
                .exclusiveDraftTemplateIds(workspaceId, pipelineId)
                .filter { blockers(workspaceId, it).isEmpty() }

            override fun keptIds(
                workspaceId: java.util.UUID,
                pipelineId: java.util.UUID,
            ) = templates.exclusiveDraftTemplateIds(workspaceId, pipelineId).mapNotNull { id ->
                blockers(workspaceId, id).takeIf { it.isNotEmpty() }?.let { KeptDraftTemplate(id, it) }
            }

            override fun purge(
                workspaceId: java.util.UUID,
                templateId: String,
            ) {
                // The offered set was verified draft-only and exclusively pinned at offer
                // time, and the sole pinner (the purged pipeline) is already gone; the
                // entity delete cascades its one version row. A set or a visualization that
                // pinned it since the offer refuses here, and the caller's transaction rolls
                // the whole purge back (the port's contract).
                val pinned = blockers(workspaceId, templateId)
                if (pinned.isNotEmpty()) {
                    throw co.datapipelines.typesystem.DatapipelinesException(
                        code = co.datapipelines.pipeline.PipelineErrorCodes.Template.IN_USE,
                        message =
                            if ("referencing_dashboards" in pinned) {
                                "Template '$templateId' is now pinned by another artifact and cannot be purged."
                            } else {
                                "Template '$templateId' is now pinned by another parameter set or visualization; it is not purged."
                            },
                        details = mapOf<String, Any>("template_id" to templateId) + pinned,
                    )
                }
                if (!templates.deleteTemplateRow(workspaceId, templateId)) {
                    throw co.datapipelines.typesystem.DatapipelinesException(
                        code = co.datapipelines.pipeline.PipelineErrorCodes.Template.NOT_FOUND,
                        message = "Template '$templateId' no longer exists; the exclusive-template purge raced.",
                        details = mapOf("template_id" to templateId),
                    )
                }
            }
        }

    @Bean
    @Suppress("LongParameterList") // one collaborator per seam; #517 added the release coordinator and the writer guard
    fun pipelineService(
        pipelines: PipelineRepository,
        validator: PipelineValidator,
        drafts: PipelineDraftService,
        releases: PipelineReleaseService,
        authoring: AuthoringGuard,
        draftTemplates: ExclusiveDraftTemplates,
        // #320 — the dashboards that pin a release: `pipeline.version.pinned`'s `referencing_dashboards`.
        dashboards: PipelineVersionConsumers,
        // #786 B.4 — the live API versions and schedules that pin a version refuse its discard or purge (record §14, A39).
        endpointVersions: co.datapipelines.pipeline.EndpointVersionConsumers,
        schedules: co.datapipelines.pipeline.ScheduleConsumers,
        pages: co.datapipelines.pipeline.PipelinePageReferences,
        // #517 — every release through the one coordinator; every pin-affecting verb under the workspace writer guard.
        coordination: PipelineReleaseCoordination,
        guard: ReleaseMutationGuard,
        // #517 round three — a restore rechecks its outbound pins under the guard: template statuses uncached, the bound.
        templateStatuses: TemplateVersionStatuses,
        // #733 — the entity row, to tell a missing template from a missing version.
        templateIds: TemplateIds,
        bounds: ReleaseBounds,
        // #873 §D.3 — the restore recheck walks below every live pin (the shared port, bound in ReleaseConfiguration).
        restoreGuard: co.datapipelines.pipeline.release.RestoreDependencyGuard,
        resultPolicyGate: co.datapipelines.pipeline.ResultPolicyGate,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): PipelineService =
        PipelineService(
            pipelines,
            validator,
            drafts,
            releases,
            authoring,
            draftTemplates,
            dashboards,
            endpointVersions = endpointVersions,
            schedules = schedules,
            pages = pages,
            coordination = coordination,
            guard = guard,
            templateStatuses = templateStatuses,
            templateIds = templateIds,
            maxBlockers = bounds.maxBlockers,
            restoreGuard = restoreGuard,
            resultPolicyGate = resultPolicyGate,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )
}
