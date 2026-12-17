package co.datapipelines.application.promotion

import co.datapipelines.pipeline.PipelineJson
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * A codec's payload as a tree that keeps every number as it was written (P01a #1290 A1): `3.10` stays `3.10`. A script
 * template's body fixtures are in its hash by their exact text, so a payload read through a `double` on its way between the
 * codec and a save would come out as another release.
 */
object PromotionPayloadJson {
    private val EXACT =
        PipelineJson
            .objectMapper()
            .reader()
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)

    /** [json] as a tree, numbers exact. */
    fun tree(json: ByteArray): JsonNode = EXACT.readTree(json)

    /** The object [payload] holds; its shape and limits are the codec's to judge, before or after. */
    fun read(payload: ByteArray): ObjectNode = requireNotNull(tree(payload) as? ObjectNode) { "encoded payload root must be a JSON object" }
}
