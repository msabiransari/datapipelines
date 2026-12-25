package co.datapipelines.pages.internal

import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesType

/** Compiles the `parameters` map: path and query declarations (behavior record §4 Parameter). */
internal class ParameterCompiler(
    private val state: CompileState,
) {
    private val issues = state.issues

    fun compile(map: ObjectReader): Map<String, ParameterModel>? {
        if (map.members.size > MAX_PARAMETERS) issues.invalid(map.path, "A page declares at most $MAX_PARAMETERS parameters")
        val compiled = sortedMapOf<String, ParameterModel>()
        for ((id, raw) in map.members) {
            val path = map.at(id)
            if (admitted(id, path)) map.child(raw, path)?.let { parameter(id, it) }?.let { compiled[id] = it }
        }
        return if (compiled.size == map.members.size) compiled.toMap(LinkedHashMap()) else null
    }

    /** Whether [id] may name a parameter: a reserved selector or a malformed ID is reported and refused. */
    private fun admitted(
        id: String,
        path: String,
    ): Boolean =
        when {
            ReservedSelectors.reserved(id) -> false.also { issues.reservedSelector(path, "'$id' is chosen by the server") }
            !IDENTIFIER.matches(id) -> false.also { issues.invalid(path, "A parameter ID must match ${IDENTIFIER.pattern}") }
            else -> true
        }

    private fun parameter(
        id: String,
        reader: ObjectReader,
    ): ParameterModel? {
        reader.closed(setOf("from", "type", "nullable"), setOf("label", "default", "min", "max", "choices"))
        val from =
            when (reader.string("from")) {
                "path" -> ParameterSource.PATH
                "query" -> ParameterSource.QUERY
                null -> null
                else -> null.also { reader.issue("from", "Must be path or query") }
            }
        val type = FieldParts.type(reader)
        val nullable = reader.boolean("nullable")
        if (from == null || type == null || nullable == null) return null
        val label = if (from == ParameterSource.QUERY) FieldParts.label(reader) else null
        val choices = FieldParts.choices(reader, type, nullable)
        val base = PagesField(id = id, label = label ?: id, type = type, nullable = nullable, choices = choices)
        val field = FieldParts.bounds(reader, base)
        return when (from) {
            ParameterSource.PATH -> path(reader, field)
            ParameterSource.QUERY -> query(reader, field, label)
        }
    }

    private fun path(
        reader: ObjectReader,
        field: PagesField,
    ): ParameterModel? {
        if (reader.has("label") || reader.has("default")) reader.issue("from", "A path parameter has no label or default")
        if (field.type != PagesType.STRING || field.nullable) reader.issue("type", "A path parameter is a non-null STRING")
        return ParameterModel(field.id, ParameterSource.PATH, field, null)
    }

    private fun query(
        reader: ObjectReader,
        field: PagesField,
        label: String?,
    ): ParameterModel? {
        if (!reader.has("label")) reader.issue("label", "A query parameter has a label")
        val default =
            if (reader.has("default")) {
                when (val read = WireValues.read(field, reader.members["default"])) {
                    is WireValues.Read.Value -> read.value
                    is WireValues.Read.Refused -> null.also { reader.issue("default", read.reason) }
                }
            } else {
                null
            }
        if (!reader.has("default") && !field.nullable) reader.issue("default", "A non-null query parameter needs a default")
        return if (label != null) ParameterModel(field.id, ParameterSource.QUERY, field, default) else null
    }

    companion object {
        /** The fixed v1 bound on declared parameters per page. */
        const val MAX_PARAMETERS: Int = 32
    }
}
