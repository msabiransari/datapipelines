package co.datapipelines.web.authapi

import co.datapipelines.application.registry.ClientEntryView
import co.datapipelines.application.registry.EntryApprovalView
import co.datapipelines.application.registry.EntryPage
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.web.api.ApiErrorResponse
import com.fasterxml.jackson.databind.JsonNode
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import java.util.UUID

/**
 * The entry media variant of the two existing registry item routes (#1338). The same `GET` and `PUT` answer the entry
 * view only when the request selects [MEDIA_TYPE]; every other request keeps its existing JSON contract. An entry `PUT`
 * needs that type as both `Accept` and `Content-Type`, a UUID `Idempotency-Key` and exactly one action's fields.
 */
internal object EntryHttp {
    const val MEDIA_TYPE_VALUE = "application/vnd.datapipelines.entry.v1+json"
    val MEDIA_TYPE: MediaType = MediaType.parseMediaType(MEDIA_TYPE_VALUE)
    const val CURSOR_MAX = 256

    /** Whether the request selects the entry view: its `Accept` names [MEDIA_TYPE] exactly, and not with quality 0, a refusal. */
    fun accepts(request: HttpServletRequest): Boolean = acceptedEntryRanges(request).any { it.qualityValue > 0.0 }

    /**
     * The item route's JSON [answer] to a request that does not select the entry view. Spring labels a body with the only type
     * an `Accept` names even at quality 0, so a request that refused the entry type is answered as plain JSON here.
     */
    fun legacyView(
        request: HttpServletRequest,
        answer: ResponseEntity<Any>,
    ): ResponseEntity<Any> {
        if (acceptedEntryRanges(request).isEmpty()) return answer
        val headers = HttpHeaders().apply { putAll(answer.headers) }
        headers.contentType = MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.statusCode).headers(headers).body(answer.body)
    }

    private fun acceptedEntryRanges(request: HttpServletRequest): List<MediaType> =
        request.getHeaders(HttpHeaders.ACCEPT).toList().flatMap(::entryRanges)

    /** Whether the request body is an entry command: its `Content-Type` is [MEDIA_TYPE]. */
    fun sends(request: HttpServletRequest): Boolean =
        request.contentType
            ?.let(::entryRanges)
            .orEmpty()
            .isNotEmpty()

    /** The media types of [header] that name the entry type, each with its own parameters; none when it cannot be parsed. */
    private fun entryRanges(header: String): List<MediaType> =
        runCatching { MediaType.parseMediaTypes(header) }.getOrDefault(emptyList()).filter {
            it.type == MEDIA_TYPE.type && it.subtype == MEDIA_TYPE.subtype
        }

    /** The headers an entry `PUT` needs before its body is read; null when they hold. */
    fun commandHeaderRefusal(
        request: HttpServletRequest,
        idempotencyKey: String?,
        code: String,
    ): ResponseEntity<Any>? =
        when {
            !accepts(request) -> {
                invalid(code, "entry_media_required", "An entry command requires Accept $MEDIA_TYPE_VALUE")
            }

            idempotencyKey == null || !isCanonicalUuid(idempotencyKey) -> {
                invalid(code, "idempotency_key_required", "An entry command requires a UUID Idempotency-Key")
            }

            else -> {
                null
            }
        }

    /** The command's action when the body is an object carrying exactly [fieldsOf] that action's fields, each once; null otherwise. */
    fun actionOf(
        body: RegistryItemBody,
        fieldsOf: Map<String, Set<String>>,
    ): String? {
        if (body.repeatsField || !body.tree.isObject) return null
        val action = text(body.tree, "action") ?: return null
        val expected = fieldsOf[action] ?: return null
        val names =
            body.tree
                .fieldNames()
                .asSequence()
                .toSet()
        return action.takeIf { names == expected + "action" }
    }

    fun text(
        body: JsonNode,
        field: String,
    ): String? = body.get(field)?.takeIf { it.isTextual }?.asText()

    fun nullableText(
        body: JsonNode,
        field: String,
    ): Field<String?> {
        val node = body.get(field) ?: return Field.Invalid
        return when {
            node.isNull -> Field.Value(null)
            node.isTextual -> Field.Value(node.asText())
            else -> Field.Invalid
        }
    }

    fun revision(
        body: JsonNode,
        field: String,
    ): Long? =
        body
            .get(field)
            ?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
            ?.asLong()
            ?.takeIf { it > 0 }

    fun nullableRevision(
        body: JsonNode,
        field: String,
    ): Field<Long?> {
        val node = body.get(field) ?: return Field.Invalid
        return when {
            node.isNull -> Field.Value(null)
            else -> revision(body, field)?.let { Field.Value(it) } ?: Field.Invalid
        }
    }

    fun uuid(
        body: JsonNode,
        field: String,
    ): UUID? = text(body, field)?.takeIf(::isCanonicalUuid)?.let(UUID::fromString)

    fun nullableUuid(
        body: JsonNode,
        field: String,
    ): Field<UUID?> =
        when (val raw = nullableText(body, field)) {
            Field.Invalid -> {
                Field.Invalid
            }

            is Field.Value -> {
                raw.value?.let { if (isCanonicalUuid(it)) Field.Value(UUID.fromString(it)) else Field.Invalid }
                    ?: Field.Value(null)
            }
        }

    fun isCanonicalUuid(raw: String): Boolean = runCatching { UUID.fromString(raw) }.getOrNull()?.toString() == raw.lowercase()

    /** A registry outcome answered in the entry media type; errors keep the registry error envelope. */
    fun <T> respond(
        outcome: RegistryCommandOutcome<T>,
        serialize: (T) -> Any?,
    ): ResponseEntity<Any> {
        val answer = RegistryHttpAnswers.respond(outcome, serialize)
        val headers = HttpHeaders().apply { putAll(answer.headers) }
        if (outcome !is RegistryCommandOutcome.Rejected) headers.contentType = MEDIA_TYPE
        return ResponseEntity.status(answer.statusCode).headers(headers).body(answer.body)
    }

    fun invalid(
        code: String,
        reason: String,
        message: String,
    ): ResponseEntity<Any> =
        ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .cacheControl(CacheControl.noStore())
            .body(ApiErrorResponse.of(code = code, message = message, details = mapOf("reason" to reason)))

    fun pageOf(
        page: EntryPage<*>,
        row: (Any?) -> Any?,
    ): Map<String, Any?> = linkedMapOf("items" to page.items.map(row), "next_cursor" to page.nextCursor)

    fun approvalRow(view: EntryApprovalView): Map<String, Any?> =
        linkedMapOf(
            "approval_id" to view.approvalId.toString(),
            "side" to view.side,
            "kind" to view.kind,
            "origin" to view.origin,
            "redirect" to view.redirect,
            "provider_revision" to view.providerRevision,
            "approval_revision" to view.approvalRevision,
            "state" to view.state,
        )

    fun entryRow(view: ClientEntryView): Map<String, Any?> =
        linkedMapOf(
            "entry_id" to view.entryId.toString(),
            "entry_revision" to view.entryRevision,
            "state" to view.state,
            "client_id" to view.clientId.toString(),
            "client_revision" to view.clientRevision,
            "approval_id" to view.approvalId.toString(),
            "approval_revision" to view.approvalRevision,
            "provider_binding_id" to view.providerBindingId.toString(),
            "app_key" to view.appKey.toString(),
            "audience" to view.audience,
            "fixed_tenant_id" to view.fixedTenantId?.toString(),
        )

    /** One required-but-nullable body field: its value (possibly null), or invalid when absent or of the wrong type. */
    sealed interface Field<out T> {
        data class Value<T>(
            val value: T,
        ) : Field<T>

        data object Invalid : Field<Nothing>
    }
}
