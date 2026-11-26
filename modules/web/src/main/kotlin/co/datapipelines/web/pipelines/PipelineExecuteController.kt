package co.datapipelines.web.pipelines

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.executor.ExecutorJson
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineService
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.RequestBodyAdmission
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.api.RequestBodies
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.config.idempotencyKey
import co.datapipelines.web.config.requestedResultPageRows
import co.datapipelines.web.config.requestedResultTtlSeconds
import co.datapipelines.web.sse.StreamAnswerHeaders
import com.fasterxml.jackson.core.exc.StreamWriteException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.UUID

/**
 * `POST /pipelines/{id}/execute` (rest-api.md §6.1) — the SSE execution stream.
 *
 * The handler itself only resolves and checks: pipeline (404 `pipeline.execution.not_found` for
 * unknown **or soft-deleted**, §5.6), optional `version`, `parameters`, the
 * `DP-Result-TTL-Seconds` and `Idempotency-Key` headers, and the request's correlation id. The
 * orchestration — stream, emitter, executor, idempotency — is [ExecutionStreamLauncher]'s.
 *
 * The body is read as a tree rather than bound to a DTO: `parameters` is an open map whose values
 * must reach `ParameterBinder` as `JsonNode`s exactly as sent (numbers stay numbers, strings stay
 * strings), which a typed DTO cannot express.
 */
@RestController
@RequestMapping("/api/v1/pipelines")
class PipelineExecuteController(
    private val pipelines: PipelineService,
    private val launcher: ExecutionStreamLauncher,
    /** The shared bounded decoder (#1038) the `request_body` fixture is read with. */
    private val bodyDecoder: StructuredBodyDecoder = StructuredBodyDecoder(),
) {
    /**
     * §6.1 — returns the live event stream. Empty body means "latest version, no parameters".
     *
     * `produces` lists `application/json` alongside the stream type (gate C, B6): without it a
     * pre-stream error (404, 400 parameter binding) toward a client sending only
     * `Accept: text/event-stream` cannot render the §4.2 envelope and falls out as a 406.
     */
    @Suppress("ThrowsCount") // unknown pipeline, no version to run at all (D55/§3.4), unknown version
    @PostMapping(
        "/{id}/execute",
        produces = [MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE],
    )
    @RequiredScope(Permission.PIPELINE_EXECUTE)
    fun execute(
        @PathVariable id: UUID,
        @RequestBody(required = false) body: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): SseEmitter {
        val principal = currentPrincipal()
        val workspaceId = principal.requireWorkspace().id

        // The whole request is read and validated BEFORE anything is looked up — the pipeline
        // itself included since #291: a body that is not JSON, a malformed `version` or
        // `parameters`, or a parameter the echo cannot write is the caller's own 400 and must
        // not cost a query. (A malformed body answers 400 whatever the id; it reveals nothing
        // about which pipelines exist.)
        val tree = parseBody(body)
        val explicitVersion = versionOf(tree)
        val parametersNode = parametersOf(tree)
        val parametersJson = echoOf(parametersNode)
        val requestBody = requestBodyOf(body)
        val record = pipelines.findRecord(workspaceId, ReadLens.Everything, id) ?: throw ApiErrors.pipelineNotFound(id.toString())
        // D56: with no `version` in the body, run the WORKING version — the draft when one
        // exists, else the latest release. Resolved by the aggregate (PipelineService), the same
        // call `pipelines_execute` makes; null only for a pipeline whose sole draft was
        // discarded, which is the ordinary version-not-found refusal.
        val version =
            explicitVersion
                ?: pipelines.workingVersion(workspaceId, ReadLens.Everything, record)
                ?: throw ApiErrors.pipelineVersionNotFound(id.toString(), 1)

        // D6: the version resolution is the aggregate's, shared with `pipelines_execute`.
        val executable =
            pipelines.findExecutable(workspaceId, ReadLens.Everything, record, version)
                ?: throw ApiErrors.pipelineVersionNotFound(id.toString(), version)
        val parameters: Map<String, JsonNode> = parametersNode.properties().associate { it.key to it.value }

        val emitter =
            launcher.launch(
                ExecuteLaunch(
                    pipelineId = id,
                    pipelineVersion = version,
                    pipeline = executable.pipeline,
                    lakeExecutionMetadata =
                        co.datapipelines.pipeline.LakeExecutionMetadata
                            .from(executable),
                    lakeAppendGrant =
                        co.datapipelines.application.LakeAppendAuthorization.grant(
                            principal,
                            executable.writesManagedLake,
                            java.time.Instant.now(),
                        ),
                    principal = principal,
                    parameters = parameters,
                    parametersJson = parametersJson,
                    correlationId = CorrelationId.currentUuid() ?: UUID.randomUUID(),
                    resultTtlSeconds = request.requestedResultTtlSeconds(),
                    // R-EP4: ONE contract for DP-Result-Page-Rows across this surface and a
                    // published endpoint. A client that learns the header on one must not find it
                    // ignored on the other.
                    resultPageRows = request.requestedResultPageRows(),
                    idempotencyKey = request.idempotencyKey(),
                    requestBody = requestBody,
                ),
            )
        StreamAnswerHeaders.applyTo(response)
        return emitter
    }

    /**
     * The optional `request_body` fixture (#1038; pipeline-contract §3.4) — decoded from the RAW
     * request text by the shared bounded decoder, not from the lenient tree: a duplicate member
     * anywhere inside it, or the member given twice, is refused rather than silently last-wins,
     * and its numbers keep their exact decoded value. Separate from `parameters` and never part
     * of [echoOf]'s `parameters_json`; the refusal names a reason, never a value.
     */
    private fun requestBodyOf(body: String?): StructuredBody {
        if (body.isNullOrBlank()) return StructuredBody.Absent
        return when (val decoded = bodyDecoder.decodeMember(body, REQUEST_BODY_FIELD)) {
            is StructuredBodyDecoding.Decoded -> decoded.body
            is StructuredBodyDecoding.Refused -> throw RequestBodyAdmission.decodeRefused(decoded.refusal)
        }
    }

    private fun parseBody(body: String?): ObjectNode {
        if (body.isNullOrBlank()) return MAPPER.createObjectNode()
        val tree =
            RequestBodies.readTree(REQUEST_MAPPER, body) { e ->
                ApiException(
                    PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                    "The execute request body could not be read: ${e.originalMessage?.take(MAX_READ_ERROR_CHARS)}",
                    mapOf(ApiErrors.REASON to ApiErrors.MALFORMED_JSON),
                    e,
                )
            }
        return tree as? ObjectNode
            ?: throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "The execute request body must be a JSON object.",
                mapOf(ApiErrors.REASON to ApiErrors.MALFORMED_JSON),
            )
    }

    /**
     * The EXPLICIT `version` (§6.1), or null when the body carries none; it must be a positive
     * integer and is never silently clamped to latest.
     *
     * Null means "use the default", which the caller resolves as the working version (D56) —
     * deliberately not resolved here, so an explicit version costs no draft lookup and a caller
     * asking for a version that does not exist is refused for the version THEY named.
     */
    private fun versionOf(tree: ObjectNode): Int? {
        val node = tree.get("version") ?: return null
        if (!node.isInt || node.asInt() < 1) {
            throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "'version' must be a positive integer.",
                mapOf("version" to node.asText().take(MAX_ECHOED_VALUE_CHARS)),
            )
        }
        return node.asInt()
    }

    /**
     * The parameter object's echo — what the idempotency hash and the execution row's
     * `parameters_json` are computed over (#291).
     *
     * [MAPPER] writes floats as plain decimal text (`WRITE_BIGDECIMAL_AS_PLAIN`), and a JSON
     * number such as `1e10000` has a scale no plain rendering allows (Jackson refuses a scale
     * past ±9999): the caller's own value, so the caller's 400 naming the parameter, with
     * §6.3's `too_many_digits` token — never the 500 a raw generation failure used to reach. A
     * write that fails for any other reason is our defect and keeps its 500.
     */
    private fun echoOf(parameters: ObjectNode): String =
        try {
            MAPPER.writeValueAsString(parameters)
        } catch (e: StreamWriteException) {
            val offending = parameters.properties().firstOrNull { (_, value) -> !writable(value) }?.key ?: throw e
            throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "too_many_digits: parameter '${offending.take(MAX_ECHOED_VALUE_CHARS)}' is a number no plain decimal " +
                    "rendering can carry; send large values as strings within pipeline-contract §6.3's digit cap",
                mapOf("parameter" to offending.take(MAX_ECHOED_VALUE_CHARS), ApiErrors.REASON to TOO_MANY_DIGITS),
                e,
            )
        }

    private fun writable(value: JsonNode): Boolean =
        try {
            MAPPER.writeValueAsString(value)
            true
        } catch (
            @Suppress("SwallowedException") e: StreamWriteException,
        ) {
            false
        }

    /** Optional `parameters` object; a non-object value is a type error, never coerced. */
    private fun parametersOf(tree: ObjectNode): ObjectNode {
        val node = tree.get("parameters") ?: return MAPPER.createObjectNode()
        return node as? ObjectNode
            ?: throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "'parameters' must be a JSON object.",
                mapOf(ApiErrors.REASON to "parameters_not_an_object"),
            )
    }

    private companion object {
        val MAPPER = ExecutorJson.mapper

        /** [MAPPER]'s request copy — what the execute body is read with (#291). */
        val REQUEST_MAPPER = RequestLimits.requestMapper(MAPPER)

        /** The execute body's structured request-body fixture member (#1038). */
        const val REQUEST_BODY_FIELD = "request_body"

        /** The `details.reason` §6.3's magnitude refusal carries (`ParameterCoercion`'s token). */
        const val TOO_MANY_DIGITS = "too_many_digits"

        /** Jackson's own reason for an unreadable body, bounded before it reaches the envelope. */
        const val MAX_READ_ERROR_CHARS = 200

        /** Reflected client input is bounded before it reaches an error message. */
        const val MAX_ECHOED_VALUE_CHARS = 64
    }
}
