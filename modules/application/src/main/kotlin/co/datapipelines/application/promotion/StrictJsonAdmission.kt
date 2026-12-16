package co.datapipelines.application.promotion

import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.pipeline.RequestLimits
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.exc.StreamConstraintsException

/**
 * The admission pass every format-1 codec runs over untrusted bytes BEFORE a tree exists (P01a #1290 A1).
 *
 * One pass over the token stream enforces [CodecLimits.maxBytes] and [CodecLimits.maxDepth], one JSON object as the root,
 * unique keys at every level, and nothing after the root's end. It allocates no node, so a deeply nested payload well
 * under the byte limit costs the parser's stack of scalars and nothing else. No refusal quotes the payload.
 */
internal object StrictJsonAdmission {
    fun admit(
        bytes: ByteArray,
        limits: CodecLimits,
    ) {
        require(bytes.isNotEmpty()) { "encoded payload must not be empty" }
        require(bytes.size <= limits.maxBytes) {
            "encoded payload (${bytes.size} bytes) exceeds codec limit (${limits.maxBytes} bytes)"
        }
        try {
            factory(limits).createParser(bytes).use { scan(it, limits.maxDepth) }
        } catch (e: StreamConstraintsException) {
            throw IllegalArgumentException("payload JSON exceeds a codec limit: ${e.originalMessage}", e)
        } catch (e: JsonProcessingException) {
            val at = e.location?.let { " at line ${it.lineNr}, column ${it.columnNr}" }.orEmpty()
            throw IllegalArgumentException("malformed or ambiguous JSON payload$at", e)
        }
    }

    private fun factory(limits: CodecLimits): JsonFactory =
        JsonFactory
            .builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(
                StreamReadConstraints
                    .builder()
                    .maxNestingDepth(limits.maxDepth)
                    .maxStringLength(limits.maxBytes)
                    .maxNumberLength(RequestLimits.MAX_NUMBER_LENGTH)
                    .build(),
            ).build()

    /** Reads every token; the factory's constraints and duplicate detection refuse as the stream is read. */
    private fun scan(
        parser: JsonParser,
        maxDepth: Int,
    ) {
        require(parser.nextToken() == JsonToken.START_OBJECT) { "encoded payload root must be a JSON object" }
        var depth = 1
        while (depth > 0) {
            val token = requireNotNull(parser.nextToken()) { "encoded payload ends inside its root object" }
            if (token.isStructStart) depth++
            if (token.isStructEnd) depth--
            require(depth <= maxDepth) { "payload JSON nesting depth exceeds limit ($maxDepth)" }
        }
        require(parser.nextToken() == null) { "encoded payload carries content after its root object" }
    }
}
