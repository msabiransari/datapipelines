package co.datapipelines.pipeline

import java.util.UUID

/**
 * Local result-retention policy gate evaluated at release, restore, activation (switchCurrent),
 * import, and promotion receipt (#1287).
 *
 * Lives as a port in `pipeline-contract` because `pipeline-contract` does not read deployment
 * configuration; `web` wires the real implementation backed by `ResultRetentionPolicy`.
 */
fun interface ResultPolicyGate {
    /**
     * Enforces local result retention policy before release or activation (400
     * [PipelineErrorCodes.Validation.RESULT_POLICY_INVALID]).
     */
    fun requireForReleaseOrActivation(
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        resultSettings: ResultSettings?,
    )

    companion object {
        /** No-op default for unit tests that do not wire deployment retention configuration. */
        val ALLOW_ALL = ResultPolicyGate { _, _, _, _ -> }
    }
}
