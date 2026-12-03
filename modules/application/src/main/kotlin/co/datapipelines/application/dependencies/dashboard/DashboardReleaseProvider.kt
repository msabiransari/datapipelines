package co.datapipelines.application.dependencies.dashboard

import co.datapipelines.application.dependencies.ArtifactReleaseProvider
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.dependencies.StoredVersion
import co.datapipelines.dependencies.Constraint
import co.datapipelines.dependencies.Reference
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.parameters.ParameterSetBody
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardRepository
import java.util.UUID

/**
 * The dashboard family's native provider (#873 G2; record §6 dashboard → parameter set / pipeline / visualization): a
 * dashboard version resolves by its name and exact version through ONE batch read
 * ([DashboardRepository.findVersionsByName]) and references, in body order, its parameter set at `parameter_set`, every
 * source pipeline at `sources[i].pipeline` and every visualization occurrence at `visualizations[i].visualization` — two
 * occurrences of one version are two edges to one node.
 *
 * The parameter-set edge carries the `parameter_names` constraint (R19, F8): the distinct set-parameter names the
 * `{parameter}` source bindings use, sorted (a source's bindings are a JSON object, whose key order JSONB storage does not
 * keep — so only a sorted list is a function of the body's meaning); a literal binding adds nothing, a repeated one adds its name once.
 * Record §6 constrains ONLY those bindings — `action_controls[].parameter`, `parameter_scopes`, `parameter_state` and the
 * layout's parameter placements name set parameters too and add no constraint (brief §What is verified).
 */
class DashboardReleaseProvider(
    private val dashboards: DashboardRepository,
    ceiling: StatementCeiling,
) : ArtifactReleaseProvider<DashboardBody>(ReleaseFamily.DASHBOARD, ceiling) {
    override fun read(
        workspaceId: UUID,
        keys: List<Pair<String, Int>>,
        progress: ReadProgress,
    ): List<StoredVersion<DashboardBody>> =
        dashboards.findVersionsByName(workspaceId, keys, progress).map { stored ->
            progress.unit()
            StoredVersion(
                identity = ReleaseNodeIdentity(workspaceId, ReleaseFamily.DASHBOARD, stored.record.name, stored.detail.version),
                entityUuid = stored.record.id,
                name = stored.record.name,
                status = stored.detail.status,
                bodyHash = stored.detail.bodyHash,
                currentVersion = stored.record.currentVersion,
                body = stored.body,
            )
        }

    override fun references(
        stored: StoredVersion<DashboardBody>,
        work: WorkMeter,
    ): List<Reference> {
        val workspaceId = stored.identity.workspaceId
        val body = stored.body
        val names = parameterNames(body, work)
        return pinsOf(workspaceId, body, work).map { (target, path) ->
            work.unit()
            val constrained = target.family == ReleaseFamily.PARAMETER_SET && names.isNotEmpty()
            val constraints = if (constrained) listOf(Constraint.ParameterNames(names)) else emptyList()
            reference(target, path, constraints)
        }
    }

    companion object {
        const val PARAMETER_SET_PATH = "parameter_set"

        /**
         * Every dependency occurrence of [body] in body order: the set, each source pipeline, each visualization. #523 r12:
         * each occurrence is one unit of [work] (nothing by default).
         */
        fun pinsOf(
            workspaceId: UUID,
            body: DashboardBody,
            work: WorkMeter = WorkMeter.NONE,
        ): List<Pair<ReleaseNodeIdentity, String>> {
            val pins = ArrayList<Pair<ReleaseNodeIdentity, String>>()
            body.parameterSet?.let {
                work.unit()
                pins += ReleaseNodeIdentity(workspaceId, ReleaseFamily.PARAMETER_SET, it.name, it.version) to PARAMETER_SET_PATH
            }
            body.sources.forEachIndexed { index, source ->
                work.unit()
                pins += ReleaseNodeIdentity(workspaceId, ReleaseFamily.PIPELINE, source.pipeline.name, source.pipeline.version) to
                    "sources[$index].pipeline"
            }
            body.visualizations.forEachIndexed { index, occurrence ->
                work.unit()
                val ref = occurrence.visualization
                pins += ReleaseNodeIdentity(workspaceId, ReleaseFamily.VISUALIZATION, ref.name, ref.version) to
                    "visualizations[$index].visualization"
            }
            return pins
        }

        /**
         * The `parameter_names` constraint's names: every `{parameter}` source binding's set parameter, distinct and sorted.
         * #523 r12: each source and each binding visited, and each comparison of the sort, is one unit of [work]; the sort's
         * copy finishes as a unit between two clock reads ([WorkMeter.check]). The names are the same whatever the meter.
         */
        fun parameterNames(
            body: DashboardBody,
            work: WorkMeter = WorkMeter.NONE,
        ): List<String> {
            val distinct = LinkedHashSet<String>()
            body.sources.forEach { source ->
                work.unit()
                source.parameters.values.forEach { binding ->
                    work.unit()
                    binding.parameter?.let { distinct += it }
                }
            }
            work.check()
            val sorted =
                distinct.sortedWith { a, b ->
                    work.unit()
                    a.compareTo(b)
                }
            work.check()
            return sorted
        }

        /**
         * A34 — the constraint names [set] does not declare: a dashboard edge whose set lacks a bound name violates its
         * constraint. The release planning walk evaluates it on every constrained edge ([ParameterNamesConstraint], #873
         * R3) and refuses at that edge; the tree route's display of the same fact is G4's. The save-time validator
         * already refuses such a body (`DashboardValidator`).
         */
        fun violations(
            names: List<String>,
            set: ParameterSetBody,
        ): List<String> {
            val declared = set.parameters.map { it.name }.toSet()
            return names.filter { it !in declared }
        }
    }
}
