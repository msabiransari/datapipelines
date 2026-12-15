package co.datapipelines.web.api

import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * The error envelope (rest-api.md §4.2), byte-identical to the one `auth`'s
 * [co.datapipelines.auth.AuthErrorWriter] emits from the filter chain — the same shape whether a
 * request is rejected before or after handler resolution.
 */
data class ApiErrorResponse(
    @field:JsonProperty("schema_version") @get:JsonProperty("schema_version") @param:JsonProperty("schema_version")
    val schemaVersion: Int,
    @field:JsonProperty("correlation_id") @get:JsonProperty("correlation_id") @param:JsonProperty("correlation_id")
    val correlationId: String,
    @field:JsonProperty("error") @get:JsonProperty("error") @param:JsonProperty("error")
    val error: ApiErrorBody,
) {
    companion object {
        /** Builds the envelope for [code], filling `user_message` and `doc_url` from the catalog. */
        fun of(
            code: String,
            message: String,
            details: Map<String, Any?> = emptyMap(),
            userMessage: String? = null,
        ): ApiErrorResponse =
            ApiErrorResponse(
                schemaVersion = ApiResponse.SCHEMA_VERSION,
                correlationId = CorrelationId.current(),
                error =
                    ApiErrorBody(
                        code = code,
                        message = message,
                        userMessage = userMessage ?: streamScopeUserMessage(code, details) ?: ApiErrorCatalog.userMessageFor(code),
                        details = details,
                        docUrl = ApiErrorCatalog.docUrl(code),
                    ),
            )

        /**
         * The person sentence for a concurrent-streams refusal at one of the new scopes (#1136).
         * Fires only when the caller omitted a user message; the `user` scope and the request-rate
         * window keep the catalog's default byte for byte.
         */
        private fun streamScopeUserMessage(
            code: String,
            details: Map<String, Any?>,
        ): String? {
            if (code != PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED) return null
            if (details["window"] != "concurrent_streams") return null
            return when (details["scope"] as? String) {
                StreamLimitScope.END_USER.wire -> "Too many dashboards are loading for this person. Try again in a moment."
                StreamLimitScope.KEY.wire -> "Too many dashboards are loading in this application. Try again in a moment."
                else -> null
            }
        }
    }
}

/** The `error` object of [ApiErrorResponse] (rest-api §4.2). */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ApiErrorBody(
    @field:JsonProperty("code") @get:JsonProperty("code") @param:JsonProperty("code")
    val code: String,
    @field:JsonProperty("message") @get:JsonProperty("message") @param:JsonProperty("message")
    val message: String,
    @field:JsonProperty("user_message") @get:JsonProperty("user_message") @param:JsonProperty("user_message")
    val userMessage: String,
    @field:JsonProperty("details") @get:JsonProperty("details") @param:JsonProperty("details")
    val details: Map<String, Any?>,
    @field:JsonProperty("doc_url") @get:JsonProperty("doc_url") @param:JsonProperty("doc_url")
    val docUrl: String,
)

/**
 * A REST-surface failure carrying a [pipeline-contract §13] code.
 *
 * Web raises no codes of its own — every constructor below names a catalogued constant, and the
 * HTTP status comes from [ApiErrorCatalog], never from the call site. That is what keeps the
 * status for a code identical at every endpoint that can raise it.
 */
class ApiException(
    code: String,
    message: String,
    details: Map<String, Any?> = emptyMap(),
    cause: Throwable? = null,
) : DatapipelinesException(code, message, details, cause)

/**
 * Which concurrent-stream budget a 429 hit (rest-api §12.1). [wire] is the value in the
 * refusal's `details.scope` (#1136).
 */
enum class StreamLimitScope(
    val wire: String,
) {
    /** The cross-family per-user cap (`sse.max-streams-per-user`). */
    USER("user"),

    /** The per-(caller, end user) pair budget (`sse.max-streams-per-end-user`). */
    END_USER("end_user"),

    /** The per-dashboard-key budget (`sse.max-streams-per-dashboard-key`). */
    KEY("key"),
}

/**
 * Constructors for the failures this module raises.
 *
 * ## Known spec gap — reported, not papered over
 * §13 has **no code for "this request body is not JSON"**. `PipelineDeserializer`'s own KDoc says
 * so explicitly and hands the question to the REST layer, but leaves no code to answer it with,
 * and this module may not invent one (§13 is the single catalog and a spec-drift test parses it).
 * Until a transport-level code is catalogued, an unparseable body is reported with the surface's
 * `schema_version_unsupported` code — the first check a body must pass and the one an unreadable
 * body demonstrably fails — plus `details.reason = "malformed_json"` so the real cause is never
 * ambiguous. The status (400) is right either way; only the code is a stand-in.
 */
@Suppress("TooManyFunctions") // a catalogue: one constructor per catalogued refusal the surface raises
object ApiErrors {
    /** `details` key carrying why a 400 was raised when the code alone is a stand-in. */
    const val REASON = "reason"

    /** `details.reason` value for an unparseable request body. */
    const val MALFORMED_JSON = "malformed_json"

    /** The pipeline was not found, or the caller may not see it (rest-api §5.2/§5.6). */
    fun pipelineNotFound(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Execution.NOT_FOUND,
            "Pipeline '$id' not found.",
            mapOf("pipeline_id" to id),
        )

    /** A pipeline version that does not exist (rest-api §5.3). */
    fun pipelineVersionNotFound(
        id: String,
        version: Int,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Execution.NOT_FOUND,
            "Pipeline '$id' has no version $version.",
            mapOf("pipeline_id" to id, "pipeline_version" to version),
        )

    /**
     * The execution is unknown — or is another user's (rest-api §10.2, §10.4, §7.6).
     *
     * A non-owner gets exactly this, not a 403: telling a stranger that an execution id exists is
     * itself a disclosure, so ownership failures are indistinguishable from "no such execution".
     */
    fun executionNotFound(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.EXECUTION_NOT_FOUND,
            "Execution '$id' not found.",
            mapOf("execution_id" to id),
        )

    /**
     * A template id (or id+version) that does not exist (rest-api §8.2/§8.3) — the §13.9
     * read/mutate-path code added at gate C; a version miss carries `details.version`.
     */
    fun templateNotFound(
        id: String,
        version: Int? = null,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Template.NOT_FOUND,
            if (version == null) "Template '$id' not found." else "Template '$id' has no version $version.",
            if (version == null) mapOf("template_id" to id) else mapOf("template_id" to id, "version" to version),
        )

    /** A datasource name that does not exist (rest-api §9.3/§9.4/§9.5/§9.6) — the §13.8 code. */
    fun datasourceNotFound(name: String): ApiException =
        ApiException(
            PipelineErrorCodes.Datasource.NOT_FOUND,
            "Datasource '$name' not found.",
            mapOf("datasource_name" to name),
        )

    /** An unparseable pipeline body — see the gap note on [ApiErrors]. */
    fun malformedPipelineBody(cause: Throwable): ApiException =
        ApiException(
            PipelineErrorCodes.Validation.SCHEMA_VERSION_UNSUPPORTED,
            "Request body is not valid JSON: ${cause.message?.take(MAX_CAUSE_CHARS)}",
            mapOf(REASON to MALFORMED_JSON),
            cause,
        )

    /** An unparseable template body — see the gap note on [ApiErrors]. */
    fun malformedTemplateBody(cause: Throwable): ApiException =
        ApiException(
            PipelineErrorCodes.Template.SCHEMA_VERSION_UNSUPPORTED,
            "Request body is not valid JSON: ${cause.message?.take(MAX_CAUSE_CHARS)}",
            mapOf(REASON to MALFORMED_JSON),
            cause,
        )

    /** An unparseable datasource body — see the gap note on [ApiErrors]. */
    fun malformedDatasourceBody(cause: Throwable): ApiException =
        ApiException(
            PipelineErrorCodes.Datasource.PROPERTIES_INVALID,
            "Request body is not valid JSON: ${cause.message?.take(MAX_CAUSE_CHARS)}",
            mapOf(REASON to MALFORMED_JSON),
            cause,
        )

    /**
     * An unreadable parameter-set request body (#323) — not JSON, or past the request mapper's
     * bounds. The family's own `parameter.validation.body_invalid` (§13.20: a body the route cannot
     * use) with `details.reason = "malformed_json"`; the no-argument overload is the import
     * ENVELOPE's shape refusal, a readable body of the wrong shape.
     */
    fun malformedParameterSetBody(cause: Throwable): ApiException =
        ApiException(
            ParameterErrorCodes.BODY_INVALID,
            "Request body is not valid JSON: ${cause.message?.take(MAX_CAUSE_CHARS)}",
            mapOf(REASON to MALFORMED_JSON),
            cause,
        )

    /**
     * A parameter set (or version) that does not exist in this workspace — or is hidden by the
     * promoter lens, or belongs to another workspace: all answer the §13.20 `parameter.not_found`
     * 404, never a 403 that would confirm existence (the §11A.1 rule, record §9.3).
     */
    fun parameterNotFound(
        id: String,
        version: Int? = null,
    ): ApiException =
        ApiException(
            ParameterErrorCodes.NOT_FOUND,
            if (version == null) {
                "Parameter set '$id' not found."
            } else {
                "Parameter set '$id' has no version $version."
            },
            if (version == null) mapOf("id" to id) else mapOf("id" to id, "version" to version),
        )

    /** The transfer families' not-found: absent, foreign, lens-hidden and not-promotable answer alike (#10 L1c). */
    fun visualizationNotFound(
        id: String,
        version: Int? = null,
    ): ApiException =
        ApiException(
            co.datapipelines.visualization.VisualizationErrorCodes.NOT_FOUND,
            if (version == null) {
                "Visualization '$id' not found."
            } else {
                "The visualization '$id' has no version $version."
            },
            if (version == null) mapOf("id" to id) else mapOf("id" to id, "version" to version),
        )

    /** The dashboard twin of [visualizationNotFound]. */
    fun dashboardNotFound(
        id: String,
        version: Int? = null,
    ): ApiException =
        ApiException(
            co.datapipelines.visualization.DashboardErrorCodes.NOT_FOUND,
            if (version == null) {
                "Dashboard '$id' not found."
            } else {
                "The dashboard '$id' has no version $version."
            },
            if (version == null) mapOf("id" to id) else mapOf("id" to id, "version" to version),
        )

    /**
     * level 2 — the API family's not-found by its ROUTE KEY ([key]: the bare path of a GET, `METHOD path` otherwise): a
     * promotion's absent API, and every category of a lensed caller's API refusal, answer this one envelope.
     */
    fun endpointNotFound(key: String): ApiException =
        ApiException(PipelineErrorCodes.Endpoint.NOT_FOUND, "API '$key' not found.", mapOf("id" to key))

    /**
     * A parameter-set import envelope of the wrong SHAPE (a readable body whose root, or whose
     * `parameter_set`, is not the export envelope's) — the `parameter.validation.body_invalid`
     * `wrong_type` refusal. A body that cannot be READ is the one-argument overload's.
     */
    fun malformedParameterSetBody(): ApiException =
        ApiException(
            ParameterErrorCodes.BODY_INVALID,
            "The import payload's root is not the export envelope ({parameter_set, templates, manifest}).",
            mapOf("path" to "", "reason" to "wrong_type"),
        )

    /** `details.reason` value for a body key that is absent (or an explicit JSON null). */
    const val REASON_MISSING = "missing"

    /** `details.reason` value for a body key that is present but not the type the route reads. */
    const val REASON_WRONG_TYPE = "wrong_type"

    /**
     * A parameter-set route's request body is the wrong SHAPE — a key missing, or present but of the
     * wrong JSON type (`parameter.validation.body_invalid`, pipeline-contract §13.20: `details.path`
     * names the key, `details.reason` is `missing` / `wrong_type`). The refusal never echoes the
     * body's values — only its shape.
     */
    fun parameterSetBodyInvalid(
        path: String,
        reason: String,
    ): ApiException =
        ApiException(
            ParameterErrorCodes.BODY_INVALID,
            when (reason) {
                REASON_MISSING -> "The request body is missing '$path'."
                else -> "The request body's '$path' has the wrong JSON type."
            },
            mapOf("path" to path, "reason" to reason),
        )

    /** `?format=` was not one of json/arrow/csv (rest-api §7.5/§7.6). */
    fun formatUnsupported(
        format: String,
        supported: List<String>,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Result.FORMAT_UNSUPPORTED,
            "Unknown result format '$format'.",
            mapOf("format" to format, "supported" to supported),
        )

    /** The execution has not reached a terminal state yet (rest-api §7.6). */
    fun executionIncomplete(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.EXECUTION_INCOMPLETE,
            "Execution '$id' has not completed.",
            mapOf("execution_id" to id),
        )

    /** The execution failed, so no result exists (rest-api §7.6). */
    fun executionFailed(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.EXECUTION_FAILED,
            "Execution '$id' ended in failure; there is no result to retrieve.",
            mapOf("execution_id" to id),
        )

    /**
     * (#1035) The execution's commit was attempted and its acknowledgement lost — it ended
     * `OUTCOME_UNKNOWN`, so no result exists and the writes may or may not be durable. The same
     * `410 result.execution_failed` row as a failure; `details.status` names the difference.
     */
    fun executionOutcomeUnknown(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.EXECUTION_FAILED,
            "Execution '$id' ended with an unknown outcome; there is no result to retrieve.",
            mapOf("execution_id" to id, "status" to "OUTCOME_UNKNOWN"),
        )

    /** `details.reason` of [resultDeliveryFailed] — the commit is confirmed, the caller result was not delivered (#1035). */
    const val RESULT_DELIVERY_FAILED = "result_delivery_failed"

    /**
     * (#1035) The execution is `SUCCESS` (its commit is confirmed) but its caller result could not
     * be delivered — the instance was lost or the store failed after the commit. `503` through the
     * catalog's `result.storage_unavailable` row; the status stays SUCCESS.
     */
    fun resultDeliveryFailed(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            "The result for execution '$id' could not be delivered; the execution itself succeeded.",
            mapOf("execution_id" to id, REASON to RESULT_DELIVERY_FAILED),
        )

    /** The stored result's TTL has elapsed (rest-api §7.4/§7.6). */
    fun resultExpired(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.EXPIRED,
            "The result for execution '$id' has expired.",
            mapOf("execution_id" to id),
        )

    /** `details.reason` of a result that has not expired and cannot be read whole (#1288); `ExecutionResults` says the same. */
    const val CONTENT_UNREADABLE = "content_unreadable"

    /** (#1288) A live result is missing, short or unreadable: never an expiry, and never a shorter answer. */
    fun resultUnreadable(id: String): ApiException =
        ApiException(
            PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            "The stored result of execution '$id' could not be read completely.",
            mapOf("execution_id" to id, REASON to CONTENT_UNREADABLE),
        )

    /** `details.reason` of [eventLogUnavailable] — the store failed, which is not an expiry (#487). */
    const val EVENT_LOG_UNAVAILABLE = "event_log_unavailable"

    /**
     * §10.3 (#487): Redis did not answer the replay log's read — a fault, or a read slower than the
     * command timeout — so nothing is known about the log, and `410 result.expired` would be a
     * guess. `503` through the catalog's `result.storage_unavailable` row. [id] is null where the
     * caller may not be told one (the idempotent attach, whose original may never have started).
     */
    fun eventLogUnavailable(
        id: String?,
        cause: Throwable,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            "The event log of this execution could not be read; retry the request shortly.",
            buildMap {
                id?.let { put("execution_id", it) }
                put(REASON, EVENT_LOG_UNAVAILABLE)
            },
            cause,
        )

    /** Cancel requested for an execution that is already terminal (rest-api §10.4). */
    fun executionNotRunning(
        id: String,
        status: String,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Execution.NOT_RUNNING,
            "Execution '$id' is already $status.",
            mapOf("execution_id" to id, "status" to status),
        )

    /** Same `Idempotency-Key`, different request (rest-api §3.5). */
    fun idempotencyKeyReused(key: String): ApiException =
        ApiException(
            PipelineErrorCodes.Limits.IDEMPOTENCY_KEY_REUSED,
            "Idempotency-Key was already used with a different request body.",
            mapOf("idempotency_key" to key),
        )

    /** The per-user request rate limit (rest-api §12). */
    fun rateLimitExceeded(
        limit: Long,
        window: String,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED,
            "Per-user rate limit of $limit requests per $window exceeded.",
            mapOf("limit" to limit, "window" to window),
        )

    /** The per-user concurrent SSE stream cap (rest-api §12.1, `sse.max-streams-per-user`). */
    fun streamLimitExceeded(max: Int): ApiException = streamLimitExceeded(StreamLimitScope.USER, max)

    /** The concurrent dashboard stream caps (#1136): per user, per (caller, end user) pair or per key. */
    fun streamLimitExceeded(
        scope: StreamLimitScope,
        max: Int,
    ): ApiException =
        ApiException(
            PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED,
            when (scope) {
                StreamLimitScope.USER -> "Per-user limit of $max concurrent execution streams reached."
                StreamLimitScope.END_USER -> "Per-end-user limit of $max concurrent dashboard streams reached."
                StreamLimitScope.KEY -> "Per-key limit of $max concurrent dashboard streams reached."
            },
            mapOf(
                "limit" to max,
                "window" to "concurrent_streams",
                "scope" to scope.wire,
            ),
        )

    private const val MAX_CAUSE_CHARS = 200
}
