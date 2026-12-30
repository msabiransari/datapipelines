package co.datapipelines.pages.internal

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.ReadPurpose

/**
 * Compiles a pipeline binding and its pageable validation (behavior record §4): both paging inputs are distinct
 * INTEGER parameters with positive graph-use evidence, and the order columns come from the caller's own facts.
 * Save and receive never execute: the only call is [co.datapipelines.pages.SourceReader.describe].
 */
internal class PipelineChecks(
    private val state: CompileState,
) {
    private val issues = state.issues

    fun compile(
        id: String,
        reader: ObjectReader,
        parameters: Map<String, ParameterModel>,
        shape: Pair<DesignPin, ShapeModel>?,
    ): BindingModel? {
        reader.closed(setOf("pipeline", "shape", "fields", "inputs", "cardinality", "required"), setOf("paging"))
        val pin = pipelinePin(reader)
        val many = BindingCompiler(state).cardinality(reader)
        val required = reader.boolean("required")
        val fields = reader.obj("fields")?.let { fieldMap(it, shape?.second) }
        val inputs = reader.obj("inputs")?.let { inputMap(it, parameters) }
        val paging = reader.obj("paging")?.let { paging(it, many) }
        if (pin == null || shape == null || many == null) return null
        if (required == null || fields == null || inputs == null) return null
        val described = describe(pin)
        if (described == null) {
            reader.issue("pipeline", "The pipeline could not be described for these pins")
            return null
        }
        checkInputs(reader, inputs, paging, described)
        checkColumns(reader, fields, described)
        paging?.let { checkPaging(reader.obj("paging") ?: reader, it, described) }
        return BindingModel.Pipeline(id, shape.second, shape.first, many, required, paging, pin, fields, inputs, described.parameters)
    }

    private fun pipelinePin(reader: ObjectReader): DesignPin? {
        val text = reader.string("pipeline") ?: return null
        val reference = BindingCompiler.pipelineReference(text)
        if (reference == null) {
            reader.issue("pipeline", "Must be pipeline-name@version")
            return null
        }
        val resolved = BindingCompiler.resolvePipeline(state, reference)
        if (resolved == null) {
            reader.issue("pipeline", "No pipeline ${reference.name}@${reference.version} in this workspace")
            return null
        }
        return state.declared(resolved, FamilyKey.PIPELINE.wire).also { state.pin(it, reader.at("pipeline")) }
    }

    private fun describe(pin: DesignPin): DescribeOutcome.Described? {
        val request = DescribeRequest(state.context.workspaceId, ReadPurpose.DESIGN_VALIDATION, null, pin, state.pins.toList())
        return when (val outcome = state.context.reader.describe(request)) {
            DescribeOutcome.ProviderUnavailable -> throw ProviderUnavailableSignal()
            is DescribeOutcome.Rejected -> null
            is DescribeOutcome.Described -> outcome
        }
    }

    private fun fieldMap(
        reader: ObjectReader,
        shape: ShapeModel?,
    ): Map<String, String>? {
        val mapped = reader.members.mapValues { it.value as? String }
        mapped.filterValues { it == null }.keys.forEach { reader.issue(it, "Must name one result column") }
        val publicIds = shape?.publicIds ?: return null
        if (mapped.keys != publicIds.toSet()) reader.here("Must map every public field ID and nothing else")
        val columns = mapped.values.filterNotNull()
        if (columns.toSet().size != columns.size) reader.here("Must map each field to a different column")
        return mapped.filterValues { it != null }.mapValues { it.value.orEmpty() }
    }

    private fun inputMap(
        reader: ObjectReader,
        parameters: Map<String, ParameterModel>,
    ): Map<String, String> {
        val inputs = linkedMapOf<String, String>()
        for ((input, raw) in reader.members) {
            inputParameter(reader, input, raw, parameters)?.let { inputs[input] = it }
        }
        if (inputs.values.toSet().size != inputs.size) reader.here("Must not map one parameter twice")
        return inputs
    }

    /** Reads one `inputs` member: a reserved selector is refused, else the parameter it names. */
    private fun inputParameter(
        reader: ObjectReader,
        input: String,
        raw: Any?,
        parameters: Map<String, ParameterModel>,
    ): String? {
        if (ReservedSelectors.reserved(input)) {
            issues.reservedSelector(reader.at(input), "'$input' is supplied by the server")
            return null
        }
        val mapping = reader.child(raw, reader.at(input)) ?: return null
        mapping.closed(setOf("parameter"))
        val parameter = mapping.string("parameter") ?: return null
        if (parameter !in parameters) mapping.issue("parameter", "Names no declared parameter")
        return parameter
    }

    private fun paging(
        reader: ObjectReader,
        many: Boolean?,
    ): PagingModel? {
        reader.closed(setOf("size", "offset_input", "limit_input", "order"))
        if (many != true) reader.issue("size", "Only a many binding pages")
        val size = BindingCompiler(state).pageSize(reader)
        val offset = serverInput(reader, "offset_input")
        val limit = serverInput(reader, "limit_input")
        val order = reader.array("order")?.map { it as? String }
        if (order != null && !distinctNames(order)) reader.issue("order", "Must be a nonempty list of distinct column names")
        if (offset != null && offset == limit) reader.issue("limit_input", "Must differ from offset_input")
        if (size == null || offset == null) return null
        if (limit == null || order == null) return null
        return PagingModel(size, offset, limit, order.filterNotNull())
    }

    /** A pipeline input the server fills while paging; a reserved selector is refused there and reads as absent. */
    private fun serverInput(
        reader: ObjectReader,
        key: String,
    ): String? {
        val name = reader.string(key) ?: return null
        if (!ReservedSelectors.reserved(name)) return name
        issues.reservedSelector(reader.at(key), "'$name' is supplied by the server")
        return null
    }

    private fun distinctNames(order: List<String?>): Boolean =
        order.isNotEmpty() && order.none { it == null } && order.toSet().size == order.size

    private fun checkInputs(
        reader: ObjectReader,
        inputs: Map<String, String>,
        paging: PagingModel?,
        described: DescribeOutcome.Described,
    ) {
        val declared = described.parameters.map { it.name }.toSet()
        val server = setOfNotNull(paging?.offsetInput, paging?.limitInput)
        inputs.keys.filter { it !in declared || it in server }.forEach {
            reader.issue("inputs", "'$it' is not a user input of the pipeline")
        }
    }

    private fun checkColumns(
        reader: ObjectReader,
        fields: Map<String, String>,
        described: DescribeOutcome.Described,
    ) {
        val columns = described.columns ?: return
        fields.forEach { (field, column) ->
            if (columns.count { it.name == column } != 1) reader.issue("fields", "'$field' must name exactly one result column")
        }
    }

    private fun checkPaging(
        reader: ObjectReader,
        paging: PagingModel,
        described: DescribeOutcome.Described,
    ) {
        for (input in listOfNotNull(paging.offsetInput, paging.limitInput)) {
            val parameter = described.parameters.firstOrNull { it.name == input }
            val key = if (input == paging.offsetInput) "offset_input" else "limit_input"
            when {
                parameter == null || parameter.type != PagesType.INTEGER -> reader.issue(key, "Must be an INTEGER pipeline parameter")
                input !in described.evidence -> reader.issue(key, "The pipeline graph shows no read of '$input'")
            }
        }
        checkOrder(reader, paging.order, described)
    }

    private fun checkOrder(
        reader: ObjectReader,
        order: List<String>,
        described: DescribeOutcome.Described,
    ) {
        val columns: List<ColumnFact> =
            described.columns ?: if (described.callerKind == CallerKind.SCRIPT) emptyList() else return
        for (name in order) {
            val matches = columns.filter { it.name == name }
            val column = matches.singleOrNull()
            val usable =
                column != null && column.type.comparable &&
                    (described.callerKind == CallerKind.SQL || column.nullable == false)
            if (!usable) reader.issue("order", "'$name' must be exactly one comparable${scriptNote(described)} column")
        }
    }

    private fun scriptNote(described: DescribeOutcome.Described): String =
        if (described.callerKind == CallerKind.SCRIPT) ", declared non-null" else ""
}
