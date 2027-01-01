package co.datapipelines.pages.internal

import co.datapipelines.components.CellView
import co.datapipelines.components.ComponentView
import co.datapipelines.components.DocumentTexts
import co.datapipelines.components.DocumentVariant
import co.datapipelines.components.DocumentView
import co.datapipelines.components.InlineText
import co.datapipelines.components.LinkView
import co.datapipelines.components.LogoRef
import co.datapipelines.components.PagerLink
import co.datapipelines.components.PagerView
import co.datapipelines.components.StyleRef
import co.datapipelines.components.VerifiedPng
import co.datapipelines.pages.BindingValues
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.PagesDisplay
import co.datapipelines.pages.PagesText
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesValue
import co.datapipelines.styles.PagesStylesheets

/** Raised when supplied values do not match the plan at [path]. */
internal class ValueMismatchSignal(
    val path: String,
    message: String,
) : RuntimeException(message)

/** What the document needs besides the page: variant, values, navigation and selected assets. */
internal data class ViewInputs(
    val variant: DocumentVariant,
    val values: Map<String, BindingValues>,
    val navigation: PageNavigation,
    val logo: VerifiedPng,
    val logoAlt: String,
    val runtimeUrl: String?,
    val fingerprint: String?,
    val sampleLabel: String? = null,
)

/** Builds the typed component views of one page render. Templates format and escape; this only selects. */
internal class ViewBuilder(
    private val page: PageModel,
    private val inputs: ViewInputs,
) {
    private val sample = inputs.variant == DocumentVariant.SAMPLE

    fun document(target: String? = null): DocumentView {
        val sheet = PagesStylesheets.theme(page.theme)
        val base = inputs.navigation.assetBase
        val preview = inputs.variant == DocumentVariant.PREVIEW
        val css = if (preview) "$base/assets" else "$base/css"
        val logos = if (preview) "$base/assets" else "$base/logo"
        val style = if (sample) StyleRef.Inline(sheet.text) else StyleRef.Linked("$css/${sheet.sha256Hex}.css")
        val logoSrc = if (sample) inputs.logo.dataUrl else "$logos/${inputs.logo.sha256Hex}.png"
        return DocumentView(
            variant = inputs.variant,
            layout = page.layout,
            title = InlineText(page.title),
            description = page.description,
            indexable = page.index && inputs.navigation.query.isEmpty() && inputs.navigation.positions.isEmpty(),
            canonicalUrl = inputs.navigation.canonicalUrl.takeUnless { preview },
            style = style,
            logo = LogoRef(logoSrc, inputs.logoAlt, inputs.logo.width, inputs.logo.height),
            runtimeUrl = inputs.runtimeUrl.takeIf { !sample },
            sampleLabel = inputs.sampleLabel,
            filters = Filters(page, inputs).view(),
            slots =
                page.layout.slots.associateWith { slot ->
                    page.slots[slot]
                        .orEmpty()
                        .filter { target == null || it.id == target }
                        .map(::component)
                },
            texts = texts(),
        )
    }

    private fun component(instance: InstanceModel): ComponentView =
        when (val props = instance.props) {
            is PropsModel.Heading -> {
                ComponentView.Heading(instance.id, InlineText(props.text))
            }

            is PropsModel.Text -> {
                ComponentView.Text(instance.id, InlineText(props.text))
            }

            is PropsModel.Passive -> {
                ComponentView.Passive(instance.id, props.html)
            }

            is PropsModel.Navigation -> {
                ComponentView.Navigation(instance.id, props.links.map { (label, path) -> LinkView(InlineText(label), path) })
            }

            is PropsModel.Items -> {
                items(instance, props)
            }

            is PropsModel.Table -> {
                table(instance, props)
            }
        }

    private fun items(
        instance: InstanceModel,
        props: PropsModel.Items,
    ): ComponentView {
        val binding = page.bindings.getValue(requireNotNull(instance.binding) { "A list has a binding" })
        val rows = rows(binding)
        val field = binding.shape.publicFields.first { it.id == props.textField }
        val items =
            rows?.rows.orEmpty().mapIndexed { i, row ->
                val slug = props.slugField?.let { linkSlug(row[it], "/values/${binding.id}/$i/$it") }
                CellView(field.toDisplayField(), row[field.id]?.toCanonical()) to props.detail?.takeIf { slug != null }?.path(slug)
            }
        return ComponentView.Items(instance.id, items, pager(instance, binding, rows), unavailable = rows == null)
    }

    private fun table(
        instance: InstanceModel,
        props: PropsModel.Table,
    ): ComponentView {
        val binding = page.bindings.getValue(requireNotNull(instance.binding) { "A table has a binding" })
        val rows = rows(binding)
        val fields = props.columns.map { (id, _) -> binding.shape.publicFields.first { it.id == id } }
        val cells =
            rows?.rows.orEmpty().map { row ->
                fields.map { field ->
                    val currency = (field.display as? PagesDisplay.RowMoney)?.let { (row[it.field] as? PagesValue.Text)?.value }
                    CellView(field.toDisplayField(), row[field.id]?.toCanonical(), currency)
                }
            }
        val headers = props.columns.map { InlineText(it.second) }
        return ComponentView.Table(instance.id, InlineText(props.caption), headers, cells, pager(instance, binding, rows), rows == null)
    }

    /** The binding's rows after checking their keys against the plan; null for an unavailable optional binding. */
    private fun rows(binding: BindingModel): BindingValues.Rows? {
        val path = "/values/${binding.id}"
        val values = inputs.values[binding.id] ?: mismatch(path, "No values for binding '${binding.id}'")
        val rows = values as? BindingValues.Rows ?: return null
        if (!binding.many && rows.rows.size > 1) mismatch(path, "A one-row binding has one row")
        val expected = binding.shape.publicIds.toSet()
        rows.rows.forEachIndexed { i, row ->
            if (row.keys.filterNot { it == ListProps.RECORD_SLUG }.toSet() != expected) {
                mismatch("$path/$i", "A row holds exactly the public fields")
            }
        }
        return rows
    }

    /** A row's link slug: absent for no link; a value outside the route-slug grammar never reaches a link. */
    private fun linkSlug(
        value: PagesValue?,
        path: String,
    ): String? {
        val slug = (value as? PagesValue.Text)?.value ?: return null
        if (!SLUG.matches(slug)) mismatch(path, "A link slug is one route slug")
        return slug
    }

    private fun mismatch(
        path: String,
        message: String,
    ): Nothing = throw ValueMismatchSignal(path, message)

    private fun pager(
        instance: InstanceModel,
        binding: BindingModel,
        rows: BindingValues.Rows?,
    ): PagerView? {
        binding.paging ?: return null
        val position = inputs.navigation.positions[binding.id] ?: 1
        val heading = PagesText.english(PagesTextKey.POSITION, mapOf("page" to position.toString()))
        if (sample) return PagerView(heading, previous = null, next = null)
        val links = Links(page, inputs, instance)
        val previous = if (position > 1) links.at(binding.id, position - 1) else null
        val next = if (rows?.hasNext == true && position < MAX_POSITION) links.at(binding.id, position + 1) else null
        return PagerView(heading, previous, next)
    }

    private fun texts(): DocumentTexts =
        DocumentTexts(
            navigation = PagesText.english(PagesTextKey.NAVIGATION_LABEL),
            pager = PagesText.english(PagesTextKey.PAGER_LABEL),
            previous = PagesText.english(PagesTextKey.PREVIOUS),
            next = PagesText.english(PagesTextKey.NEXT),
            empty = PagesText.english(PagesTextKey.EMPTY),
            unavailable = PagesText.english(PagesTextKey.UNAVAILABLE),
            filters = PagesText.english(PagesTextKey.FILTERS_LABEL),
            submit = PagesText.english(PagesTextKey.FILTERS_SUBMIT),
            utc = PagesText.english(PagesTextKey.INPUT_UTC),
            aside = PagesText.english(PagesTextKey.ASIDE_LABEL),
        )

    companion object {
        /** The highest page position a pager links to. */
        const val MAX_POSITION: Int = 1_000
    }
}

/** The full and fragment URLs of a pager position, carrying the canonical filters and the other positions. */
internal class Links(
    private val page: PageModel,
    private val inputs: ViewInputs,
    private val instance: InstanceModel,
) {
    fun at(
        bindingId: String,
        position: Int,
    ): PagerLink {
        val navigation = inputs.navigation
        val positions = navigation.positions + (bindingId to position)
        val query =
            navigation.query.entries.map { it.key to it.value } +
                page.bindings.keys.mapNotNull { id -> positions[id]?.takeIf { it > 1 }?.let { "p_$id" to it.toString() } }
        val encoded = suffix(query)
        val fingerprint = inputs.fingerprint
        val fragment =
            fingerprint?.let {
                val detail =
                    page.route.placeholder?.let { key ->
                        key to requireNotNull(navigation.detail) { "A detail fragment URL requires a route slug" }
                    }
                val search = if (detail == null) encoded else suffix(listOf(detail) + query)
                val base = "${navigation.assetBase}/fragment"
                val root = if (inputs.variant == DocumentVariant.PREVIEW) base else "$base/${navigation.pageId}/${navigation.version}"
                "$root/${instance.id}/$it$search"
            }
        return PagerLink(navigation.path + encoded, fragment)
    }

    private fun suffix(query: List<Pair<String, String>>): String =
        if (query.isEmpty()) "" else "?" + query.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

    private fun encode(text: String): String =
        java.net.URLEncoder
            .encode(text, Charsets.UTF_8)
            .replace("+", "%20")
}
