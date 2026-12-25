package co.datapipelines.pages.internal

import co.datapipelines.components.DocumentVariant
import co.datapipelines.components.FilterControl
import co.datapipelines.components.FilterKind
import co.datapipelines.components.FilterOption
import co.datapipelines.components.FilterView
import co.datapipelines.components.InlineText
import co.datapipelines.pages.PagesText
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue

/**
 * The GET filter form of a page with query parameters: one control per query parameter in ID order. A live render
 * shows the request's canonical values, a saved sample its saved inputs, read-only.
 */
internal class Filters(
    private val page: PageModel,
    private val inputs: ViewInputs,
) {
    fun view(): FilterView? {
        val query =
            page.parameters.values
                .filter { it.from == ParameterSource.QUERY }
                .sortedBy { it.id }
        if (query.isEmpty()) return null
        val sample = inputs.variant == DocumentVariant.SAMPLE
        val action = inputs.navigation.path.takeIf { inputs.variant == DocumentVariant.CUSTOMER }
        return FilterView(action, query.map { control(it, sample) })
    }

    private fun control(
        parameter: ParameterModel,
        sample: Boolean,
    ): FilterControl {
        val value =
            if (sample) {
                text(page.demo?.inputs?.get(parameter.id))
            } else {
                inputs.navigation.query[parameter.id] ?: text(parameter.default)
            }
        val field = parameter.field
        val options = options(parameter)
        val kind =
            when {
                options.isNotEmpty() -> FilterKind.SELECT
                field.type == PagesType.DATE -> FilterKind.DATE
                field.type == PagesType.TIME -> FilterKind.TIME
                field.type == PagesType.TIMESTAMP -> FilterKind.INSTANT
                field.type.numeric -> FilterKind.NUMBER
                else -> FilterKind.TEXT
            }
        return FilterControl(parameter.id, InlineText(field.label), kind, value, options)
    }

    private fun options(parameter: ParameterModel): List<FilterOption> {
        val field = parameter.field
        val values =
            when {
                field.type == PagesType.BOOLEAN -> {
                    listOf("true" to PagesText.english(PagesTextKey.INPUT_TRUE), "false" to PagesText.english(PagesTextKey.INPUT_FALSE))
                }

                field.choices != null -> {
                    field.choices.map { it to it }
                }

                else -> {
                    return emptyList()
                }
            }
        val any = if (field.nullable) listOf("" to PagesText.english(PagesTextKey.INPUT_ANY)) else emptyList()
        return (any + values).map { (value, label) -> FilterOption(value, InlineText(label)) }
    }

    private fun text(value: PagesValue?): String =
        when (value) {
            null -> ""
            is PagesValue.Bool -> value.value.toString()
            is PagesValue.Integral -> value.value.toString()
            is PagesValue.Approximate -> value.value.toBigDecimal().toPlainString()
            is PagesValue.Exact -> value.value.toPlainString()
            is PagesValue.Text -> value.value
        }
}
