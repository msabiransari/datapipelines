package co.datapipelines.executor

import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.ColumnSchema
import java.time.Instant
import java.util.UUID

/** Which surface family an execution was started for; the two never read each other's route pin. */
enum class ResultAudience(
    val wire: String,
) {
    /** A signed-in person, an agent or a schedule working inside the workspace. */
    WORKSPACE("workspace"),

    /** The holder of a published endpoint's key. */
    ENDPOINT("endpoint"),
    ;

    companion object {
        fun fromWire(wire: String): ResultAudience = entries.single { it.wire == wire }
    }
}

/**
 * The authorization and route pins a run was started under (#1288 A.2), kept with its result so every later read is
 * judged against THEM and not against whatever route the reader happens to use.
 *
 * Built by the surface that authorized the run ([ExecuteRequest.resultAccess]); nothing in it comes from a header or a
 * body field. [scope] and [revisions] are the decision's own facts (tenant or business scope, role, context and grant
 * revisions) and are empty on a surface that has none.
 */
data class ResultAccessPins(
    val callerId: UUID,
    val actorId: UUID,
    val workspaceId: UUID,
    val audience: ResultAudience,
    val method: String,
    /** The normalized concrete business path for a published endpoint. */
    val normalizedRoute: String,
    val operationId: String,
    val operationVersion: Int,
    val scope: Map<String, String> = emptyMap(),
    val revisions: Map<String, String> = emptyMap(),
    val keyId: String? = null,
    val policyGranted: Boolean = false,
) {
    companion object {
        /** The pins of a run started inside the workspace: the pipeline itself is the operation. */
        fun workspaceRun(request: ExecuteRequest): ResultAccessPins =
            ResultAccessPins(
                callerId = request.userId,
                actorId = request.userId,
                workspaceId = request.workspaceId,
                audience = ResultAudience.WORKSPACE,
                method = request.triggeredVia.name,
                normalizedRoute = "/pipelines/{id}/execute",
                operationId = "pipeline:${request.pipelineId}",
                operationVersion = request.pipelineVersion,
            )
    }
}

/** The exact released or drafted content a run executed. */
data class PinnedResource(
    val pipelineId: UUID,
    val pipelineVersion: Int,
    val bodyHash: String? = null,
)

/** What the local retention policy needs to judge the content again without reading its stored header. */
data class ResultAttribution(
    val triggeredVia: String,
    val correlationId: UUID? = null,
    val keyKind: String? = null,
    val profile: ResultRetentionProfile? = null,
    val pipelineName: String? = null,
    val bodyHash: String? = null,
    val writtenAt: Instant? = null,
)

/** One execution's binding to its content: one `execution_result_references` row. */
data class ExecutionResultBinding(
    val executionId: UUID,
    val reference: ResultReference,
    val pins: ResultAccessPins,
    val resource: PinnedResource,
    val attribution: ResultAttribution,
    val expiresAt: Instant,
)

/** The success facts committed together with the binding. */
data class BoundSuccess(
    val completedAt: Instant,
    val durationMs: Long,
    val rowCount: Long,
    val sizeBytes: Long,
    val schema: List<ColumnSchema>,
    /**
     * False for a child whose family has not committed yet (#1035): the binding is written and the row stays
     * `RUNNING`, so no reader reaches it until the root's settlement decides the status.
     */
    val settlesStatus: Boolean = true,
)

/** The durable result of reconciling an ambiguous binding write. */
enum class BindingSettlement {
    Bound,
    FencedFailed,
    FencedUnavailable,
    Unconfirmed,
}

/** What is known about where an execution's content lives. */
sealed interface ResultLocation {
    /** The execution was admitted before references existed: its content, if any, is under its own UUID. */
    data class Legacy(
        val reference: ResultReference.ExecutionSpecific,
    ) : ResultLocation

    data class Bound(
        val binding: ExecutionResultBinding,
    ) : ResultLocation

    /** The original authorization stays available even when there is no content binding. */
    data class Admitted(
        val executionId: UUID,
        val pins: ResultAccessPins,
        val referenceRequired: Boolean,
    ) : ResultLocation

    /**
     * The execution needs a binding and has none: it did not succeed, or its binding was removed long after the
     * content expired. Never read as a [Legacy] one.
     */
    data object Unbound : ResultLocation
}

/**
 * Binds executions to their stored content and finds it again (#1288): the only way from an execution id to a
 * [ResultReference] other than the run's own.
 */
interface ResultBindings {
    /**
     * Commits [binding] and the execution's success together, or neither.
     *
     * A run another instance's sweep recorded as lost is still its own: its success replaces that record.
     *
     * @return false when the execution has ended or is not one that may be bound; nothing was written.
     * @throws org.springframework.dao.DataAccessException when the metadata database did not confirm the write.
     */
    fun bindSuccess(
        binding: ExecutionResultBinding,
        success: BoundSuccess,
    ): Boolean

    /** Resolves a binding acknowledgement against the execution row before returning a terminal outcome. */
    fun settleBinding(
        executionId: UUID,
        success: BoundSuccess,
        commitConfirmed: Boolean,
    ): BindingSettlement = BindingSettlement.Unconfirmed

    fun locate(executionId: UUID): ResultLocation

    /** Deletes at most [limit] bindings whose content expired before [cutoff]; returns how many. */
    fun deleteExpiredBefore(
        cutoff: Instant,
        limit: Int,
    ): Int

    companion object {
        /**
         * For an executor built without a metadata database (unit tests, the measurement harness): every execution
         * owns its content under its own id. The application wires [ExecutionResultReferenceRepository].
         */
        val EXECUTION_OWNED: ResultBindings =
            object : ResultBindings {
                override fun bindSuccess(
                    binding: ExecutionResultBinding,
                    success: BoundSuccess,
                ): Boolean = true

                override fun locate(executionId: UUID): ResultLocation =
                    ResultLocation.Legacy(ResultReference.ExecutionSpecific(executionId))

                override fun deleteExpiredBefore(
                    cutoff: Instant,
                    limit: Int,
                ): Int = 0
            }
    }
}
