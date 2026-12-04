package co.datapipelines.application.dependencies.parameterset

import co.datapipelines.application.dependencies.ArtifactReleaseProvider
import co.datapipelines.application.dependencies.IncomingArms
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.dependencies.StoredVersion
import co.datapipelines.application.dependencies.prerequisites.DatasourceEdges
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.parameters.ParameterSetVersion
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.templates.TemplateRepository
import java.util.UUID

/**
 * A parameter-set version as its provider resolves it: the stored [set] body, and the dialect wire token each
 * datasource-bearing selector's pinned template declares, by parameter index (#873 §F.2) — the `datasource_dialect`
 * requirement of its `PARAMETER_SOURCE_DATASOURCE` edge. An index is absent when its selector names no datasource, pins
 * no template, or pins a version that is not stored.
 */
data class ParameterSetReleaseBody(
    val set: ParameterSetBody,
    val selectorDialects: Map<Int, String> = emptyMap(),
)

/**
 * The parameter-set family's native provider (#873 G2; record §6 parameter set → template `PARAMETER_SOURCE_TEMPLATE`,
 * parameter set → datasource `PARAMETER_SOURCE_DATASOURCE`): a set version resolves by its name and exact version through
 * ONE batch read ([ParameterSetRepository.findVersionsByName]), and references, in parameter order, the selector template
 * of every parameter whose source names one, at `parameters[i].source.template` (the path the set's restore and release
 * refusals already spell), then every selector datasource at `parameters[i].source.datasource` ([DatasourceEdges]).
 *
 * The dialect a datasource edge requires is `PinRules`' rule — the selector's template runs against that datasource, so
 * the datasource must speak the template's dialect — read from the pinned template versions' stored rows in at most ONE
 * more batch statement per read ([TemplateRepository.findReleaseVersions]), issued only when a read set has a selector
 * that pins both a template and a datasource. The selector is never executed, the datasource never described.
 */
class ParameterSetReleaseProvider(
    private val sets: ParameterSetRepository,
    private val templates: TemplateRepository,
    ceiling: StatementCeiling,
    incoming: IncomingArms? = null,
) : ArtifactReleaseProvider<ParameterSetReleaseBody>(ReleaseFamily.PARAMETER_SET, ceiling, incoming) {
    override fun read(
        workspaceId: UUID,
        keys: List<Pair<String, Int>>,
        progress: ReadProgress,
    ): List<StoredVersion<ParameterSetReleaseBody>> {
        val stored = sets.findVersionsByName(workspaceId, keys, progress)
        val dialects = dialectsOf(workspaceId, stored, progress)
        return stored.map { version ->
            progress.unit()
            StoredVersion(
                identity = ReleaseNodeIdentity(workspaceId, ReleaseFamily.PARAMETER_SET, version.record.name, version.detail.version),
                entityUuid = version.record.id,
                name = version.record.name,
                status = version.detail.status,
                bodyHash = version.detail.bodyHash,
                currentVersion = version.record.currentVersion,
                body = ParameterSetReleaseBody(version.body, selectorDialects(version.body, dialects, progress)),
            )
        }
    }

    override fun references(
        stored: StoredVersion<ParameterSetReleaseBody>,
        work: WorkMeter,
    ): List<Reference> {
        val workspaceId = stored.identity.workspaceId
        val body = stored.body
        val references = ArrayList<Reference>()
        templatePins(workspaceId, body.set, work).forEach { (target, path) ->
            work.unit()
            references += reference(target, path)
        }
        DatasourceEdges.ofParameterSet(workspaceId, body.set, work, body.selectorDialects::get).forEach {
            work.unit()
            references += it
        }
        return references
    }

    /**
     * The dialect of every template a datasource-bearing selector of [stored] pins, keyed `(id, version)`: one statement,
     * or none. #523 r12: each parameter visited, each pinned template version and each template row is one unit of
     * [progress] (the template rows' bodies are read between two of its clock reads). #523 r16 (D69): the read takes the
     * set itself, never a copy; its keys are counted where the read prepares them.
     */
    private fun dialectsOf(
        workspaceId: UUID,
        stored: List<ParameterSetVersion>,
        progress: ReadProgress,
    ): Map<Pair<String, Int>, String> {
        val wanted = LinkedHashSet<Pair<String, Int>>()
        stored.forEach { version ->
            version.body.parameters.forEach { parameter ->
                progress.unit()
                val template = parameter.source?.takeIf { source -> source.datasource != null }?.template
                if (template != null) wanted += template.id to template.version
            }
        }
        if (wanted.isEmpty()) return emptyMap()
        val dialects = HashMap<Pair<String, Int>, String>()
        templates.findReleaseVersions(workspaceId, wanted, progress).forEach { row ->
            progress.unit()
            row.template.dialect?.let { dialects[row.template.id to row.template.version] = it.wire }
        }
        return dialects
    }

    companion object {
        /** Every selector-template occurrence of [body]: the exact template version and its field path, in parameter order. */
        fun templatePins(
            workspaceId: UUID,
            body: ParameterSetBody,
            work: WorkMeter = WorkMeter.NONE,
        ): List<Pair<ReleaseNodeIdentity, String>> =
            body.parameters.withIndex().mapNotNull { (index, parameter) ->
                work.unit()
                parameter.source?.template?.let { template ->
                    ReleaseNodeIdentity(workspaceId, ReleaseFamily.TEMPLATE, template.id, template.version) to
                        "parameters[$index].source.template"
                }
            }

        /**
         * The dialect each datasource-bearing selector of [body] requires, by parameter index, from [dialects], in
         * parameter order. #523 r16 (D69): the map is filled inside the counted pass, one unit per parameter, never
         * copied after it.
         */
        fun selectorDialects(
            body: ParameterSetBody,
            dialects: Map<Pair<String, Int>, String>,
            progress: ReadProgress = ReadProgress.NONE,
        ): Map<Int, String> {
            val byIndex = LinkedHashMap<Int, String>()
            body.parameters.forEachIndexed { index, parameter ->
                progress.unit()
                val template = parameter.source?.takeIf { it.datasource != null }?.template ?: return@forEachIndexed
                dialects[template.id to template.version]?.let { byIndex[index] = it }
            }
            return byIndex
        }
    }
}
