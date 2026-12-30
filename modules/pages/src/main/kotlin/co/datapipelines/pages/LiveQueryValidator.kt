package co.datapipelines.pages

import co.datapipelines.pages.internal.ParameterModel
import co.datapipelines.pages.internal.ParameterSource
import co.datapipelines.pages.internal.WireValues
import java.math.BigDecimal

/** Outcome of validating live GET / fragment / preview-mint query inputs against a compiled page (B 93, 131–135, 539). */
sealed interface LiveQueryValidationResult {
    /**
     * All declared query parameters resolved to canonical typed [PagesValue] binds (including defaults and
     * nullable nulls), and every supplied `p_<bindingId>` paging control parsed to `1..1000`.
     */
    data class Valid(
        val parameters: Map<String, PagesValue?>,
        val pages: Map<String, Int>,
    ) : LiveQueryValidationResult

    /** One invalid, repeated, missing-required, or undeclared query input. Maps to 400 `page.invalid_request` at LANDING_PAGES. */
    data class Invalid(
        val field: String,
        val code: String,
        val reason: String,
    ) : LiveQueryValidationResult
}

/**
 * Production live query input validator (#1352, P6 A3, B 93, 131–135, 539).
 *
 * Parses canonical GET query parameters and `p_<bindingId>` paging controls once using the exact Locale
 * canonical grammar before any [SourceReader.read] call. P7 maps [LiveQueryValidationResult.Invalid] to
 * HTTP 400 `page.invalid_request` on full, fragment, and preview-mint requests.
 */
object LiveQueryValidator {
    private const val MIN_PAGE = 1
    private const val MAX_PAGE = 1000
    private val PAGE_NUMBER_GRAMMAR = Regex("[1-9][0-9]*")
    private val INTEGER_GRAMMAR = Regex("-?(0|[1-9][0-9]*)")
    private val DECIMAL_GRAMMAR = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")

    /** Validates multi-value HTTP query parameters [rawQuery] against [compiled]. */
    @Suppress("ReturnCount")
    fun validate(
        compiled: CompileResult.Compiled,
        rawQuery: Map<String, List<String>>,
    ): LiveQueryValidationResult {
        val page =
            compiled.design.page
                ?: return LiveQueryValidationResult.Invalid("page", PagesErrorCodes.PAGE_INVALID_REQUEST, "Not a page design")
        val queryParams =
            page.parameters.values
                .filter { it.from == ParameterSource.QUERY }
                .associateBy { it.id }
        val pageableBindings =
            page.bindings.values
                .filter { it.paging != null }
                .associate { "p_${it.id}" to it.id }

        val pages = linkedMapOf<String, Int>()
        validateRawKeys(rawQuery, queryParams, pageableBindings, pages)?.let { return it }

        val resolved = linkedMapOf<String, PagesValue?>()
        resolveParameters(rawQuery, queryParams, resolved)?.let { return it }
        return LiveQueryValidationResult.Valid(resolved, pages)
    }

    private fun validateRawKeys(
        rawQuery: Map<String, List<String>>,
        queryParams: Map<String, ParameterModel>,
        pageableBindings: Map<String, String>,
        pages: MutableMap<String, Int>,
    ): LiveQueryValidationResult.Invalid? {
        for ((key, values) in rawQuery) {
            if (values.size > 1) return invalid(key, "Repeated query parameter is not permitted")
            val bindingId = pageableBindings[key]
            if (bindingId != null) {
                val parsed = parsePageNumber(values.singleOrNull()) ?: return invalid(key, "Page number must be an integer in 1..1000")
                pages[bindingId] = parsed
            } else if (key !in queryParams) {
                return invalid(key, "Undeclared query parameter")
            }
        }
        return null
    }

    private fun resolveParameters(
        rawQuery: Map<String, List<String>>,
        queryParams: Map<String, ParameterModel>,
        resolved: MutableMap<String, PagesValue?>,
    ): LiveQueryValidationResult.Invalid? {
        for (id in queryParams.keys.sorted()) {
            val param = queryParams.getValue(id)
            val supplied = rawQuery[id]
            if (supplied.isNullOrEmpty()) {
                when {
                    param.default != null -> resolved[id] = param.default
                    param.field.nullable -> resolved[id] = null
                    else -> return invalid(id, "Required query parameter is missing")
                }
            } else {
                when (val parsed = parseControlValue(param, supplied.single())) {
                    is ControlParse.Ok -> resolved[id] = parsed.value
                    is ControlParse.Err -> return invalid(id, parsed.reason)
                }
            }
        }
        return null
    }

    /** Convenience overload for single-value query maps. */
    fun validateSingle(
        compiled: CompileResult.Compiled,
        rawQuery: Map<String, String>,
    ): LiveQueryValidationResult = validate(compiled, rawQuery.mapValues { listOf(it.value) })

    private fun parsePageNumber(raw: String?): Int? {
        if (raw == null || !PAGE_NUMBER_GRAMMAR.matches(raw)) return null
        val number = raw.toIntOrNull() ?: return null
        return number.takeIf { it in MIN_PAGE..MAX_PAGE }
    }

    private sealed interface ControlParse {
        data class Ok(
            val value: PagesValue?,
        ) : ControlParse

        data class Err(
            val reason: String,
        ) : ControlParse
    }

    @Suppress("ReturnCount")
    private fun parseControlValue(
        param: ParameterModel,
        raw: String,
    ): ControlParse {
        val field = param.field
        // B 135: Free STRING retains its text, including empty string.
        // Nullable choice control: empty option means null. Other nullable scalars: empty control maps to null.
        if (raw.isEmpty()) {
            if (field.type == PagesType.STRING && field.choices == null) return checkWire(field, raw)
            return if (field.nullable) ControlParse.Ok(null) else ControlParse.Err("Must not be empty")
        }
        return when (val wire = parseNonEmptyWire(field.type, raw)) {
            is WireParse.Ok -> checkWire(field, wire.value)
            is WireParse.Err -> ControlParse.Err(wire.reason)
        }
    }

    private sealed interface WireParse {
        data class Ok(
            val value: Any,
        ) : WireParse

        data class Err(
            val reason: String,
        ) : WireParse
    }

    private fun parseNonEmptyWire(
        type: PagesType,
        raw: String,
    ): WireParse =
        when (type) {
            PagesType.BOOLEAN -> parseBooleanWire(raw)
            PagesType.INTEGER -> parseIntegerWire(raw)
            PagesType.BIGINTEGER -> parseMatchedWire(INTEGER_GRAMMAR, raw, "Must be a canonical big integer")
            PagesType.DECIMAL -> parseDecimalWire(raw)
            PagesType.BIGDECIMAL -> parseMatchedWire(DECIMAL_GRAMMAR, raw, "Must be a canonical big decimal")
            PagesType.STRING, PagesType.DATE, PagesType.TIME, PagesType.TIMESTAMP -> WireParse.Ok(raw)
        }

    private fun parseBooleanWire(raw: String): WireParse =
        when (raw) {
            "true" -> WireParse.Ok(true)
            "false" -> WireParse.Ok(false)
            else -> WireParse.Err("Must be true or false")
        }

    private fun parseIntegerWire(raw: String): WireParse =
        if (!INTEGER_GRAMMAR.matches(raw)) {
            WireParse.Err("Must be a canonical integer")
        } else {
            raw.toLongOrNull()?.let { WireParse.Ok(it) } ?: WireParse.Err("Integer out of range")
        }

    private fun parseDecimalWire(raw: String): WireParse =
        if (!DECIMAL_GRAMMAR.matches(raw)) {
            WireParse.Err("Must be a canonical decimal")
        } else {
            try {
                WireParse.Ok(BigDecimal(raw))
            } catch (_: NumberFormatException) {
                WireParse.Err("Invalid decimal")
            }
        }

    private fun parseMatchedWire(
        pattern: Regex,
        raw: String,
        message: String,
    ): WireParse = if (pattern.matches(raw)) WireParse.Ok(raw) else WireParse.Err(message)

    private fun checkWire(
        field: PagesField,
        wireObject: Any,
    ): ControlParse =
        when (val read = WireValues.read(field, wireObject)) {
            is WireValues.Read.Value -> ControlParse.Ok(read.value)
            is WireValues.Read.Refused -> ControlParse.Err(read.reason)
        }

    private fun invalid(
        field: String,
        reason: String,
    ) = LiveQueryValidationResult.Invalid(field, PagesErrorCodes.PAGE_INVALID_REQUEST, reason)
}
