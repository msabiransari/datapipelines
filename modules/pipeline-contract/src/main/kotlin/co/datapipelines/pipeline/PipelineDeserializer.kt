package co.datapipelines.pipeline

import co.datapipelines.typesystem.LogicalType
import co.datapipelines.typesystem.ParameterCardinality
import co.datapipelines.typesystem.ParameterConstraints
import co.datapipelines.typesystem.StagingEngine
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.exc.InvalidNullException
import com.fasterxml.jackson.databind.exc.MismatchedInputException
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException
import java.math.BigDecimal
import java.math.BigInteger

/**
 * Reads pipeline JSON into the typed model, applying the D1 omitted-`output` default
 * (§17.2 step 1).
 *
 * ## Why there is a pre-scan
 *
 * Six §12 rules are about **wire values that have no typed representation**: a `type` of
 * `"SELECT"`, a `target` of `"kafka"`, a `mode` of `"upsert"`, a parameter `type` of
 * `"NULL"`, an engine of `"DUCKDB"`. Once such a payload is bound, the offending value is
 * either gone or the binding has already thrown — so the validator downstream physically
 * cannot report `type_invalid` or `output_target_invalid`, and the author would get a
 * Jackson stack trace instead of a catalog code.
 *
 * The pre-scan reads those values off the JSON tree first, collects **all** of them (§17.2:
 * exhaustive, not fail-fast), and only binds a document whose enum-valued fields are all in
 * catalog. Every other §12 rule is checked by [PipelineValidator] against the typed model,
 * where it belongs.
 *
 * ## Malformed JSON is not this class's error
 *
 * A syntax error, an unknown key, or a required key that is missing propagates as Jackson's own
 * exception. §13 has no code for "this is not pipeline JSON" — that is a transport-level concern
 * the REST layer answers (rest-api §10.2), and inventing a code here would put a second,
 * drifting catalog in the codebase.
 *
 * ## A value of the wrong JSON type IS this class's refusal (#333)
 *
 * A number or a boolean where the model declares a `String` is a different failure: Jackson
 * binds it as text unless the mapper's coercion config refuses it ([PipelineJson] does), and its
 * own message QUOTES the value. [WrongTypeRefusal] turns it into a [DeserializationOutcome.Rejected]
 * naming the path and the expected shape — never the value — under the family's existing
 * malformed-body stand-in, `schema_version_unsupported`, with `details.reason` `wrong_type`.
 */
class PipelineDeserializer(
    private val mapper: ObjectMapper = PipelineJson.objectMapper(),
) {
    /**
     * Parses [json] into a [Pipeline], or reports the wire-value failures that stop it being
     * a pipeline at all.
     *
     * The returned model is *syntactically* sound only. Semantic validation (§12) is
     * [PipelineValidator]'s job and runs next (§17.2).
     */
    fun read(json: String): DeserializationOutcome = fromTree(mapper.readTree(json))

    /** As [read], for a document already parsed into a tree. */
    fun fromTree(tree: JsonNode): DeserializationOutcome {
        val failures = WireValueScan(tree).run()
        return if (failures.isEmpty()) {
            try {
                val parsed = mapper.treeToValue(tree, Pipeline::class.java)
                DeserializationOutcome.Parsed(parsed.copy(settings = parsed.settings.canonicalized()))
            } catch (err: MismatchedInputException) {
                WrongTypeRefusal.of(err)?.let { DeserializationOutcome.Rejected(ValidationResult(listOf(it))) } ?: throw err
            }
        } else {
            DeserializationOutcome.Rejected(ValidationResult(failures))
        }
    }

    /** As [read], but throws [PipelineValidationException] instead of returning a rejection. */
    fun readOrThrow(json: String): Pipeline =
        when (val outcome = read(json)) {
            is DeserializationOutcome.Parsed -> outcome.pipeline
            is DeserializationOutcome.Rejected -> throw PipelineValidationException(outcome.result)
        }
}

/** The result of [PipelineDeserializer.read]. */
sealed interface DeserializationOutcome {
    data class Parsed(
        val pipeline: Pipeline,
    ) : DeserializationOutcome

    data class Rejected(
        val result: ValidationResult,
    ) : DeserializationOutcome
}

/**
 * The wire-value pre-scan described on [PipelineDeserializer].
 *
 * One instance per document; [run] is the whole API. Failures are collected in document
 * order so an editor highlighting them walks the pipeline top to bottom.
 */
private class WireValueScan(
    private val tree: JsonNode,
) {
    private val failures = mutableListOf<ValidationFailure>()

    fun run(): List<ValidationFailure> {
        scanEngine()
        scanResultSettings()
        scanParameters()
        scanNodes()
        return failures.toList()
    }

    private fun scanEngine() {
        val engine = tree.path("settings").path("tempdb").path("engine")
        if (engine.isMissingNode || engine.isNull) return
        val wire = engine.asTextOrNull()
        if (StagingEngine.fromWireOrNull(wire) == null) {
            add(
                PipelineErrorCodes.Validation.TEMPDB_ENGINE_UNSUPPORTED,
                "settings.tempdb.engine",
                "Unsupported staging engine '${wire.truncateForError()}'. v1 supports ${StagingEngine.WIRE_VALUES}.",
                mapOf("value" to wire.truncateForError(), "supported" to StagingEngine.WIRE_VALUES),
            )
        }
    }

    /**
     * §12.8 (#1287) — strict raw-tree scan of `settings.result` before Jackson binding.
     * Rejects explicit nulls, wrong JSON types, string booleans, unknown nested properties,
     * and unknown or wrong-case profile names without echoing any raw value.
     */
    private fun scanResultSettings() {
        val settings = tree.path("settings")
        if (!settings.isObject || !settings.has("result")) return
        val result = settings.get("result")
        when {
            result.isNull -> {
                resultSettingsInvalid("settings.result", "null", "settings.result must not be null; omit the block instead.")
            }

            !result.isObject -> {
                resultSettingsInvalid("settings.result", "type", "settings.result must be a JSON object.")
            }

            else -> {
                result.properties().forEach { (key, value) -> scanResultSettingProperty(key, value) }
            }
        }
    }

    private fun scanResultSettingProperty(
        key: String,
        value: JsonNode,
    ) {
        when (key) {
            "cache" -> {
                scanResultCache(value)
            }

            "retention" -> {
                scanResultRetention(value)
            }

            else -> {
                val safePath = "settings.result.${key.truncateForError()}".truncateForErrorPath()
                resultSettingsInvalid(
                    safePath,
                    "unknown_property",
                    "Unknown property under settings.result; allowed properties are ${ResultSettings.ALLOWED_KEYS}.",
                    mapOf("allowed" to ResultSettings.ALLOWED_KEYS),
                )
            }
        }
    }

    private fun scanResultCache(value: JsonNode) {
        when {
            value.isNull -> {
                resultSettingsInvalid("settings.result.cache", "null", "settings.result.cache must not be null.")
            }

            !value.isBoolean -> {
                resultSettingsInvalid("settings.result.cache", "type", "settings.result.cache must be a JSON boolean.")
            }
        }
    }

    private fun scanResultRetention(value: JsonNode) {
        when {
            value.isNull -> {
                resultSettingsInvalid("settings.result.retention", "null", "settings.result.retention must not be null.")
            }

            !value.isTextual -> {
                resultSettingsInvalid("settings.result.retention", "type", "settings.result.retention must be a JSON string.")
            }

            ResultRetentionProfile.fromWireOrNull(value.asText()) == null -> {
                resultSettingsInvalid(
                    "settings.result.retention",
                    "unsupported_profile",
                    "settings.result.retention must be one of ${ResultRetentionProfile.WIRE_VALUES}.",
                    mapOf("supported" to ResultRetentionProfile.WIRE_VALUES),
                )
            }
        }
    }

    private fun resultSettingsInvalid(
        path: String,
        reason: String,
        message: String,
        extra: Map<String, Any?> = emptyMap(),
    ) = add(
        PipelineErrorCodes.Validation.RESULT_SETTINGS_INVALID,
        path,
        message,
        mapOf("reason" to reason) + extra,
    )

    private fun scanParameters() {
        val parameters = tree.path("parameters")
        if (!parameters.isObject) return
        parameters.properties().forEach { (name, descriptor) ->
            val wire = descriptor.path("type").asTextOrNull()
            val type = wire?.let { value -> LogicalType.entries.firstOrNull { it.wire == value } }
            if (type == null || type !in Parameter.ALLOWED_TYPES) {
                add(
                    PipelineErrorCodes.Validation.PARAMETER_TYPE_INVALID,
                    "parameters.${name.truncateForError()}.type",
                    "Parameter '${name.truncateForError()}' declares type '${wire.truncateForError()}'; " +
                        "allowed: ${Parameter.ALLOWED_TYPE_WIRE_VALUES}.",
                    mapOf("value" to wire.truncateForError(), "allowed" to Parameter.ALLOWED_TYPE_WIRE_VALUES),
                )
            }
            scanCardinality(name, descriptor)
            scanConstraints(name, descriptor)
        }
    }

    /**
     * §12.7 `cardinality_unsupported` for a value that is not a cardinality at all (#194). `MULTI`
     * binds — it IS one, shared with the parameter engine — and `ParameterRules` refuses it on
     * the typed model; `"TRIPLE"` or a number has no typed representation, so it is refused
     * here, with the same code, before binding could throw.
     */
    private fun scanCardinality(
        name: String,
        descriptor: JsonNode,
    ) {
        val node = descriptor.path("cardinality")
        if (node.isMissingNode || node.isNull) return
        val wire = node.asTextOrNull()
        if (ParameterCardinality.fromWireOrNull(wire) != null) return
        add(
            PipelineErrorCodes.Validation.CARDINALITY_UNSUPPORTED,
            "parameters.${name.truncateForError()}.cardinality",
            "Parameter '${name.truncateForError()}' declares cardinality '${(wire ?: node.toString()).truncateForError()}'; " +
                "a pipeline parameter is ${ParameterCardinality.SINGLE.wire}.",
            mapOf(
                "parameter" to name.truncateForError(),
                "value" to (wire ?: node.toString()).truncateForError(),
                "supported" to listOf(ParameterCardinality.SINGLE.wire),
            ),
        )
    }

    /**
     * §12.7 `constraint_invalid` for a `constraints` block whose SHAPE has no typed reading
     * (#194): not an object, a key the catalogue does not define — a misspelt `minimum` would
     * otherwise be silently absent, the constraint the author believes in never applied — a
     * length that is not a JSON integer, a pattern that is not a string. What the values MEAN
     * (a bound in the parameter's type, `min <= max`, a pattern that compiles) is
     * `ParameterRules`' job on the typed model.
     */
    private fun scanConstraints(
        name: String,
        descriptor: JsonNode,
    ) {
        val node = descriptor.path("constraints")
        if (node.isMissingNode || node.isNull) return
        val path = "parameters.${name.truncateForError()}.constraints"
        if (!node.isObject) {
            constraintInvalid(name, path, "not_an_object", "constraints must be a JSON object; got a ${node.nodeType.name.lowercase()}")
            return
        }
        node.properties().forEach { (key, value) ->
            val keyPath = "$path.${key.truncateForError()}"
            when {
                key !in ParameterConstraints.KEYS -> {
                    constraintInvalid(
                        name,
                        keyPath,
                        "unknown_key",
                        "'${key.truncateForError()}' is not a constraint; allowed: ${ParameterConstraints.KEYS.sorted()}",
                    )
                }

                // A JSON null is an absent constraint, whatever the key.
                key in ParameterConstraints.LENGTH_KEYS && !value.isNull && !(value.isIntegralNumber && value.canConvertToInt()) -> {
                    constraintInvalid(
                        name,
                        keyPath,
                        "length_not_an_integer",
                        "$key must be a JSON integer; got ${value.nodeType.name.lowercase()}",
                    )
                }

                key == "pattern" && !value.isNull && !value.isTextual -> {
                    constraintInvalid(
                        name,
                        keyPath,
                        "pattern_not_a_string",
                        "pattern must be a JSON string; got ${value.nodeType.name.lowercase()}",
                    )
                }
            }
        }
    }

    private fun constraintInvalid(
        name: String,
        path: String,
        reason: String,
        message: String,
    ) = add(
        PipelineErrorCodes.Validation.CONSTRAINT_INVALID,
        path,
        "Parameter '${name.truncateForError()}': $message.",
        mapOf("parameter" to name.truncateForError(), "reason" to reason),
    )

    private fun scanNodes() {
        val nodes = tree.path("nodes")
        if (!nodes.isArray) return
        nodes.forEachIndexed { index, node ->
            scanNodeType(index, node)
            scanNodeOutput(index, node)
            val delivery = node.path("delivery")
            if (!delivery.isMissingNode && !delivery.isNull && !delivery.isObject) {
                add(
                    PipelineErrorCodes.Lake.DELIVERY_INVALID_NODE,
                    "nodes[$index].delivery",
                    "Delivery must be an object with feed and id fields.",
                    emptyMap(),
                )
            }
        }
    }

    private fun scanNodeType(
        index: Int,
        node: JsonNode,
    ) {
        val wire = node.path("type").asTextOrNull()
        if (NodeType.fromWireOrNull(wire) == null) {
            add(
                PipelineErrorCodes.Validation.TYPE_INVALID,
                "nodes[$index].type",
                "Node type '${wire.truncateForError()}' is not one of ${NodeType.WIRE_VALUES}.",
                mapOf("value" to wire.truncateForError(), "allowed" to NodeType.WIRE_VALUES),
            )
        }
    }

    private fun scanNodeOutput(
        index: Int,
        node: JsonNode,
    ) {
        val output = node.path("output")
        if (output.isMissingNode || output.isNull) return
        if (!output.isObject) {
            add(
                PipelineErrorCodes.Validation.OUTPUT_TARGET_INVALID,
                "nodes[$index].output",
                "The output block must be an object with a 'target' field; got a ${output.nodeType}.",
                mapOf("allowed" to OutputTarget.WIRE_VALUES),
            )
            return
        }
        val targetWire = output.path("target").asTextOrNull()
        val target = OutputTarget.fromWireOrNull(targetWire)
        if (target == null) {
            add(
                PipelineErrorCodes.Validation.OUTPUT_TARGET_INVALID,
                "nodes[$index].output.target",
                "Output target '${targetWire.truncateForError()}' is not one of ${OutputTarget.WIRE_VALUES}.",
                mapOf("value" to targetWire.truncateForError(), "allowed" to OutputTarget.WIRE_VALUES),
            )
            return
        }
        if (target == OutputTarget.DATASOURCE) scanWriteMode(index, output)
        // §12.13 (7c, R5): `rejects` is a SCRIPT companion of a TEMPDB output. On a `caller`
        // target the typed model has no field to hold it, so the refusal lives here — silently
        // dropping a declared rejects table is exactly what R5 forbids.
        if (target == OutputTarget.CALLER && !output.path("rejects").let { it.isMissingNode || it.isNull }) {
            add(
                PipelineErrorCodes.Validation.SCRIPT_REJECTS_ON_CALLER,
                "nodes[$index].output.rejects",
                "Output target 'caller' takes no 'rejects' table — the caller result has nowhere " +
                    "to put rejected rows, and rejects are never silently dropped (R5).",
                mapOf("node" to node.path("id").asTextOrNull()?.truncateForError()),
            )
        }
    }

    /**
     * §12.4 `output_mode_invalid`, applied to an **absent** mode as well as a misspelled one.
     *
     * §4.7 lists `mode` among the fields a `datasource` target requires and defines no
     * default; §12.4 phrases the check as "when present". Rejecting the absent case is the
     * only reading that fails safe — the alternative is inventing a default, and half of the
     * enum (`replace`) TRUNCATES the target table.
     */
    private fun scanWriteMode(
        index: Int,
        output: JsonNode,
    ) {
        val modeNode = output.path("mode")
        val wire = modeNode.asTextOrNull()
        if (WriteMode.fromWireOrNull(wire) != null) return
        val absent = modeNode.isMissingNode || modeNode.isNull
        add(
            PipelineErrorCodes.Validation.OUTPUT_MODE_INVALID,
            "nodes[$index].output.mode",
            if (absent) {
                "A datasource output requires 'mode'; allowed: ${WriteMode.WIRE_VALUES}."
            } else {
                "Write mode '${wire.truncateForError()}' is not one of ${WriteMode.WIRE_VALUES}."
            },
            mapOf("value" to if (absent) null else wire.truncateForError(), "allowed" to WriteMode.WIRE_VALUES),
        )
    }

    private fun add(
        code: String,
        path: String,
        message: String,
        details: Map<String, Any?>,
    ) {
        failures += validationFailure(code, path, message, details)
    }
}

/**
 * The refusal for a document whose JSON value has the wrong shape for its declared field (#333).
 *
 * The path is spelled the way the validator's paths are (`nodes[0].description`), from the field
 * names and indexes Jackson recorded, and clipped as reflected input; the message names the
 * expected shape and never Jackson's text, which contains the offending value. A failure that is
 * not a wrong type (an unknown key, a missing required key) is not this class's: [of] is null.
 */
private object WrongTypeRefusal {
    fun of(err: MismatchedInputException): ValidationFailure? {
        if (err is UnrecognizedPropertyException || err is InvalidNullException) return null
        val path = pathOf(err)
        val expected = expectedShape(err.targetType)
        val subject = if (path.isEmpty()) "The pipeline document" else "'$path'"
        return validationFailure(
            PipelineErrorCodes.Validation.SCHEMA_VERSION_UNSUPPORTED,
            path,
            "$subject has the wrong JSON type: expected $expected.",
            mapOf("reason" to "wrong_type", "expected" to expected),
        )
    }

    private fun pathOf(err: MismatchedInputException): String =
        err.path
            .fold("") { acc, ref ->
                when {
                    ref.fieldName != null -> if (acc.isEmpty()) ref.fieldName else "$acc.${ref.fieldName}"
                    ref.index >= 0 -> "$acc[${ref.index}]"
                    else -> acc
                }
            }.truncateForErrorPath()

    private fun expectedShape(target: Class<*>?): String =
        when {
            target == null -> "a value of the declared type"
            CharSequence::class.java.isAssignableFrom(target) -> "a string"
            target == Boolean::class.javaObjectType || target == Boolean::class.javaPrimitiveType -> "a boolean"
            target in INTEGERS || target == BigInteger::class.java -> "an integer"
            target in DECIMALS || target == BigDecimal::class.java || target == Number::class.java -> "a number"
            target.isArray || Collection::class.java.isAssignableFrom(target) -> "an array"
            else -> "an object"
        }

    private val INTEGERS: Set<Class<*>> =
        setOf(Int::class, Long::class, Short::class, Byte::class).flatMap { listOf(it.javaPrimitiveType!!, it.javaObjectType) }.toSet()

    private val DECIMALS: Set<Class<*>> =
        setOf(Double::class, Float::class).flatMap { listOf(it.javaPrimitiveType!!, it.javaObjectType) }.toSet()
}
