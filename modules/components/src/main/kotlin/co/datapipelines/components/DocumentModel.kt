package co.datapipelines.components

import co.datapipelines.locale.SitePresentation

/**
 * Turns the typed views into the plain maps the templates read. Every value is a string, a boolean, a list or a map:
 * the template engine wraps nothing else, so no template can reach a method. Values are formatted here, by the
 * deployment presentation, before any template runs.
 */
internal class DocumentModel(
    val view: DocumentView,
    private val presentation: SitePresentation,
    /** The instance a fragment render emits, or null for a full document. */
    private val fragment: String?,
) {
    private val live = view.variant != DocumentVariant.SAMPLE
    private val destinations = view.variant == DocumentVariant.CUSTOMER

    fun root(): Map<String, Any?> =
        mapOf(
            "doc" to
                mapOf(
                    "lang" to presentation.settings.locale.toLanguageTag(),
                    "dir" to presentation.direction,
                    "title" to view.title.value,
                    "description" to view.description,
                    "robots" to if (view.indexable && view.variant == DocumentVariant.CUSTOMER) "index,follow" else "noindex,nofollow",
                    "canonical" to view.canonicalUrl.takeIf { view.variant == DocumentVariant.CUSTOMER },
                    "inlineStyle" to (view.style as? StyleRef.Inline)?.css,
                    "stylesheet" to (view.style as? StyleRef.Linked)?.url,
                    "htmxConfig" to HTMX_CONFIG.takeIf { live && view.runtimeUrl != null },
                    "runtime" to view.runtimeUrl.takeIf { live },
                    "logo" to
                        mapOf(
                            "src" to view.logo.src,
                            "alt" to view.logo.alt,
                            "w" to "${view.logo.width}",
                            "h" to "${view.logo.height}",
                        ),
                    "sampleLabel" to view.sampleLabel,
                    "asideLabel" to view.texts.aside,
                ),
        )

    fun filters(): Map<String, Any?>? {
        val filters = view.filters ?: return null
        return mapOf(
            "f" to
                mapOf(
                    "action" to filters.action.takeIf { destinations },
                    "label" to view.texts.filters,
                    "submit" to view.texts.submit,
                    "utc" to view.texts.utc,
                    "controls" to filters.controls.map(::control),
                ),
        )
    }

    private fun control(control: FilterControl): Map<String, Any?> =
        mapOf(
            "name" to control.name,
            "id" to "dp-f-${control.name}",
            "label" to control.label.value,
            "kind" to control.kind.wire,
            "value" to control.value,
            "options" to
                control.options.map {
                    mapOf("value" to it.value, "label" to it.label.value, "selected" to (it.value == control.value))
                },
            "shown" to (
                control.options
                    .firstOrNull { it.value == control.value }
                    ?.label
                    ?.value ?: control.value
            ),
        )

    fun component(component: ComponentView): Map<String, Any?> {
        val base = mapOf("id" to "dp-c-${component.instanceId}", "live" to live)
        val specific =
            when (component) {
                is ComponentView.Heading -> mapOf("text" to component.text.value)
                is ComponentView.Text -> mapOf("text" to component.text.value)
                is ComponentView.Passive -> mapOf("html" to if (destinations) component.html.live else component.html.inert)
                is ComponentView.Navigation -> mapOf("links" to component.links.map(::link))
                is ComponentView.Items -> items(component)
                is ComponentView.Table -> table(component)
            }
        return mapOf("c" to base + specific, "t" to texts())
    }

    private fun link(link: LinkView): Map<String, Any?> = mapOf("label" to link.label.value, "href" to link.href.takeIf { destinations })

    private fun items(component: ComponentView.Items): Map<String, Any?> =
        mapOf(
            "items" to
                component.items.map { (cell, href) ->
                    mapOf("text" to format(cell)["text"], "href" to href.takeIf { destinations })
                },
            "unavailable" to component.unavailable,
            "pager" to component.pager?.let { pager(component.instanceId, it) },
        )

    private fun table(component: ComponentView.Table): Map<String, Any?> =
        mapOf(
            "caption" to component.caption.value,
            "headers" to component.headers.map { it.value },
            "rows" to component.rows.map { row -> row.map(::format) },
            "unavailable" to component.unavailable,
            "pager" to component.pager?.let { pager(component.instanceId, it) },
        )

    private fun pager(
        instanceId: String,
        pager: PagerView,
    ): Map<String, Any?> =
        mapOf(
            "heading" to pager.heading,
            "autofocus" to (fragment == instanceId),
            "previous" to pager.previous?.let(::pagerLink),
            "next" to pager.next?.let(::pagerLink),
        )

    private fun pagerLink(link: PagerLink): Map<String, Any?> =
        mapOf("href" to link.href.takeIf { live }, "fragment" to link.fragment.takeIf { live && link.href != null })

    private fun format(cell: CellView): Map<String, Any?> {
        val shown = presentation.format(cell.field, cell.value, cell.rowCurrency)
        val isolate = cell.field.type == co.datapipelines.typesystem.LogicalType.STRING
        return mapOf("text" to shown.text, "datetime" to shown.datetime, "isolate" to isolate)
    }

    private fun texts(): Map<String, Any?> =
        mapOf(
            "navigation" to view.texts.navigation,
            "pager" to view.texts.pager,
            "previous" to view.texts.previous,
            "next" to view.texts.next,
            "empty" to view.texts.empty,
            "unavailable" to view.texts.unavailable,
        )

    companion object {
        /** The htmx configuration of implementation record §4, emitted before the runtime script. */
        const val HTMX_CONFIG: String =
            "{\"includeIndicatorStyles\":false,\"allowEval\":false,\"allowScriptTags\":false,\"historyEnabled\":false," +
                "\"historyCacheSize\":0,\"attributesToSettle\":[\"class\",\"width\",\"height\"]}"
    }
}
