package co.datapipelines.application.promotion

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.executor.MAX_RECORDED_COLUMN_NAME_LENGTH
import co.datapipelines.executor.MAX_RECORDED_SCHEMA_COLUMNS
import co.datapipelines.pipeline.CheckExpectation
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeSettings
import co.datapipelines.pipeline.OutputTarget
import co.datapipelines.pipeline.Parameter
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineCheck
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineSerializer
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineValidationException
import co.datapipelines.pipeline.RequestBodyDeclaration
import co.datapipelines.pipeline.TempdbSettings
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.ParameterConstraints
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The strict bind of the pipeline family's format 1. The pipeline model tolerates unknown keys on purpose (a newer sender's
 * body still reads), which is wrong for transfer: a key this deployment drops is content the author believes arrived. This
 * mapper refuses one at every nested level, and the body it returns is the canonical form `body_hash` is computed over.
 */
internal object StrictPipelineCodec {
    private val mapper: ObjectMapper =
        PipelineJson
            .objectMapper()
            .copy()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            // A derived getter's name (`hasDefault`, `key`) is "ignorable" to Jackson and would be dropped in silence.
            .enable(DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES)
            .also { strict -> LENIENT_MODEL.forEach { strict.addMixIn(it, RefuseUnknown::class.java) } }

    private val deserializer = PipelineDeserializer(mapper)
    private val serializer = PipelineSerializer()

    /** Binds [body] (lifecycle fields already removed) and returns its canonical stored form. */
    fun canonicalBody(body: ObjectNode): String {
        body.path("nodes").forEach(::admitNode)
        body.path("checks").forEach { require(it.isObject) { "a pipeline check must be an object" } }
        return PromotionCodecSupport.binding(FamilyKey.PIPELINE) {
            try {
                serializer.write(deserializer.readOrThrow(mapper.writeValueAsString(body)))
            } catch (e: PipelineValidationException) {
                throw IllegalArgumentException("pipeline payload refused: ${e.result.failures.joinToString { it.path }}", e)
            }
        }
    }

    /** The two nested shapes the model's own binding cannot judge: the pin's derived `key`, and the lenient `output`. */
    private fun admitNode(node: JsonNode) {
        require(node is ObjectNode) { "a pipeline node must be an object" }
        (node.get("template") as? ObjectNode)?.let(::stripTemplateKey)
        val output = node.get("output") as? ObjectNode ?: return
        val allowed =
            when (OutputTarget.fromWireOrNull(output.path("target").textValue())) {
                OutputTarget.TEMPDB -> TEMPDB_OUTPUT
                OutputTarget.DATASOURCE -> DATASOURCE_OUTPUT
                else -> BARE_OUTPUT
            }
        PromotionCodecSupport.rejectUndeclared(output, allowed, "node output")
        output.properties().forEach { (key, value) -> require(value.isTextual) { "node output field '$key' must be a string" } }
    }

    /** `key` is `"<id>@<version>"` written beside every pin: removed when it agrees, refused when it does not. */
    private fun stripTemplateKey(ref: ObjectNode) {
        val key = ref.remove("key") ?: return
        require(key.isTextual && key.asText() == "${ref.path("id").asText()}@${ref.path("version").asText()}") {
            "template reference 'key' disagrees with its id and version"
        }
    }

    /**
     * The `caller_output` sidecar (#328) as stored text: an array of `{name, type, nullable}` columns, or null when absent.
     * It stays outside the body, so it never reaches `body_hash`.
     */
    fun callerOutput(node: JsonNode?): String? {
        if (node == null || node.isNull) return null
        require(node.isArray) { "caller_output sidecar must be an array of columns" }
        require(node.size() <= MAX_RECORDED_SCHEMA_COLUMNS) { "caller_output sidecar carries too many columns" }
        node.forEach(::admitColumn)
        return node.toString()
    }

    private fun admitColumn(column: JsonNode) {
        require(column.isObject) { "caller_output entries must be objects" }
        PromotionCodecSupport.rejectUndeclared(column, COLUMN_FIELDS, "caller_output column")
        val name = column.path("name").textValue()
        require(!name.isNullOrBlank() && name.length <= MAX_RECORDED_COLUMN_NAME_LENGTH) {
            "caller_output column names must be non-blank and bounded"
        }
        val type = column.path("type").textValue()
        require(LogicalType.entries.any { it.wire == type }) { "caller_output column carries an unknown type" }
        val nullable = column.get("nullable")
        require(nullable == null || nullable.isNull || nullable.isBoolean) { "caller_output 'nullable' must be a boolean" }
    }

    /** Overrides a model class's `ignoreUnknown = true` for this mapper only. */
    @JsonIgnoreProperties(ignoreUnknown = false)
    private abstract class RefuseUnknown

    private val LENIENT_MODEL: List<Class<*>>
        get() =
            listOf(
                Pipeline::class.java,
                Node::class.java,
                NodeSettings::class.java,
                PipelineNodeRef::class.java,
                Parameter::class.java,
                ParameterConstraints::class.java,
                PipelineSettings::class.java,
                TempdbSettings::class.java,
                PipelineCheck::class.java,
                CheckExpectation::class.java,
                RequestBodyDeclaration::class.java,
                TemplateRef::class.java,
            )

    private val TEMPDB_OUTPUT = setOf("target", "table", "rejects")
    private val DATASOURCE_OUTPUT = setOf("target", "datasource", "table", "mode")
    private val BARE_OUTPUT = setOf("target")
    private val COLUMN_FIELDS = setOf("name", "type", "nullable")
}
