package co.datapipelines.authorization

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import com.networknt.schema.path.PathType

internal object ContractJson {
    const val ROOT = "/auth-contracts/v1/"
    private const val SCHEMA_ORIGIN = "https://schemas.datapipelines.co/auth-contracts/v1/"
    const val DRAFT = "https://json-schema.org/draft/2020-12/schema"

    val mapper =
        ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    private val registry by lazy {
        val schemas = listOf("catalog.schema.json", "fixtures.schema.json", "baseline.schema.json")
        val bundled = schemas.mapNotNull { name -> resource(name)?.let { SCHEMA_ORIGIN + name to it } }.toMap()
        SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) { builder ->
            builder
                .schemaRegistryConfig(SchemaRegistryConfig.builder().pathType(PathType.JSON_POINTER).build())
                .schemaLoader { loader ->
                    loader.fetchRemoteResources(false).resourceLoaders { it.resources(bundled) }
                }
        }
    }

    fun resource(name: String): String? = javaClass.getResource(ROOT + name)?.readText(Charsets.UTF_8)

    fun fixture(name: String): JsonNode = mapper.readTree(requireNotNull(resource(name)) { "Missing bundled fixture: $name" })

    fun schema(name: String) = registry.getSchema(SchemaLocation.of(SCHEMA_ORIGIN + name))

    fun isProjection(node: JsonNode): Boolean =
        registry.getSchema(SchemaLocation.of(DRAFT)).validate(node).isEmpty() && localReferences(node, node)

    private fun localReferences(
        node: JsonNode,
        root: JsonNode,
    ): Boolean =
        when {
            node.isArray -> node.all { localReferences(it, root) }
            node.isObject -> node.properties().all { (key, value) -> safeSchemaProperty(key, value, root) }
            else -> true
        }

    private fun safeSchemaProperty(
        key: String,
        value: JsonNode,
        root: JsonNode,
    ): Boolean =
        when (key) {
            "\$ref", "\$dynamicRef" -> {
                value.isTextual && (
                    value.asText() == "#" ||
                        (value.asText().startsWith("#/") && !root.at(value.asText().drop(1)).isMissingNode)
                )
            }

            "\$schema" -> {
                value.asText() == DRAFT
            }

            "\$id" -> {
                false
            }

            else -> {
                localReferences(value, root)
            }
        }
}
