package co.datapipelines.pages

import co.datapipelines.pages.internal.BindingModel
import co.datapipelines.pages.internal.DemoChecker
import co.datapipelines.pages.internal.PageModel
import co.datapipelines.pages.internal.ParameterSource
import co.datapipelines.pages.internal.SLUG
import co.datapipelines.pages.internal.WireValues
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.TimeUnit

private const val DEFAULT_DEADLINE_MS = 3_000L
private const val DEFAULT_SOURCE_BYTES = 2_097_152L

/** A failed release probe. Only the binding ID and public code cross the adapter boundary. */
data class ProbeRefusal(
    val code: String,
    val binding: String?,
)

/** Executes only pageable pipeline bindings. Production supplies the closed adapter until P6. */
class ReleaseProbe(
    private val reader: SourceReader,
    private val sourceBytes: Long = DEFAULT_SOURCE_BYTES,
    private val projectedBytes: Long = LimitSetting.MAX_PROJECTED_BYTES.ceiling,
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    private val presentation: PagesPresentation? = null,
    private val approvedSources: (String) -> List<String> = { emptyList() },
    private val staticColumns: (String) -> List<ColumnFact>? = { null },
    private val beforeSlice: (String, Long) -> String? = { _, _ -> null },
    private val requiredInputsSatisfied: (String, Map<String, PagesValue?>) -> Boolean = { _, _ -> true },
) {
    fun check(
        workspaceId: String,
        compiled: CompileResult.Compiled,
        inputs: Map<String, String>? = null,
    ): ProbeRefusal? = checkWithDeadline(workspaceId, compiled, inputs, deadlineNanos = null, externalCancellation = ReadCancellation.NEVER)

    @Suppress("ReturnCount")
    fun checkWithDeadline(
        workspaceId: String,
        compiled: CompileResult.Compiled,
        inputs: Map<String, String>? = null,
        deadlineNanos: Long? = null,
        externalCancellation: ReadCancellation = ReadCancellation.NEVER,
    ): ProbeRefusal? {
        val page = compiled.design.page
        val pipelines =
            page
                ?.bindings
                ?.values
                .orEmpty()
                .filterIsInstance<BindingModel.Pipeline>()
                .filter { it.paging != null }
        val path = page?.route?.placeholder?.takeIf { key -> pipelines.any { key in it.inputs.values } }
        if (page == null || pipelines.isEmpty()) {
            return if (inputs == null) null else ProbeRefusal(PagesErrorCodes.PAGE_INVALID_REQUEST, null)
        }
        val valid = if (path == null) inputs == null else accepts(page, path, inputs)
        if (!valid) return ProbeRefusal(PagesErrorCodes.PAGE_INVALID_REQUEST, null)
        val descriptorById =
            PagesSourceDescriptors
                .from(compiled)
                ?.pipelineBindings
                ?.associateBy { it.id }
                .orEmpty()
        val prepared = mutableListOf<Pair<BindingModel.Pipeline, Map<String, PagesValue?>>>()
        for (binding in pipelines) {
            val binds = buildProbeBinds(page, binding, path, inputs)
            if (!checkBindingInputsUpfront(binding, binds)) {
                return ProbeRefusal(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, binding.id)
            }
            prepared += binding to binds
        }
        val effectiveDeadline = deadlineNanos ?: (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs))
        val scope = ProbeScope(workspaceId, compiled.pins, effectiveDeadline, sourceBytes, projectedBytes, externalCancellation)
        for ((binding, binds) in prepared) {
            val refusal =
                BindingProbe(
                    reader = reader,
                    scope = scope,
                    binding = binding,
                    inputs = binds,
                    approvedSources = approvedSources(binding.id),
                    staticColumns = staticColumns(binding.id),
                    presentation = presentation,
                    descriptor = descriptorById[binding.id],
                    beforeSlice = beforeSlice,
                ).check()
            if (refusal != null) return ProbeRefusal(refusal, binding.id)
        }
        return null
    }

    private fun buildProbeBinds(
        page: PageModel,
        binding: BindingModel.Pipeline,
        path: String?,
        inputs: Map<String, String>?,
    ): Map<String, PagesValue?> {
        val binds = binding.inputs.mapValues { (_, key) -> page.parameters.getValue(key).default }.toMutableMap()
        for ((name, key) in binding.inputs) {
            if (key == path) binds[name] = PagesValue.Text(requireNotNull(inputs?.get(key)))
        }
        return binds
    }

    private fun checkBindingInputsUpfront(
        binding: BindingModel.Pipeline,
        binds: Map<String, PagesValue?>,
    ): Boolean {
        val paging = requireNotNull(binding.paging)
        val fullBinds =
            binds +
                mapOf(
                    requireNotNull(paging.offsetInput) to PagesValue.Integral(0L),
                    requireNotNull(paging.limitInput) to PagesValue.Integral(2L),
                )
        if (!PagesSourceDescriptors.satisfiesPipelineParameters(binding.pipelineParameters, fullBinds)) {
            return false
        }
        return requiredInputsSatisfied(binding.id, binds)
    }

    private fun accepts(
        page: PageModel,
        key: String,
        inputs: Map<String, String>?,
    ): Boolean {
        val slug = inputs?.get(key) ?: return false
        val parameter = page.parameters.getValue(key)
        return inputs.size == 1 && parameter.from == ParameterSource.PATH &&
            SLUG.matches(slug) && WireValues.read(parameter.field, slug) is WireValues.Read.Value
    }
}

private class ProbeScope(
    val workspace: String,
    val pins: List<DesignPin>,
    val deadline: Long,
    val sourceBytes: Long,
    var remaining: Long,
    private val externalCancellation: ReadCancellation = ReadCancellation.NEVER,
) {
    val cancelled =
        ReadCancellation {
            externalCancellation.cancelled() || Thread.currentThread().isInterrupted || System.nanoTime() - deadline >= 0
        }
}

/** A scope owns one deadline and a single projected-byte balance across both reads of every binding. */
@Suppress("LongParameterList")
private class BindingProbe(
    private val reader: SourceReader,
    private val scope: ProbeScope,
    private val binding: BindingModel.Pipeline,
    private val inputs: Map<String, PagesValue?>,
    private val approvedSources: List<String> = emptyList(),
    private val staticColumns: List<ColumnFact>? = null,
    private val presentation: PagesPresentation? = null,
    private val descriptor: PipelineBindingDescriptor? = null,
    private val beforeSlice: (String, Long) -> String? = { _, _ -> null },
) {
    private val paging = requireNotNull(binding.paging)
    private val fields = binding.shape.publicFields.associateBy { it.id }
    private val columns = binding.fields.entries.associate { it.value to it.key }
    private val keys = paging.order.map { columns[it] ?: it }
    private var types: List<PagesType>? = null

    fun check(): String? {
        val first = mutableListOf<List<PagesValue>>()
        val second = mutableListOf<List<PagesValue>>()
        read(0, first)?.let { return it }
        read(1, second)?.let { return it }
        val overlaps =
            if (first.size == SLICE) {
                second.isNotEmpty() && sameKey(requireNotNull(types), first.last(), second.first())
            } else {
                second.isEmpty()
            }
        return if (overlaps) null else PagesErrorCodes.PAGE_REQUIREMENT_MISSING
    }

    private fun request(offset: Long): ReadRequest {
        val binds =
            inputs +
                mapOf(
                    requireNotNull(paging.offsetInput) to PagesValue.Integral(offset),
                    requireNotNull(paging.limitInput) to PagesValue.Integral(SLICE.toLong()),
                )
        return ReadRequest(
            workspaceId = scope.workspace,
            purpose = ReadPurpose.PROBE,
            pins =
                listOf(
                    binding.pipelinePin,
                    binding.shapePin,
                ) + scope.pins.filter { it != binding.pipelinePin && it != binding.shapePin },
            approvedSources = approvedSources,
            binds = binds,
            projection = binding.fields,
            order = paging.order,
            offset = offset,
            rowBound = SLICE,
            deadlineNanos = scope.deadline,
            cancellation = scope.cancelled,
            sourceByteBudget = scope.sourceBytes,
            projectedByteBudget = scope.remaining,
        )
    }

    private fun read(
        offset: Long,
        tuples: MutableList<List<PagesValue>>,
    ): String? {
        if (scope.cancelled.cancelled()) return PagesErrorCodes.PAGE_UNAVAILABLE
        beforeSlice(binding.id, offset)?.let { return it }
        return when (val result = reader.read(request(offset))) {
            is ReadOutcome.Rows -> result.rows.use { inspect(result.schema, it, tuples) }
            is ReadOutcome.Permanent -> PagesErrorCodes.PAGE_REQUIREMENT_MISSING
            is ReadOutcome.Temporary -> PagesErrorCodes.PAGE_UNAVAILABLE
            is ReadOutcome.ProjectedBytesExceeded -> PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        }
    }

    private fun inspect(
        schema: List<ColumnFact>,
        rows: ProjectedRows,
        tuples: MutableList<List<PagesValue>>,
    ): String? {
        if (presentation != null && descriptor != null) {
            val checked =
                PagesSourceDescriptors.validateDisplayedDescriptors(
                    binding = descriptor,
                    actualSchema = schema,
                    presentation = presentation,
                    allowUnconfiguredLocalCurrency = true,
                )
            if (checked !is DescriptorValidationResult.Valid) return PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        }
        if (!acceptSchema(schema)) return PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        return consume(rows, tuples)
    }

    private fun acceptSchema(schema: List<ColumnFact>): Boolean {
        val facts = schema.groupBy { it.name }
        val order = paging.order.map { facts[it]?.singleOrNull()?.type }
        if (order.any { it?.comparable != true } || (types != null && types != order)) return false
        if (staticColumns != null) {
            val staticByName = staticColumns.groupBy { it.name }
            val staticMatches =
                paging.order.indices.all { idx ->
                    val staticType = staticByName[paging.order[idx]]?.singleOrNull()?.type
                    staticType == null || staticType == order[idx]
                }
            if (!staticMatches) return false
        }
        types = order.filterNotNull()
        return fields.all { (id, field) -> facts[binding.fields[id]]?.singleOrNull()?.type == field.type }
    }

    private fun consume(
        rows: ProjectedRows,
        tuples: MutableList<List<PagesValue>>,
    ): String? {
        while (true) {
            if (scope.cancelled.cancelled()) return PagesErrorCodes.PAGE_UNAVAILABLE
            val row = rows.next() ?: break
            if (tuples.size >= SLICE || !validRow(row, tuples)) return PagesErrorCodes.PAGE_REQUIREMENT_MISSING
            scope.remaining -= DemoChecker.canonicalBytes(row.filterKeys { it in fields })
            if (scope.remaining < 0) return PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        }
        return if (scope.cancelled.cancelled()) PagesErrorCodes.PAGE_UNAVAILABLE else null
    }

    private fun validRow(
        row: Map<String, PagesValue?>,
        tuples: MutableList<List<PagesValue>>,
    ): Boolean {
        if (row.keys != fields.keys + keys || !validFields(row)) return false
        val tuple = keys.mapNotNull { row[it] }
        val order = requireNotNull(types)
        if (tuple.size != order.size || !tuple.indices.all { validKey(order[it], tuple[it]) }) return false
        val previous = tuples.lastOrNull()
        if (previous != null && !increasing(order, previous, tuple)) return false
        tuples += tuple
        return true
    }

    private fun validFields(row: Map<String, PagesValue?>): Boolean =
        fields.all { (id, field) ->
            val value = row[id]
            val checked = WireValues.read(field, WireValues.wire(value))
            checked is WireValues.Read.Value && checked.value == value
        }

    private companion object {
        const val SLICE = 2

        val NUMERIC = setOf(PagesType.INTEGER, PagesType.BIGINTEGER, PagesType.DECIMAL, PagesType.BIGDECIMAL)

        private fun validKey(
            type: PagesType,
            value: PagesValue,
        ): Boolean {
            val field = PagesField("key", "Key", type, false)
            val raw = WireValues.wire(value) ?: return false
            return WireValues.scalar(field, raw) == value
        }

        private fun sameKey(
            order: List<PagesType>,
            left: List<PagesValue>,
            right: List<PagesValue>,
        ): Boolean = order.indices.all { compare(order[it], left[it], right[it]) == 0 }

        private fun increasing(
            order: List<PagesType>,
            previous: List<PagesValue>,
            next: List<PagesValue>,
        ): Boolean {
            for (index in order.indices) {
                val comparison = compare(order[index], previous[index], next[index])
                if (comparison != 0) return comparison < 0
            }
            return false
        }

        private fun compare(
            type: PagesType,
            left: PagesValue,
            right: PagesValue,
        ): Int {
            if (type in NUMERIC) return requireNotNull(WireValues.number(left)).compareTo(requireNotNull(WireValues.number(right)))
            val a = (left as PagesValue.Text).value
            val b = (right as PagesValue.Text).value
            return when (type) {
                PagesType.TIMESTAMP -> Instant.parse(a).compareTo(Instant.parse(b))
                PagesType.TIME -> LocalTime.parse(a).compareTo(LocalTime.parse(b))
                PagesType.DATE -> LocalDate.parse(a).compareTo(LocalDate.parse(b))
                else -> a.codePoints().toArray().let { java.util.Arrays.compare(it, b.codePoints().toArray()) }
            }
        }
    }
}
