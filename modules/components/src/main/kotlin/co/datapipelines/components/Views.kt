package co.datapipelines.components

import co.datapipelines.locale.CanonicalValue
import co.datapipelines.locale.DisplayField

/**
 * Which document a render produces. [CUSTOMER] and [PREVIEW] are full live documents with external CSS, the htmx
 * configuration and the runtime script; [SAMPLE] is the isolated saved-sample document: inline sheet, data-URL logo,
 * no script, no active link, no form and no htmx attribute (behavior record §8).
 */
enum class DocumentVariant {
    CUSTOMER,
    PREVIEW,
    SAMPLE,
}

/** How a document gets its theme sheet: the unmodified packaged text inline, or a URL to its immutable bytes. */
sealed interface StyleRef {
    data class Inline(
        val css: String,
    ) : StyleRef

    data class Linked(
        val url: String,
    ) : StyleRef
}

/** The logo element. [src] is a verified asset URL or a `data:image/png;base64,` URL; [alt] is plain text. */
data class LogoRef(
    val src: String,
    val alt: String,
    val width: Int,
    val height: Int,
)

/** Every piece of fixed interface text a document prints, already resolved in the deployment language. */
data class DocumentTexts(
    val navigation: String,
    val pager: String,
    val previous: String,
    val next: String,
    val empty: String,
    val unavailable: String,
    val filters: String,
    val submit: String,
    val utc: String,
    val aside: String,
)

/** One text a visitor reads, authored or projected; printed escaped once inside a renderer-owned `bdi`. */
@JvmInline
value class InlineText(
    val value: String,
)

/** A link a component prints. [href] null is an inert entry (the saved sample). */
data class LinkView(
    val label: InlineText,
    val href: String?,
)

/** A component's pager. A null direction is absent; a direction with a null [PagerLink.href] is inert text. */
data class PagerView(
    val heading: String,
    val previous: PagerLink?,
    val next: PagerLink?,
)

/** One pager control: the full-page [href] and the fragment URL htmx swaps, both null when inert. */
data class PagerLink(
    val href: String?,
    val fragment: String?,
)

/** One displayed value: its typed field, its canonical value and, for a row-coded amount, the row's currency code. */
data class CellView(
    val field: DisplayField,
    val value: CanonicalValue?,
    val rowCurrency: String? = null,
)

/** One instance of a catalog component, as the server prepared it. [instanceId] is the design's own instance ID. */
sealed interface ComponentView {
    val instanceId: String
    val template: ComponentTemplate

    data class Heading(
        override val instanceId: String,
        val text: InlineText,
    ) : ComponentView {
        override val template: ComponentTemplate get() = ComponentTemplate.HEADING
    }

    data class Text(
        override val instanceId: String,
        val text: InlineText,
    ) : ComponentView {
        override val template: ComponentTemplate get() = ComponentTemplate.TEXT
    }

    data class Passive(
        override val instanceId: String,
        val html: ValidatedPassiveHtml,
    ) : ComponentView {
        override val template: ComponentTemplate get() = ComponentTemplate.PASSIVE_HTML
    }

    data class Navigation(
        override val instanceId: String,
        val links: List<LinkView>,
    ) : ComponentView {
        override val template: ComponentTemplate get() = ComponentTemplate.NAVIGATION
    }

    /** A list of rows. [items] holds each row's text cell and its detail link; [unavailable] prints the block. */
    data class Items(
        override val instanceId: String,
        val items: List<Pair<CellView, String?>>,
        val pager: PagerView?,
        val unavailable: Boolean = false,
    ) : ComponentView {
        override val template: ComponentTemplate get() = ComponentTemplate.LIST
    }

    data class Table(
        override val instanceId: String,
        val caption: InlineText,
        val headers: List<InlineText>,
        val rows: List<List<CellView>>,
        val pager: PagerView?,
        val unavailable: Boolean = false,
    ) : ComponentView {
        override val template: ComponentTemplate get() = ComponentTemplate.TABLE
    }
}

/** One GET filter control. [kind] picks the control; [value] is the canonical text shown or submitted. */
data class FilterControl(
    val name: String,
    val label: InlineText,
    val kind: FilterKind,
    val value: String,
    val options: List<FilterOption> = emptyList(),
)

/** The control a filter parameter renders as (behavior record §4 controls). */
enum class FilterKind(
    internal val wire: String,
) {
    TEXT("text"),
    NUMBER("number"),
    DATE("date"),
    TIME("time"),
    INSTANT("instant"),
    SELECT("select"),
}

/** One option of a select control; an empty [value] is null. */
data class FilterOption(
    val value: String,
    val label: InlineText,
)

/** The generated GET form. [action] null renders the values read-only (the saved sample). */
data class FilterView(
    val action: String?,
    val controls: List<FilterControl>,
)

/**
 * A full Pages document. The `lang` and `dir` of its root element come from the presentation it is rendered with,
 * never from this view or the request.
 */
data class DocumentView(
    val variant: DocumentVariant,
    val layout: LayoutTemplate,
    val title: InlineText,
    val description: String,
    val indexable: Boolean,
    val canonicalUrl: String?,
    val style: StyleRef,
    val logo: LogoRef,
    val runtimeUrl: String?,
    val sampleLabel: String?,
    val filters: FilterView?,
    val slots: Map<String, List<ComponentView>>,
    val texts: DocumentTexts,
)

/** A standalone status document: success without samples, or a bounded refusal. */
data class StatusView(
    val title: String,
    val message: String,
    val code: String? = null,
    val setting: String? = null,
)
