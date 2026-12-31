package co.datapipelines.application.configuration

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.events.CollectionStartEvent
import org.yaml.snakeyaml.events.Event
import org.yaml.snakeyaml.events.NodeEvent
import org.yaml.snakeyaml.events.ScalarEvent
import org.yaml.snakeyaml.events.StreamEndEvent
import org.yaml.snakeyaml.parser.ParserImpl
import org.yaml.snakeyaml.reader.StreamReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader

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
                mapper.readTree(bytes)
            } catch (
                @Suppress("SwallowedException") e: JsonProcessingException, // its message and cause quote the source: refused value-free
            ) {
                // The parser's own message quotes the source, so only the position is passed on.
                throw invalid("line ${e.location?.lineNr ?: "unknown"}", "it is not one plain YAML document with unique mapping keys")
            }
        refuseTagsAndAnchors(bytes)
        return root
    }

    /**
     * Walks the parser's own events, because Jackson's token stream drops the anchor of a scalar value (`key: &a text`). Only
     * a document Jackson has already read reaches this, so the events are those of that one document.
     */
    private fun refuseTagsAndAnchors(bytes: ByteArray) {
        val parser = ParserImpl(StreamReader(InputStreamReader(ByteArrayInputStream(bytes), Charsets.UTF_8)), LoaderOptions())
        try {
            var event: Event = parser.event
            while (event !is StreamEndEvent) {
                val tag = (event as? ScalarEvent)?.tag ?: (event as? CollectionStartEvent)?.tag
                if (tag != null || (event as? NodeEvent)?.anchor != null) {
                    throw invalid("line ${event.startMark.line + 1}", "YAML tags, anchors and aliases are not allowed")
                }
                event = parser.event
            }
        } catch (
            @Suppress("SwallowedException") e: YAMLException, // its message quotes the source: refused value-free
        ) {
            throw invalid("the file", "it is not one plain YAML document with unique mapping keys")
        }
    }

    private fun invalid(
        where: String,
        detail: String,
    ) = SettingsCatalogException(listOf(CatalogProblem(CatalogProblem.Code.INVALID_YAML, where, detail)))
}
