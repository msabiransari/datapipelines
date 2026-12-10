package co.datapipelines.web.api

import co.datapipelines.pipeline.PipelineErrorCodes
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * The standing guard for the envelope wire shapes (rest-api.md §4): explicit `@JsonProperty`
 * names, not a naming strategy, decide the keys — this test is what proves it.
 */
class ApiEnvelopeSerializationTest {
    private val mapper: ObjectMapper =
        JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    @Test
    fun `success envelope serializes schema_version, correlation_id and data`() {
        val json = mapper.readTree(mapper.writeValueAsString(ApiResponse.of(mapOf("x" to 1))))
        json.has("schema_version").shouldBe(true)
        json.has("correlation_id").shouldBe(true)
        json.get("schema_version").asInt() shouldBe ApiResponse.SCHEMA_VERSION
        json.get("data").get("x").asInt() shouldBe 1
        // The camelCase forms must NOT leak beside the wire names.
        json.has("schemaVersion").shouldBe(false)
        json.has("correlationId").shouldBe(false)
    }

    @Test
    fun `error envelope serializes code, user_message, details and doc_url`() {
        val response =
            ApiErrorResponse.of(
                code = "pipeline.validation.cycle_detected",
                message = "technical",
                details = mapOf("cycle_path" to listOf("a", "b", "a")),
            )
        val error = mapper.readTree(mapper.writeValueAsString(response)).get("error")
        error.get("code").asText() shouldBe "pipeline.validation.cycle_detected"
        error.get("user_message").asText().isNotBlank() shouldBe true
        error.get("doc_url").asText() shouldBe "https://datapipelines.co/docs/pipeline-contract#131-pipeline-validation-write-time"
        error.get("details").get("cycle_path").size() shouldBe 3
    }

    @Test
    fun `pagination block serializes has_more derived`() {
        val page = Pagination.of(offset = 0, limit = 50, total = 237, pageSize = 50)
        val json = mapper.readTree(mapper.writeValueAsString(PagedData(listOf(1, 2), page)))
        val pagination = json.get("pagination")
        pagination.get("has_more").asBoolean() shouldBe true
        pagination.get("total").asLong() shouldBe 237L
        pagination.has("hasMore").shouldBe(false)
    }

    @Test
    fun `a concurrent-streams refusal at the end-user scope carries the person sentence and the scope (#1136)`() {
        val error = ApiErrors.streamLimitExceeded(StreamLimitScope.END_USER, 6)
        val body = ApiErrorResponse.of(error.code, error.message ?: "", error.details).error
        body.code shouldBe PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED
        body.message shouldBe "Per-end-user limit of 6 concurrent dashboard streams reached."
        body.userMessage shouldBe "Too many dashboards are loading for this person. Try again in a moment."
        body.details.keys shouldBe setOf("limit", "window", "scope") // no end-user id may ride the details
        body.details["scope"] shouldBe "end_user"
        body.details["window"] shouldBe "concurrent_streams"
        body.details["limit"] shouldBe 6
    }

    @Test
    fun `a concurrent-streams refusal at the key scope carries the application sentence and the scope (#1136)`() {
        val error = ApiErrors.streamLimitExceeded(StreamLimitScope.KEY, 500)
        val body = ApiErrorResponse.of(error.code, error.message ?: "", error.details).error
        body.message shouldBe "Per-key limit of 500 concurrent dashboard streams reached."
        body.userMessage shouldBe "Too many dashboards are loading in this application. Try again in a moment."
        body.details["scope"] shouldBe "key"
    }

    @Test
    fun `the user scope keeps the catalog sentence byte for byte (#1136 D3)`() {
        val error = ApiErrors.streamLimitExceeded(50)
        val body = ApiErrorResponse.of(error.code, error.message ?: "", error.details).error
        body.message shouldBe "Per-user limit of 50 concurrent execution streams reached."
        body.userMessage shouldBe
            ApiErrorCatalog.userMessageFor(
                PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED,
            )
        body.details["scope"] shouldBe "user"
        body.details["window"] shouldBe "concurrent_streams"
        body.details["limit"] shouldBe 50
    }

    @Test
    fun `ordinary request-rate refusals and other codes keep the catalog sentence - the projection does not leak`() {
        val rate =
            ApiErrorResponse.of(
                PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED,
                "technical",
                mapOf("limit" to 10, "window" to "request_rate"),
            )
        rate.error.userMessage shouldBe
            ApiErrorCatalog.userMessageFor(
                PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED,
            )

        val other =
            ApiErrorResponse.of(
                "pipeline.validation.cycle_detected",
                "technical",
                mapOf("window" to "concurrent_streams", "scope" to "end_user"),
            )
        other.error.userMessage shouldBe
            ApiErrorCatalog.userMessageFor(
                "pipeline.validation.cycle_detected",
            )
    }
}
