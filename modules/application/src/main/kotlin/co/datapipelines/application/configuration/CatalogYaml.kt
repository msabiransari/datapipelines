package co.datapipelines.application.configuration

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.dataformat.yaml.YAMLParser

/**
 * Reads the catalog's bytes as plain data: one document, no repeated mapping key, no tag, no anchor and no alias. A tag is
 * how YAML names a type to construct, so refusing every tag leaves nothing executable to interpret.
 */
internal object CatalogYaml {
    private const val MAX_BYTES = 2 * 1024 * 1024

    private val mapper =
        ObjectMapper(YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)

    fun read(bytes: ByteArray): JsonNode {
        if (bytes.size > MAX_BYTES) throw invalid("the file", "it is larger than $MAX_BYTES bytes")
        val root =
            try {
                refuseTagsAndAnchors(bytes)
                mapper.readTree(bytes)
            } catch (
                @Suppress("SwallowedException") e: JsonProcessingException, // its message and cause quote the source: refused value-free
            ) {
                // The parser's own message quotes the source, so only the position is passed on.
                throw invalid("line ${e.location?.lineNr ?: "unknown"}", "it is not one plain YAML document with unique mapping keys")
            }
        return root
    }

    private fun refuseTagsAndAnchors(bytes: ByteArray) {
        (mapper.factory.createParser(bytes) as YAMLParser).use { parser ->
            var token = parser.nextToken()
            while (token != null) {
                if (parser.typeId != null || parser.objectId != null || parser.isCurrentAlias) {
                    throw invalid("line ${parser.currentTokenLocation().lineNr}", "YAML tags, anchors and aliases are not allowed")
                }
                token = parser.nextToken()
            }
        }
    }

    private fun invalid(
        where: String,
        detail: String,
    ) = SettingsCatalogException(listOf(CatalogProblem(CatalogProblem.Code.INVALID_YAML, where, detail)))
}
