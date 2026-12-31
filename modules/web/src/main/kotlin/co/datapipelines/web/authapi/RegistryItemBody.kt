package co.datapipelines.web.authapi

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.util.JsonParserDelegate
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import com.fasterxml.jackson.databind.node.NullNode

/**
 * The body of a registry item `PUT`, which carries a legacy update or an entry command (#1338). [tree] is the same tree
 * Spring's converter would bind; [repeatsField] says an object of the body named one field twice, which the tree cannot
 * show because it keeps only the last. An entry command refuses it; a legacy update ignores it, as it always has.
 *
 * It is read by the request converter itself, so the content types, the request limits and the malformed-body answer of
 * the route stay exactly those of a plain tree.
 */
@JsonDeserialize(using = RegistryItemBodyDeserializer::class)
class RegistryItemBody(
    val tree: JsonNode,
    val repeatsField: Boolean,
)

/** Builds the tree from the request's own token stream while [FieldRepeatParser] watches every field name in it. */
internal class RegistryItemBodyDeserializer : JsonDeserializer<RegistryItemBody>() {
    override fun deserialize(
        parser: JsonParser,
        context: DeserializationContext,
    ): RegistryItemBody {
        val watched = FieldRepeatParser(parser)
        val tree = context.readTree(watched)
        return RegistryItemBody(tree, watched.repeated)
    }

    override fun getNullValue(context: DeserializationContext): RegistryItemBody = RegistryItemBody(NullNode.instance, false)
}

/** Passes every token through and remembers whether any object, at any depth, named a field twice. Names compare decoded. */
private class FieldRepeatParser(
    parser: JsonParser,
) : JsonParserDelegate(parser) {
    private val open = ArrayDeque<MutableSet<String>>()

    var repeated = false
        private set

    init {
        // The converter has already read the root's first token.
        note(parser.currentToken())
    }

    override fun nextToken(): JsonToken? = super.nextToken().also(::note)

    private fun note(token: JsonToken?) {
        when (token) {
            JsonToken.START_OBJECT -> open.addLast(mutableSetOf())
            JsonToken.END_OBJECT -> open.removeLast()
            JsonToken.FIELD_NAME -> if (!open.last().add(currentName())) repeated = true
            else -> Unit
        }
    }
}
