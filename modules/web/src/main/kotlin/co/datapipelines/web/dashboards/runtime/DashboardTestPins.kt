package co.datapipelines.web.dashboards.runtime

import co.datapipelines.executor.ExecutionTemplatePins
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateSnapshot
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.templates.captureSession
import co.datapipelines.templates.capturedTemplates
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.visualization.DashboardErrorCodes
import java.util.UUID

/** Collects all executable pins while the caller holds a consistent metadata read. */
internal class DashboardTestPins(
    private val pipelines: PipelineRepository,
    private val deserializer: PipelineDeserializer,
    private val templates: TemplateRepository,
) {
    data class Captured(
        val templates: ExecutionTemplatePins,
        val requirePipeline: (Pipeline, UUID, Int) -> Unit,
        val requireBodyHash: (UUID, Int, String) -> Unit,
    )

    private data class PipelinePin(
        val id: UUID,
        val version: Int,
    )

    private class PipelineContent(
        val pipeline: Pipeline,
        val hash: String?,
    )

    fun session(workspace: UUID): TemplateSnapshot = templates.captureSession(workspace)

    fun capture(
        workspace: UUID,
        dashboard: ResolvedDashboard,
        session: TemplateSnapshot,
    ): Captured {
        val allowDraft = dashboard.served.detail.status == PipelineVersionStatus.DRAFT
        val captured = capturedPipelines(workspace, dashboard, allowDraft)
        val roots = templateRoots(dashboard, captured.values.map { it.pipeline })
        val versions = capturedVersions(session, roots, allowDraft)
        val templatePins =
            ExecutionTemplatePins(capturedTemplates(workspace, versions)) { root ->
                checkClosure(workspace, root, versions, allowDraft)
            }
        return Captured(
            templatePins,
            requirePipeline = { body, id, version ->
                if (captured[PipelinePin(id, version)]?.pipeline != body) throw stale()
            },
            requireBodyHash = { id, version, hash ->
                if (captured[PipelinePin(id, version)]?.hash != hash) throw stale()
            },
        )
    }

    private fun checkClosure(
        workspace: UUID,
        root: TemplateRef,
        versions: Map<TemplateRef, TemplateVersion>,
        allowDraft: Boolean,
    ) {
        for (pin in closure(root, versions)) {
            val current = templates.findVersionDetail(workspace, pin.id, pin.version)
            if (current == null || !eligible(current.status, allowDraft)) throw unavailable()
            if (current.bodyHash != versions.getValue(pin).bodyHash) throw stale()
        }
    }

    private fun capturedPipelines(
        workspace: UUID,
        dashboard: ResolvedDashboard,
        allowDraft: Boolean,
    ): Map<PipelinePin, PipelineContent> {
        val captured = linkedMapOf<PipelinePin, PipelineContent>()
        val pending = ArrayDeque<PipelineNodeRef>()
        val seen = mutableSetOf<PipelineNodeRef>()
        dashboard.sources.values.forEach { root ->
            captured[PipelinePin(root.record.id, root.version)] = PipelineContent(root.executable.pipeline, root.executable.bodyHash)
            seen.add(PipelineNodeRef(root.record.name, root.version))
            root.executable.pipeline.nodes
                .mapNotNullTo(pending) { it.pipeline }
        }
        while (pending.isNotEmpty()) {
            val pin = pending.removeFirst()
            if (!seen.add(pin)) continue
            val (identity, content) = loadPipeline(workspace, pin, allowDraft)
            captured[identity] = content
            content.pipeline.nodes.mapNotNullTo(pending) { it.pipeline }
        }
        return captured
    }

    private fun loadPipeline(
        workspace: UUID,
        pin: PipelineNodeRef,
        allowDraft: Boolean,
    ): Pair<PipelinePin, PipelineContent> {
        val record = pipelines.findByNameAnyStatus(workspace, pin.name) ?: throw unavailable()
        val snapshot = pipelines.findExecutionSnapshot(workspace, record.id, pin.version)
        if (snapshot == null || !eligible(snapshot.status, allowDraft)) throw unavailable()
        return PipelinePin(record.id, pin.version) to PipelineContent(deserializer.readOrThrow(snapshot.bodyJson), snapshot.bodyHash)
    }

    private fun templateRoots(
        dashboard: ResolvedDashboard,
        sources: Collection<Pipeline>,
    ): Set<TemplateRef> =
        buildSet {
            sources.forEach { source -> source.nodes.mapTo(this) { it.template } }
            dashboard.visualizations.values.forEach { viz ->
                viz.body.transform
                    ?.template
                    ?.let { add(TemplateRef(it.name, it.version)) }
            }
            dashboard.set
                ?.body
                ?.parameters
                ?.mapNotNullTo(this) { it.source?.template }
            dashboard.served.body.endUserLookup
                ?.template
                ?.let(::add)
        }.filterTo(linkedSetOf()) { it.id.isNotBlank() }

    private fun capturedVersions(
        session: TemplateSnapshot,
        roots: Set<TemplateRef>,
        allowDraft: Boolean,
    ): Map<TemplateRef, TemplateVersion> {
        val pending = ArrayDeque(roots)
        val versions = linkedMapOf<TemplateRef, TemplateVersion>()
        while (pending.isNotEmpty()) {
            val ref = pending.removeFirst()
            if (ref in versions) continue
            val version = session.lookup(ref.id, ref.version) ?: throw unavailable()
            if (!eligible(version.status, allowDraft)) throw unavailable()
            versions[ref] = version
            version.imports.mapTo(pending) { TemplateRef(it.id, it.version) }
        }
        return versions
    }

    private fun closure(
        root: TemplateRef,
        versions: Map<TemplateRef, TemplateVersion>,
    ): Set<TemplateRef> {
        val pending = ArrayDeque(listOf(root))
        val seen = mutableSetOf<TemplateRef>()
        while (pending.isNotEmpty()) {
            val pin = pending.removeFirst()
            if (!seen.add(pin)) continue
            val version = versions[pin] ?: throw unavailable()
            version.imports.mapTo(pending) { TemplateRef(it.id, it.version) }
        }
        return seen
    }

    private fun eligible(
        status: PipelineVersionStatus,
        allowDraft: Boolean,
    ) = PipelineVersionStatus.eligibleForPointer(status, draftsEligible = allowDraft)

    private fun unavailable() =
        DatapipelinesException(DashboardErrorCodes.RUNTIME_DEPENDENCY_MISSING, "A dashboard dependency is unavailable.")

    private fun stale() =
        DatapipelinesException(DashboardErrorCodes.RUNTIME_CONFIGURATION_STALE, "Dashboard content changed after validation.")
}
