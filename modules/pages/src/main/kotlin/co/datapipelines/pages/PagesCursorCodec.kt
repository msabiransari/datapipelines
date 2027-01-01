package co.datapipelines.pages

import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.typesystem.DatapipelinesException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Opaque cursor codec for System/UI design and site lists (B 225):
 * binds every cursor to workspace, caller, scope, filter hash, revision fingerprint, visibility hash, and last ID.
 * Any stale, forged, or mismatched cursor fails with `400 page.invalid_request` before returning rows.
 */
object PagesCursorCodec {
    private val KEYS = setOf("v", "w", "a", "s", "f", "r", "vis", "id")
    private const val FORMAT = 1L

    data class Binding(
        val workspaceId: UUID,
        val actorId: UUID,
        val scope: String,
        val filterFingerprint: String,
        val revisionFingerprint: String,
        val visibilityFingerprint: String,
    )

    fun encode(
        binding: Binding,
        afterId: UUID,
    ): String {
        val bytes =
            WitnessCoordinates.encode(
                mapOf(
                    "v" to FORMAT,
                    "w" to binding.workspaceId.toString(),
                    "a" to binding.actorId.toString(),
                    "s" to binding.scope,
                    "f" to sha256(binding.filterFingerprint),
                    "r" to sha256(binding.revisionFingerprint),
                    "vis" to sha256(binding.visibilityFingerprint),
                    "id" to afterId.toString(),
                ),
            )
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(
        cursor: String,
        expected: Binding,
    ): UUID {
        val root =
            runCatching { WitnessCoordinates.document(Base64.getUrlDecoder().decode(cursor)) }
                .getOrNull()
                ?.takeIf { matchesBinding(it, expected) }
                ?: throw invalidCursor()
        return parseCanonicalUuid(root["id"] as? String) ?: throw invalidCursor()
    }

    private fun matchesBinding(
        root: Map<String, Any?>,
        expected: Binding,
    ): Boolean =
        root.keys == KEYS &&
            root["v"] == FORMAT &&
            root["w"] == expected.workspaceId.toString() &&
            root["a"] == expected.actorId.toString() &&
            root["s"] == expected.scope &&
            root["f"] == sha256(expected.filterFingerprint) &&
            root["r"] == sha256(expected.revisionFingerprint) &&
            root["vis"] == sha256(expected.visibilityFingerprint)

    private fun parseCanonicalUuid(rawId: String?): UUID? =
        rawId
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?.takeIf { it.toString() == rawId }

    private fun sha256(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun invalidCursor(): DatapipelinesException =
        DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Cursor is stale or invalid")
}
