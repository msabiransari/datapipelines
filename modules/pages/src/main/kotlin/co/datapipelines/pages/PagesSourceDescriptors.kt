package co.datapipelines.pages

import co.datapipelines.pages.internal.BindingModel
import co.datapipelines.pages.internal.DemoChecker
import co.datapipelines.pages.internal.ListProps
import co.datapipelines.pages.internal.PageModel
import co.datapipelines.pages.internal.ParameterSource
import co.datapipelines.pages.internal.PropsModel
import co.datapipelines.pages.internal.SLUG
import co.datapipelines.pages.internal.WireValues
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime

/** Paging descriptor for a pipeline binding. */
data class PipelinePagingDescriptor(
    val size: Int,
    val offsetInput: String,
    val limitInput: String,
    val order: List<String>,
)

/** Public immutable descriptor of one pipeline binding compiled into a page. */
data class PipelineBindingDescriptor(
    val id: String,
    val pipelinePin: DesignPin,
    val shapePin: DesignPin,
    val publicFields: List<PagesField>,
    val displayedFieldIds: List<String>,
    val slugFieldIds: List<String>,
    val fields: Map<String, String>,
    val inputs: Map<String, String>,
    val many: Boolean,
    val required: Boolean,
    val paging: PipelinePagingDescriptor?,
    val pipelineParameters: List<PipelineParameter> = emptyList(),
)

/** Public immutable descriptor of one editorial record (`content:<type>`) binding compiled into a page. */
data class RecordBindingDescriptor(
    val id: String,
    val recordType: String,
    val shapePin: DesignPin,
    val publicFields: List<PagesField>,
    val many: Boolean,
    val required: Boolean,
    val pageSize: Int?,
    val slugParameter: String?,
)

/** Compiled page binding catalog exposed to Application orchestration without leaking internal models. */
data class PageBindingCatalog(
    val name: String,
    val site: String,
    val routePattern: String,
    val pathParameter: String?,
    val parameterDefaults: Map<String, PagesValue?>,
    val pipelineBindings: List<PipelineBindingDescriptor>,
    val componentBindings: Map<String, String>,
    val recordBindings: List<RecordBindingDescriptor> = emptyList(),
    val bindingOrder: List<String> = pipelineBindings.map { it.id } + recordBindings.map { it.id },
) {
    val isStatic: Boolean get() = pipelineBindings.isEmpty() && recordBindings.isEmpty()

    fun pipelineBinding(id: String): PipelineBindingDescriptor? = pipelineBindings.firstOrNull { it.id == id }

    fun recordBinding(id: String): RecordBindingDescriptor? = recordBindings.firstOrNull { it.id == id }

    fun pipelineBindingForComponent(componentId: String): PipelineBindingDescriptor? =
        componentBindings[componentId]?.let(::pipelineBinding)
}

/** Outcome of validating displayed field descriptors and row-currency siblings against actual result schema. */
sealed interface DescriptorValidationResult {
    data class Valid(
        val unmetLocalCurrency: Boolean,
        val descriptorsChecked: Int,
    ) : DescriptorValidationResult

    data class InvalidDesign(
        val fieldId: String,
        val reason: String,
    ) : DescriptorValidationResult

    data class SchemaMismatch(
        val fieldId: String,
        val reason: String,
    ) : DescriptorValidationResult

    data class LocalCurrencyRequired(
        val fieldId: String,
    ) : DescriptorValidationResult
}

/** Outcome of validating one live row against its shape, presentation formatters, and link slug rules. */
sealed interface LiveRowValidationResult {
    data object Valid : LiveRowValidationResult

    data class BindingDefect(
        val fieldId: String,
        val reason: String,
    ) : LiveRowValidationResult

    data class PresentationFault(
        val fieldId: String,
        val cause: Throwable,
    ) : LiveRowValidationResult
}

/**
 * Pages-owned descriptor inspection, presentation validation, live row validation, and tuple comparison
 * utilities shared by P6's Application coordinator and [ReleaseProbe] (#1352, B §4/S6, I 301–307).
 */
object PagesSourceDescriptors {
    private val NUMERIC_TYPES = setOf(PagesType.INTEGER, PagesType.BIGINTEGER, PagesType.DECIMAL, PagesType.BIGDECIMAL)

    fun from(compiled: CompileResult.Compiled): PageBindingCatalog? {
        val page = compiled.design.page ?: return null
        val componentBindings = linkedMapOf<String, String>()
        page.instances.forEach { instance ->
            instance.binding?.let { componentBindings[instance.id] = it }
        }
        val pipelines =
            page.bindings.values
                .filterIsInstance<BindingModel.Pipeline>()
                .map { binding -> toDescriptor(page, binding) }
        val records =
            page.bindings.values
                .filterIsInstance<BindingModel.Records>()
                .map { binding ->
                    RecordBindingDescriptor(
                        id = binding.id,
                        recordType = binding.type,
                        shapePin = binding.shapePin,
                        publicFields = binding.shape.publicFields,
                        many = binding.many,
                        required = binding.required,
                        pageSize = binding.paging?.size,
                        slugParameter = binding.slugParameter,
                    )
                }
        return PageBindingCatalog(
            name = page.name,
            site = page.site,
            routePattern = page.route.pattern,
            pathParameter = page.route.placeholder,
            parameterDefaults = page.parameters.mapValues { (_, param) -> param.default },
            pipelineBindings = pipelines,
            componentBindings = componentBindings,
            recordBindings = records,
            bindingOrder = page.bindings.keys.toList(),
        )
    }

    /**
     * Validates every displayed field descriptor of [binding] via [PagesPresentation.validateField] and verifies
     * required row-currency siblings against [actualSchema] BEFORE reading any row or selecting an empty state.
     *
     * Completes all currency-independent descriptor, display-scale, and sibling checks even if a field reports
     * [FieldCheck.LocalCurrencyMissing], so a schema or descriptor defect is never masked by unset currency.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun validateDisplayedDescriptors(
        binding: PipelineBindingDescriptor,
        actualSchema: List<ColumnFact>,
        presentation: PagesPresentation,
        allowUnconfiguredLocalCurrency: Boolean = false,
    ): DescriptorValidationResult {
        val fieldsById = binding.publicFields.associateBy { it.id }
        val columnsByName = actualSchema.groupBy { it.name }
        val displayed =
            binding.displayedFieldIds
                .mapNotNull { fieldsById[it] }
                .ifEmpty { binding.publicFields }
        var unmetCurrencyField: String? = null
        var checked = 0
        for (field in displayed) {
            checked++
            val columnName = binding.fields[field.id]
            val actualColumn = columnName?.let { columnsByName[it]?.singleOrNull() }
            if (actualColumn == null || actualColumn.type != field.type) {
                return DescriptorValidationResult.SchemaMismatch(field.id, "Actual schema column missing or mistyped")
            }
            val display = field.display
            if (display is PagesDisplay.RowMoney) {
                val siblingColName = binding.fields[display.field]
                val siblingCol = siblingColName?.let { columnsByName[it]?.singleOrNull() }
                if (siblingCol == null || siblingCol.type != PagesType.STRING) {
                    return DescriptorValidationResult.SchemaMismatch(
                        field.id,
                        "Row-currency sibling '${display.field}' is missing or not STRING in actual schema",
                    )
                }
            }
            when (val check = presentation.validateField(field, binding.publicFields)) {
                FieldCheck.Valid -> Unit
                FieldCheck.LocalCurrencyMissing -> if (unmetCurrencyField == null) unmetCurrencyField = field.id
                is FieldCheck.InvalidDescriptor -> return DescriptorValidationResult.InvalidDesign(field.id, check.message)
                FieldCheck.LimitExceeded -> return DescriptorValidationResult.InvalidDesign(field.id, "Display scale limit exceeded")
            }
        }
        if (unmetCurrencyField != null && !allowUnconfiguredLocalCurrency) {
            return DescriptorValidationResult.LocalCurrencyRequired(unmetCurrencyField)
        }
        return DescriptorValidationResult.Valid(unmetLocalCurrency = unmetCurrencyField != null, descriptorsChecked = checked)
    }

    /**
     * Validates one live row's projected fields against declared types, nullability, precision, scale, bounds,
     * presentation formatting, and projected link slugs.
     */
    @Suppress("ReturnCount")
    fun validateLiveRow(
        binding: PipelineBindingDescriptor,
        row: Map<String, PagesValue?>,
        presentation: PagesPresentation,
        allowUnconfiguredLocalCurrency: Boolean = false,
    ): LiveRowValidationResult {
        for (field in binding.publicFields) {
            validateLiveField(field, row, presentation, allowUnconfiguredLocalCurrency)?.let { return it }
        }
        for (slugField in binding.slugFieldIds) {
            val slug = (row[slugField] as? PagesValue.Text)?.value
            if (slug == null || !SLUG.matches(slug)) {
                return LiveRowValidationResult.BindingDefect(slugField, "Projected pipeline slug is missing or invalid")
            }
        }
        return LiveRowValidationResult.Valid
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun validateLiveField(
        field: PagesField,
        row: Map<String, PagesValue?>,
        presentation: PagesPresentation,
        allowUnconfiguredLocalCurrency: Boolean,
    ): LiveRowValidationResult? {
        val value = row[field.id]
        val read = WireValues.read(field, WireValues.wire(value))
        if (read !is WireValues.Read.Value || read.value != value) {
            return LiveRowValidationResult.BindingDefect(field.id, "Live value does not match declared field contract")
        }
        val currency = (field.display as? PagesDisplay.RowMoney)?.let { (row[it.field] as? PagesValue.Text)?.value }
        val formatted =
            try {
                presentation.format(field, value, currency)
            } catch (e: Exception) {
                return LiveRowValidationResult.PresentationFault(field.id, e)
            }
        return classifyFormatResult(field.id, formatted, allowUnconfiguredLocalCurrency)
    }

    private fun classifyFormatResult(
        fieldId: String,
        formatted: FormatResult,
        allowUnconfiguredLocalCurrency: Boolean,
    ): LiveRowValidationResult? =
        when (formatted) {
            is FormatResult.Formatted -> {
                null
            }

            is FormatResult.Mismatch -> {
                LiveRowValidationResult.BindingDefect(fieldId, formatted.message)
            }

            FormatResult.LimitExceeded -> {
                LiveRowValidationResult.BindingDefect(fieldId, "Presentation numeric digit limit exceeded")
            }

            is FormatResult.Refused -> {
                if (formatted.check == FieldCheck.LocalCurrencyMissing && allowUnconfiguredLocalCurrency) {
                    null
                } else {
                    LiveRowValidationResult.BindingDefect(fieldId, "Field refused by presentation: ${formatted.check}")
                }
            }
        }

    /** Exact canonical UTF-8 byte length of one projected public row (matching `DemoChecker.canonicalBytes`). */
    fun canonicalProjectedRowBytes(row: Map<String, PagesValue?>): Long = DemoChecker.canonicalBytes(row)

    /** Validates one order-key scalar value against its comparable type. */
    fun isValidOrderKeyValue(
        type: PagesType,
        value: PagesValue?,
    ): Boolean {
        if (value == null || !type.comparable) return false
        val field = PagesField("key", "Key", type, nullable = false)
        val raw = WireValues.wire(value) ?: return false
        return WireValues.scalar(field, raw) == value
    }

    /**
     * Compares two non-null order tuples lexicographically in declared order: finite numeric value for numeric
     * types, chronological value within temporal type, and Unicode code point order for STRING (U+E000 < U+10000).
     */
    fun compareOrderTuples(
        types: List<PagesType>,
        left: List<PagesValue>,
        right: List<PagesValue>,
    ): Int {
        for (i in types.indices) {
            val cmp = compareScalar(types[i], left[i], right[i])
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun compareScalar(
        type: PagesType,
        left: PagesValue,
        right: PagesValue,
    ): Int {
        if (type in NUMERIC_TYPES) {
            return requireNotNull(WireValues.number(left)).compareTo(requireNotNull(WireValues.number(right)))
        }
        val a = (left as PagesValue.Text).value
        val b = (right as PagesValue.Text).value
        return when (type) {
            PagesType.TIMESTAMP -> Instant.parse(a).compareTo(Instant.parse(b))
            PagesType.TIME -> LocalTime.parse(a).compareTo(LocalTime.parse(b))
            PagesType.DATE -> LocalDate.parse(a).compareTo(LocalDate.parse(b))
            else -> java.util.Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray())
        }
    }

    private fun toDescriptor(
        page: PageModel,
        binding: BindingModel.Pipeline,
    ): PipelineBindingDescriptor {
        val instances = page.instances.filter { it.binding == binding.id }
        val displayed = linkedSetOf<String>()
        val slugs = linkedSetOf<String>()
        for (instance in instances) {
            when (val props = instance.props) {
                is PropsModel.Table -> {
                    props.columns.forEach { (fieldId, _) -> displayed += fieldId }
                }

                is PropsModel.Items -> {
                    displayed += props.textField
                    props.slugField?.takeIf { it != ListProps.RECORD_SLUG }?.let {
                        displayed += it
                        slugs += it
                    }
                }

                else -> {}
            }
        }
        return PipelineBindingDescriptor(
            id = binding.id,
            pipelinePin = binding.pipelinePin,
            shapePin = binding.shapePin,
            publicFields = binding.shape.publicFields,
            displayedFieldIds = displayed.toList(),
            slugFieldIds = slugs.toList(),
            fields = binding.fields,
            inputs = binding.inputs,
            many = binding.many,
            required = binding.required,
            paging =
                binding.paging?.let { p ->
                    PipelinePagingDescriptor(
                        size = p.size,
                        offsetInput = requireNotNull(p.offsetInput),
                        limitInput = requireNotNull(p.limitInput),
                        order = p.order,
                    )
                },
            pipelineParameters = binding.pipelineParameters,
        )
    }

    /**
     * Validates a pageable binding's probe [binds] against its compiled [PipelineParameter] contract
     * (non-null required parameters and scalar type parseability).
     */
    fun satisfiesPipelineParameters(
        parameters: List<PipelineParameter>,
        binds: Map<String, PagesValue?>,
    ): Boolean =
        parameters.all { param ->
            val value = binds[param.name]
            if (value == null) {
                param.nullable
            } else {
                val wire = WireValues.wire(value) ?: return@all false
                val field = PagesField(param.name, param.name, param.type, param.nullable)
                WireValues.read(field, wire) is WireValues.Read.Value
            }
        }

    /** Validates operation probe `inputs` per B §4 & A2: require iff a pageable pipeline consumes the route path param. */
    fun acceptsProbeInputs(
        compiled: CompileResult.Compiled,
        inputs: Map<String, String>?,
    ): Boolean {
        val page = compiled.design.page ?: return inputs == null
        val pipelines =
            page.bindings.values
                .filterIsInstance<BindingModel.Pipeline>()
                .filter { it.paging != null }
        val path = page.route.placeholder?.takeIf { key -> pipelines.any { key in it.inputs.values } }
        if (pipelines.isEmpty() || path == null) return inputs == null
        val slug = inputs?.get(path) ?: return false
        val parameter = page.parameters.getValue(path)
        return inputs.size == 1 &&
            parameter.from == ParameterSource.PATH &&
            SLUG.matches(slug) &&
            WireValues.read(parameter.field, slug) is WireValues.Read.Value
    }
}
