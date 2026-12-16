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
            "generations_changed",
        )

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

    fun unavailable(
        executionId: UUID,
        reason: String,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "The stored result of execution $executionId could not be read completely.",
        details =
            mapOf(
                "execution_id" to executionId.toString(),
                "reason" to (reason.takeIf(safeReasons::contains) ?: "storage_unavailable"),
            ),
    )
}
