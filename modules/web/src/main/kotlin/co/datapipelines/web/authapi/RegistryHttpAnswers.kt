package co.datapipelines.web.authapi

import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.web.api.ApiErrorResponse
import co.datapipelines.web.api.ApiResponse
import com.fasterxml.jackson.core.exc.StreamConstraintsException
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.server.ServletServerHttpRequest

/**
 * How both registry APIs answer a command (#1293 round 2, R2-D5, R2-D9). A pending closure answers `202` with
 * `Retry-After` and the five keys; its launch receipt goes only into the `X-Transition-Proof` header of the first answer,
 * never into a body. A repeat is answered from its receipt alone, with `replayed: true` and the class of the first answer.
 */
internal object RegistryHttpAnswers {
    const val TRANSITION_PROOF_HEADER = "X-Transition-Proof"

    private const val MAX_CAUSE_DEPTH = 8
    private const val INVALID_JSON_MESSAGE = "Request body could not be read. Use valid JSON with the declared field types."
    private val STRUCTURED_JSON = MediaType.parseMediaType("application/*+json")

    fun unreadableBody(
        error: Exception,
        code: String,
    ): ResponseEntity<Any> {
        val exceededLimits = generateSequence<Throwable>(error) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is StreamConstraintsException }
        val message =
            if (exceededLimits) {
                "Request body could not be read: JSON exceeds a nesting depth, string length or number length limit."
            } else {
                INVALID_JSON_MESSAGE
            }
        return malformedBody(code, message)
    }

    /** Spring MVC can resolve an unsupported optional DELETE body as absent. Keep the registry error for a supplied body. */
    fun unsupportedDeleteBody(
        request: HttpServletRequest,
        code: String,
    ): ResponseEntity<Any>? {
        val contentLength = request.contentLengthLong
        if (contentLength == 0L) return null
        val type = ServletServerHttpRequest(request).headers.contentType
        if (type == null && contentLength < 0 && request.getHeader(HttpHeaders.TRANSFER_ENCODING) == null) return null
        return if (type != null && (MediaType.APPLICATION_JSON.includes(type) || STRUCTURED_JSON.includes(type))) {
            null
        } else {
            malformedBody(code, INVALID_JSON_MESSAGE)
        }
    }

    private fun malformedBody(
        code: String,
        message: String,
    ): ResponseEntity<Any> =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .contentType(MediaType.APPLICATION_JSON)
            .cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse.of(code = code, message = message, details = mapOf("reason" to "malformed_json")))

    fun <T> respond(
        outcome: RegistryCommandOutcome<T>,
        serialize: (T) -> Any?,
    ): ResponseEntity<Any> =
        when (outcome) {
            is RegistryCommandOutcome.Applied -> {
                ResponseEntity.status(outcome.status).cacheControl(CacheControl.noStore()).body(ApiResponse.of(serialize(outcome.value)))
            }

            is RegistryCommandOutcome.Pending -> {
                val builder =
                    ResponseEntity
                        .status(RegistryCommandOutcome.HTTP_ACCEPTED)
                        .cacheControl(CacheControl.noStore())
                        .header(HttpHeaders.RETRY_AFTER, outcome.retryAfterSeconds.toString())
                outcome.proof?.let { builder.header(TRANSITION_PROOF_HEADER, it) }
                builder.body(ApiResponse.of(pendingBody(outcome)))
            }

            is RegistryCommandOutcome.Replayed -> {
                replayed(outcome)
            }

            is RegistryCommandOutcome.Rejected -> {
                rejected(outcome)
            }
        }

    private fun rejected(outcome: RegistryCommandOutcome.Rejected): ResponseEntity<Any> {
        val builder = ResponseEntity.status(outcome.status).cacheControl(CacheControl.noStore())
        val transitionId = outcome.transitionId
        return if (transitionId == null) {
            builder.body(ApiErrorResponse.of(code = outcome.code, message = outcome.message, details = mapOf("reason" to outcome.reason)))
        } else {
            builder.body(
                ApiResponse.of(
                    mapOf(
                        "replayed" to false,
                        "state" to "rejected",
                        "transition_id" to transitionId.toString(),
                        "reason" to outcome.reason,
                    ),
                ),
            )
        }
    }

    private fun replayed(outcome: RegistryCommandOutcome.Replayed): ResponseEntity<Any> {
        val builder = ResponseEntity.status(outcome.status).cacheControl(CacheControl.noStore())
        outcome.pending?.let { builder.header(HttpHeaders.RETRY_AFTER, it.retryAfterSeconds.toString()) }
        val body =
            buildMap {
                put("replayed", true)
                put("state", outcome.state.lowercase())
                put("transition_id", outcome.transitionId?.toString())
                outcome.result?.let { put("result", mapOf("id" to it.id.toString(), "state" to it.state, "revision" to it.revision)) }
                outcome.reason?.let { put("reason", it) }
                outcome.pending?.let { putAll(pendingBody(it)) }
            }
        return builder.body(ApiResponse.of(body))
    }

    private fun pendingBody(pending: RegistryCommandOutcome.Pending): Map<String, Any?> =
        mapOf(
            "transition_id" to pending.transitionId.toString(),
            "state" to "pending",
            "expected_revision" to pending.expectedRevision,
            "retry_after" to pending.retryAfterSeconds,
            "status_url" to pending.statusUrl,
        )
}
