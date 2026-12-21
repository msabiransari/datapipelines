package co.datapipelines.lake.maintenance.plan

import co.datapipelines.lake.profiles.LakeProfile
import co.datapipelines.lake.profiles.LakeProfileDocument
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Parses stored lake profile documents for one planner pass (#1015). A profile that fails validation with
 * [PipelineErrorCodes.Lake.PROFILE_INVALID] returns `null` so the caller skips only its tables while emitting
 * `lake.maintenance.plan_profile_invalid` at most once per profile id in this pass without values, exception text or a
 * throwable. Every row's current document is still parsed even after its id has warned, and every other exception
 * propagates unchanged.
 */
class PlanProfileReader {
    private val warned = HashSet<UUID>()

    fun parseOrNull(
        profileId: UUID,
        profileName: String,
        valuesJson: String,
    ): LakeProfile? =
        try {
            LakeProfileDocument.parse(valuesJson)
        } catch (failure: DatapipelinesException) {
            if (failure.code != PipelineErrorCodes.Lake.PROFILE_INVALID) throw failure
            if (warned.add(profileId)) {
                val diagnostic = LakeProfileDocument.refusalDiagnostic(failure)
                LOG.warn(
                    "event=lake.maintenance.plan_profile_invalid profile={} profile_id={} key={} rule={} bound={}",
                    profileName,
                    profileId,
                    diagnostic.key,
                    diagnostic.rule,
                    diagnostic.bound,
                )
            }
            null
        }

    companion object {
        private val LOG = LoggerFactory.getLogger(MaintenancePlanner::class.java)
    }
}
