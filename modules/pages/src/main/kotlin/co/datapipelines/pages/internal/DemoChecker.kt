package co.datapipelines.pages.internal

import co.datapipelines.pages.FormatResult
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesDisplay
import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesValue
import co.datapipelines.typesystem.body.StructuredBody

/**
 * Checks the optional saved samples (behavior record §4 Saved sample data): exact input keys, one ordered array per
 * binding, exact public row keys in DP wire types, cardinality, max-rows and page size, then max-projected-bytes over
 * the combined rows before any value is formatted, then every value through the presentation.
 */
internal class DemoChecker(
    private val state: CompileState,
) {
    private val issues = state.issues

    fun compile(
        demo: ObjectReader,
        page: PageModel,
    ): DemoModel? {
        demo.closed(setOf("inputs", "rows"))
        val inputs = demo.obj("inputs")?.let { inputs(it, page) }
        val rows = demo.obj("rows")?.let { rows(it, page) }
        if (inputs == null || rows == null || !issues.empty) return null
        val bytes = rows.values.flatten().sumOf { row -> canonicalBytes(row) }
        if (!state.limitBytes(LimitSetting.MAX_PROJECTED_BYTES, bytes)) return null
        rows.forEach { (id, list) -> formatAll(page.bindings.getValue(id), list, "/demo/rows/$id", page) }
        return DemoModel(inputs, rows)
    }

    private fun inputs(
        reader: ObjectReader,
        page: PageModel,
    ): Map<String, PagesValue?>? {
        if (reader.members.keys != page.parameters.keys) reader.here("Must give exactly one value per declared parameter")
        val values = linkedMapOf<String, PagesValue?>()
        for ((id, parameter) in page.parameters) {
            if (id !in reader.members) continue
            when (val read = WireValues.read(parameter.field, reader.members[id])) {
                is WireValues.Read.Refused -> {
                    reader.issue(id, read.reason)
                }

                is WireValues.Read.Value -> {
                    val slug = (read.value as? PagesValue.Text)?.value
                    if (parameter.from == ParameterSource.PATH && (slug == null || !SLUG.matches(slug))) {
                        reader.issue(id, "Must be one route slug")
                    }
                    values[id] = read.value
                }
            }
        }
        return if (values.size == page.parameters.size) values else null
    }

    private fun rows(
        reader: ObjectReader,
        page: PageModel,
    ): Map<String, List<Map<String, PagesValue?>>>? {
        if (reader.members.keys != page.bindings.keys) reader.here("Must give one array per declared binding")
        val compiled = linkedMapOf<String, List<Map<String, PagesValue?>>>()
        for ((id, binding) in page.bindings) {
            val array = reader.array(id) ?: continue
            checkCount(reader, id, binding, array.size)
            val shape = binding.shape.publicFields
            val list =
                array.mapIndexedNotNull { i, raw ->
                    reader.child(raw, reader.at(id) + "/$i")?.let { row(it, shape) }
                }
            if (list.size == array.size) compiled[id] = list
        }
        return if (compiled.size == page.bindings.size) compiled else null
    }

    private fun checkCount(
        reader: ObjectReader,
        id: String,
        binding: BindingModel,
        count: Int,
    ) {
        if (!binding.many && count != 1) reader.issue(id, "A binding of cardinality one takes exactly one row")
        if (binding.many) state.limit(LimitSetting.MAX_ROWS, count.toLong(), reader.at(id))
        val size = binding.paging?.size
        if (size != null && count > size) reader.issue(id, "Exceeds the declared page size ($size)")
    }

    private fun row(
        reader: ObjectReader,
        shape: List<PagesField>,
    ): Map<String, PagesValue?>? {
        val ids = shape.map { it.id }
        if (reader.members.keys != ids.toSet()) reader.here("Must hold exactly the public fields ${ids.sorted()}")
        val values = linkedMapOf<String, PagesValue?>()
        for (field in shape) {
            if (field.id !in reader.members) continue
            when (val read = WireValues.read(field, reader.members[field.id])) {
                is WireValues.Read.Refused -> reader.issue(field.id, read.reason)
                is WireValues.Read.Value -> values[field.id] = read.value
            }
        }
        return if (values.size == shape.size) values else null
    }

    private fun formatAll(
        binding: BindingModel,
        rows: List<Map<String, PagesValue?>>,
        path: String,
        page: PageModel,
    ) {
        val shape = binding.shape.publicFields
        val slugFields = page.instances.filter { it.binding == binding.id }.mapNotNull { (it.props as? PropsModel.Items)?.slugField }
        rows.forEachIndexed { i, row ->
            for (field in shape) {
                val currency = (field.display as? PagesDisplay.RowMoney)?.let { (row[it.field] as? PagesValue.Text)?.value }
                val result = state.presentation.format(field, row[field.id], currency, validationOnly = true)
                refusal(result)?.let { issues.invalid("$path/$i/${field.id}", it) }
            }
            slugFields.filter { it != ListProps.RECORD_SLUG }.forEach { slugField ->
                val slug = (row[slugField] as? PagesValue.Text)?.value
                if (slug == null || !SLUG.matches(slug)) issues.invalid("$path/$i/$slugField", "Must be one non-null route slug")
            }
        }
    }

    private fun refusal(result: FormatResult): String? =
        when (result) {
            is FormatResult.Formatted -> null
            is FormatResult.Mismatch -> result.message
            FormatResult.LimitExceeded -> "Has more than 1024 digits"
            is FormatResult.Refused -> "Cannot be displayed under its field: ${result.check}"
        }

    companion object {
        /** The UTF-8 length of one row's compact canonical JSON, as the projected-byte budget counts it. */
        fun canonicalBytes(row: Map<String, PagesValue?>): Long {
            val text = StructuredBody.ObjectRoot(row.mapValues { WireValues.wire(it.value) }).canonical().orEmpty()
            return text.toByteArray(Charsets.UTF_8).size.toLong()
        }
    }
}
