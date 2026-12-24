package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationHead
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.json.JsonMapper
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID

/**
 * The message one server sends the others after a commit: the generation and the revision it committed, and nothing else. A
 * receiver never acts on the two values. They only say that the primary is worth reading now.
 */
internal object ConfigurationHint {
    const val CHANNEL = "datapipelines.configuration.changed"
    const val MAX_BYTES = 256
    private const val GENERATION = "generation"
    private const val REVISION = "revision"

    private val mapper =
        JsonMapper
            .builder(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

    fun encode(head: ConfigurationHead): String =
        mapper.writeValueAsString(
            mapper
                .createObjectNode()
                .put(GENERATION, head.generation.toString())
                .put(REVISION, head.revision),
        )

    /** The head [message] names, or null for anything but the exact form. The size is checked before a byte is parsed. */
    fun decode(message: ByteArray): ConfigurationHead? =
        if (message.size > MAX_BYTES) {
            null
        } else {
            try {
                head(
                    mapper.readTree(
                        Charsets.UTF_8
                            .newDecoder()
                            .decode(ByteBuffer.wrap(message))
                            .toString(),
                    ),
                )
            } catch (_: IOException) {
                null
            }
        }

    private fun head(message: JsonNode): ConfigurationHead? {
        val exact = message.isObject && message.fieldNames().asSequence().toSet() == setOf(GENERATION, REVISION)
        if (!exact) return null
        val generation = message[GENERATION].textValue()?.let(::canonical)
        val revision = message[REVISION].takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
        return if (generation == null || revision == null || revision < 1) null else ConfigurationHead(generation, revision)
    }

    private fun canonical(text: String): UUID? =
        try {
            UUID.fromString(text).takeIf { it.toString() == text }
        } catch (_: IllegalArgumentException) {
            null
        }
}
