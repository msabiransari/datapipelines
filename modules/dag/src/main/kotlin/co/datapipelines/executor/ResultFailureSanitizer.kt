package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.dao.DataAccessException
import java.util.UUID

internal object ResultFailureSanitizer {
    private val safeReasons =
        setOf(
            "storage_unavailable",
            "content_unreadable",
            "budget_store_unavailable",
            "binding_unconfirmed",
            "execution_unrecorded",
            "grant_withdrawn",
            "attempt_unconfirmed",
            "generation_churn",
            "authority_unavailable",
        )

    /** [reason] when a caller may be told it, otherwise the general one. */
    fun safeReason(reason: String?): String = reason?.takeIf(safeReasons::contains) ?: "storage_unavailable"

    fun sanitize(
        executionId: UUID,
        failure: Throwable,
    ): Throwable =
        when {
            failure is DataAccessException -> {
                unavailable(executionId, "storage_unavailable")
            }

            failure is DatapipelinesException && failure.code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE -> {
                unavailable(executionId, failure.details["reason"] as? String ?: "storage_unavailable")
            }

            else -> {
                failure
            }
        }

    fun sanitizeWrite(
        executionId: UUID,
        failure: Throwable,
    ): Throwable =
        when {
            failure is DataAccessException ||
                (failure is DatapipelinesException && failure.code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) -> {
                DatapipelinesException(
                    code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
                    message = WRITE_UNAVAILABLE_MESSAGE,
                    details =
                        mapOf(
                            "execution_id" to executionId.toString(),
                            "reason" to "storage_unavailable",
                        ),
                )
            }

            else -> {
                failure
            }
        }

    fun isStorageFailure(
        mapped: MappedError,
        original: Throwable,
    ): Boolean =
        mapped.code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE ||
            (original is DatapipelinesException && original.code == PipelineErrorCodes.Result.STORAGE_UNAVAILABLE) ||
            (original is DataAccessException && mapped.details["phase"] == NodePhase.MATERIALIZE.name.lowercase())

    fun sanitizeNodeError(
        executionId: UUID,
        nodeId: String,
        mapped: MappedError,
    ): MappedError {
        val reason = safeReason(mapped.details["reason"] as? String)
        val phase = mapped.details["phase"] as? String
        val details =
            buildMap {
                put("execution_id", executionId.toString())
                put("reason", reason)
                put("node_id", nodeId)
                if (phase != null) put("phase", phase)
            }
        return MappedError(
            code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            message = WRITE_UNAVAILABLE_MESSAGE,
            details = details,
            node = mapped.node,
            sql = mapped.sql,
            exception = null,
        )
    }

    fun nodeException(mapped: MappedError): DatapipelinesException =
        DatapipelinesException(
            code = mapped.code,
            message = mapped.message,
            details = mapped.details,
        )

    fun unavailable(
        executionId: UUID,
        reason: String,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The stored result of execution $executionId could not be read completely.",
        details =
            mapOf(
                "execution_id" to executionId.toString(),
                "reason" to safeReason(reason),
            ),
    )

    private const val WRITE_UNAVAILABLE_MESSAGE = "Result storage is unavailable; the caller result could not be stored."
}
