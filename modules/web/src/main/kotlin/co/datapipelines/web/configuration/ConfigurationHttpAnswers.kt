package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAnswer
import co.datapipelines.application.configuration.ConfigurationRefusal
import co.datapipelines.application.configuration.ConfigurationRefusalCode
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiErrorResponse
import co.datapipelines.web.api.ApiResponse
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity

/**
 * How the seven administration routes answer (#1365 A2, A3). The service's payload is the whole `data`, a refusal is one
 * closed code with the service's own sanitized `details`, and every answer is `no-store`. A target answer carries the strong
 * tag of the target it describes as its `ETag`, which a heartbeat never moves. An authority refusal carries the existing
 * auth answer of its deciding check and nothing of the installation.
 */
internal object ConfigurationHttpAnswers {
    private val MAPPER = ObjectMapper()
    private val DETAILS = object : TypeReference<Map<String, Any?>>() {}

    fun answer(
        result: ConfigurationAnswer,
        denial: () -> ConfigurationDenial?,
        tagged: Boolean,
    ): ResponseEntity<Any> =
        when (result) {
            is ConfigurationAnswer.Given -> {
                val builder = ResponseEntity.ok().cacheControl(CacheControl.noStore())
                if (tagged) builder.eTag(ConfigurationTag.format(result.head))
                builder.body(ApiResponse.of(result.payload))
            }

            is ConfigurationAnswer.Refused -> {
                refused(result.refusal, denial)
            }
        }

    /** The status payload, which describes the fleet and has no tag of its own. */
    fun status(payload: JsonNode): ResponseEntity<Any> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(payload))

    fun denied(denial: ConfigurationDenial): ResponseEntity<Any> =
        ResponseEntity
            .status(denial.status)
            .cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse.of(code = denial.code, message = denial.message, details = mapOf("reason" to denial.reason)))

    /** `503 configuration.unavailable` with no details: what failed is in the operator's log, never in the answer. */
    fun unavailable(): ResponseEntity<Any> =
        ResponseEntity
            .status(ConfigurationRefusalCode.UNAVAILABLE.status ?: SERVICE_UNAVAILABLE)
            .cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse.of(code = PipelineErrorCodes.Configuration.UNAVAILABLE, message = MESSAGES.getValue(UNAVAILABLE)))

    private fun refused(
        refusal: ConfigurationRefusal,
        denial: () -> ConfigurationDenial?,
    ): ResponseEntity<Any> {
        val status = refusal.code.status ?: return denied(denial() ?: ConfigurationDenial.ROLE)
        val code = CODES.getValue(refusal.code)
        return ResponseEntity
            .status(status)
            .cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse.of(code = code, message = MESSAGES.getValue(refusal.code), details = details(refusal)))
    }

    private fun details(refusal: ConfigurationRefusal): Map<String, Any?> = MAPPER.convertValue(refusal.details(), DETAILS)

    private val UNAVAILABLE = ConfigurationRefusalCode.UNAVAILABLE
    private const val SERVICE_UNAVAILABLE = 503

    /** The §13.28 code of each service outcome. [ConfigurationRefusalCode.DENIED] has none: it keeps the auth answer. */
    private val CODES: Map<ConfigurationRefusalCode, String> =
        mapOf(
            ConfigurationRefusalCode.PRECONDITION_REQUIRED to PipelineErrorCodes.Configuration.PRECONDITION_REQUIRED,
            ConfigurationRefusalCode.INVALID to PipelineErrorCodes.Configuration.INVALID,
            ConfigurationRefusalCode.REVISION_MISSING to PipelineErrorCodes.Configuration.REVISION_MISSING,
            ConfigurationRefusalCode.READ_ONLY to PipelineErrorCodes.Configuration.READ_ONLY,
            ConfigurationRefusalCode.STALE to PipelineErrorCodes.Configuration.STALE,
            ConfigurationRefusalCode.COMMAND_CONFLICT to PipelineErrorCodes.Configuration.COMMAND_CONFLICT,
            ConfigurationRefusalCode.INCOMPATIBLE to PipelineErrorCodes.Configuration.INCOMPATIBLE,
            ConfigurationRefusalCode.UNAVAILABLE to PipelineErrorCodes.Configuration.UNAVAILABLE,
        )

    /** One fixed sentence per code. None quotes the request, a stored value or a database message. */
    private val MESSAGES: Map<ConfigurationRefusalCode, String> =
        mapOf(
            ConfigurationRefusalCode.PRECONDITION_REQUIRED to "If-Match is required: send the ETag of the values you edited",
            ConfigurationRefusalCode.INVALID to "The configuration request is not valid; details.reason names the rule",
            ConfigurationRefusalCode.REVISION_MISSING to "No such configuration revision in the current generation",
            ConfigurationRefusalCode.READ_ONLY to "The setting is not editable on this installation",
            ConfigurationRefusalCode.STALE to "The configuration changed since the tag or cursor was issued",
            ConfigurationRefusalCode.COMMAND_CONFLICT to "The Idempotency-Key was used for another configuration command",
            ConfigurationRefusalCode.INCOMPATIBLE to "This server cannot change the installed configuration catalog",
            ConfigurationRefusalCode.UNAVAILABLE to ConfigurationAdmissionFilter.UNAVAILABLE_MESSAGE,
        )
}
