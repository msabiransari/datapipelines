package co.datapipelines.pages.internal

import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.ObjectReference
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PipelineResolution
import co.datapipelines.pages.ShapeResolution
import co.datapipelines.pipeline.PipelineNameGrammar

/** Compiles the `bindings` map: record and pipeline bindings with their shapes and paging. */
internal class BindingCompiler(
    private val state: CompileState,
) {
    private val issues = state.issues
    private val pipelines = PipelineChecks(state)

    fun compile(
        map: ObjectReader,
        parameters: Map<String, ParameterModel>,
        route: RouteModel?,
    ): Map<String, BindingModel>? {
        state.limit(LimitSetting.MAX_BINDINGS, map.members.size.toLong(), map.path)
        val compiled = linkedMapOf<String, BindingModel>()
        for ((id, raw) in map.members) {
            binding(map, id, raw, parameters)?.let { compiled[id] = it }
        }
        route?.placeholder?.let { checkDetail(map, compiled.values, it) }
        return if (compiled.size == map.members.size) compiled else null
    }

    private fun binding(
        map: ObjectReader,
        id: String,
        raw: Any?,
        parameters: Map<String, ParameterModel>,
    ): BindingModel? {
        val path = map.at(id)
        if (!IDENTIFIER.matches(id)) {
            issues.invalid(path, "A binding ID must match ${IDENTIFIER.pattern}")
            return null
        }
        if ("p_$id" in parameters) issues.invalid("/parameters/p_$id", "Collides with the generated paging key of '$id'")
        val reader = map.child(raw, path) ?: return null
        return when {
            reader.has("records") -> records(id, reader, parameters)
            reader.has("pipeline") -> pipelines.compile(id, reader, parameters, shape(reader))
            else -> null.also { issues.invalid(path, "Must be a record or a pipeline binding") }
        }
    }

    private fun records(
        id: String,
        reader: ObjectReader,
        parameters: Map<String, ParameterModel>,
    ): BindingModel? {
        reader.closed(setOf("type", "records", "cardinality", "required"), setOf("paging", "slug_parameter", "enumerate"))
        val type = reader.matching("type", PageCompiler.SITE, "a record type slug of 1 to 63 characters")
        val shape = shapeAt(reader, "records")
        val many = cardinality(reader)
        val required = reader.boolean("required")
        val paging = reader.obj("paging")?.let { recordPaging(it, many) }
        val slug = slugParameter(reader, many, parameters)
        val enumerate = reader.boolean("enumerate") ?: false
        if (enumerate && (many != false || required != true)) reader.issue("enumerate", "Only a required record detail enumerates")
        if (type == null || shape == null) return null
        if (many == null || required == null) return null
        return BindingModel.Records(id, shape.second, shape.first, many, required, paging, type, slug, enumerate)
    }

    /** Reads `slug_parameter`: a one-record binding names its path parameter, nothing else names one. */
    private fun slugParameter(
        reader: ObjectReader,
        many: Boolean?,
        parameters: Map<String, ParameterModel>,
    ): String? {
        val slug = reader.string("slug_parameter")
        if (many == false && slug == null) reader.issue("slug_parameter", "A record detail names its path parameter")
        if (slug != null && (many != false || parameters[slug]?.from != ParameterSource.PATH)) {
            reader.issue("slug_parameter", "Must name the path parameter of a one-record binding")
        }
        return slug
    }

    private fun shape(reader: ObjectReader): Pair<DesignPin, ShapeModel>? = shapeAt(reader, "shape")

    /** Resolves a `Shape@v/public` reference at [key] and compiles the stored shape. */
    fun shapeAt(
        reader: ObjectReader,
        key: String,
    ): Pair<DesignPin, ShapeModel>? {
        val text = reader.string(key) ?: return null
        val match = SHAPE_REFERENCE.matchEntire(text)
        val name = match?.groupValues?.get(1)
        val version = match?.groupValues?.get(2)?.toIntOrNull()
        if (name == null || version == null || !ShapeCompiler.SHAPE_NAME.matches(name)) {
            reader.issue(key, "Must be Shape@version/public")
            return null
        }
        return when (val resolution = state.context.resolver.shape(state.context.workspaceId, ObjectReference(name, version))) {
            ShapeResolution.Unavailable -> throw ProviderUnavailableSignal()
            ShapeResolution.NotFound -> null.also { reader.issue(key, "No shape $name@$version in this workspace") }
            is ShapeResolution.Resolved -> compileShape(reader, key, resolution)
        }
    }

    private fun compileShape(
        reader: ObjectReader,
        key: String,
        resolution: ShapeResolution.Resolved,
    ): Pair<DesignPin, ShapeModel>? {
        val nested = Issues(PagesErrorCodes.SHAPE_INVALID_DESIGN)
        val root = state.decode(resolution.definition)?.let { ObjectReader(it, "", nested) }
        val shape = root?.let { ShapeCompiler(nested, presentation = null).compile(it) }
        if (shape == null || !nested.empty) {
            reader.issue(key, "The pinned shape is not a valid shape body")
            return null
        }
        val pin = state.declared(resolution.pin, SHAPE_FAMILY)
        state.pin(pin, reader.at(key))
        return pin to shape
    }

    /** Reads `cardinality`: true for many, false for one. */
    fun cardinality(reader: ObjectReader): Boolean? =
        when (reader.string("cardinality")) {
            "many" -> true
            "one" -> false
            null -> null
            else -> null.also { reader.issue("cardinality", "Must be one or many") }
        }

    private fun recordPaging(
        reader: ObjectReader,
        many: Boolean?,
    ): PagingModel? {
        reader.closed(setOf("size"))
        if (many != true) reader.issue("size", "Only a many binding pages")
        return pageSize(reader)?.let { PagingModel(it) }
    }

    /** Reads `size` (1..100, and within the effective max-rows). */
    fun pageSize(reader: ObjectReader): Int? {
        val size = reader.integer("size") ?: return null
        if (size !in 1..MAX_PAGE_SIZE) {
            reader.issue("size", "Must be 1 to $MAX_PAGE_SIZE")
            return null
        }
        state.limit(LimitSetting.MAX_ROWS, size, reader.at("size"))
        return size.toInt()
    }

    private fun checkDetail(
        map: ObjectReader,
        bindings: Collection<BindingModel>,
        placeholder: String,
    ) {
        val consumers =
            bindings.filter { binding ->
                when (binding) {
                    is BindingModel.Records -> binding.slugParameter == placeholder
                    is BindingModel.Pipeline -> placeholder in binding.inputs.values
                }
            }
        val primary = consumers.filter { !it.many && it.required }
        if (primary.size != 1) issues.invalid(map.path, "A detail route has exactly one required one-row binding of '$placeholder'")
    }

    companion object {
        const val MAX_PAGE_SIZE: Long = 100
        const val SHAPE_FAMILY: String = "shape"
        private val SHAPE_REFERENCE = Regex("(.+)@([1-9][0-9]{0,8})/public")

        /** Parses a `name@version` pipeline reference whose name follows the pipeline grammar. */
        fun pipelineReference(text: String): ObjectReference? {
            val at = text.lastIndexOf('@')
            if (at <= 0) return null
            val name = text.substring(0, at)
            val version = text.substring(at + 1).takeIf { it.matches(Regex("[1-9][0-9]{0,8}")) }?.toInt()
            return if (version != null && PipelineNameGrammar.matches(name)) ObjectReference(name, version) else null
        }

        /** Resolves a pipeline pin or throws when the resolver is unavailable. */
        fun resolvePipeline(
            state: CompileState,
            reference: ObjectReference,
        ): DesignPin? =
            when (val resolution = state.context.resolver.pipeline(state.context.workspaceId, reference)) {
                PipelineResolution.Unavailable -> throw ProviderUnavailableSignal()
                PipelineResolution.NotFound -> null
                is PipelineResolution.Resolved -> resolution.pin
            }
    }
}
