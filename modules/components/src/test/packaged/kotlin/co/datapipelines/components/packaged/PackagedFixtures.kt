package co.datapipelines.components.packaged

import co.datapipelines.components.BundledLogo
import co.datapipelines.components.CellView
import co.datapipelines.components.ComponentView
import co.datapipelines.components.DocumentTexts
import co.datapipelines.components.DocumentVariant
import co.datapipelines.components.DocumentView
import co.datapipelines.components.FilterControl
import co.datapipelines.components.FilterKind
import co.datapipelines.components.FilterView
import co.datapipelines.components.InlineText
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.components.LinkView
import co.datapipelines.components.LogoRef
import co.datapipelines.components.PagerLink
import co.datapipelines.components.PagerView
import co.datapipelines.components.PassiveHtml
import co.datapipelines.components.PassiveHtmlResult
import co.datapipelines.components.StyleRef
import co.datapipelines.locale.CanonicalValue
import co.datapipelines.locale.DisplayField
import co.datapipelines.locale.PresentationSettings
import co.datapipelines.locale.SitePresentation
import co.datapipelines.locale.SitePresentations
import co.datapipelines.typesystem.LogicalType
import java.time.ZoneId
import java.util.Locale

/** Views and presentations for the JAR-only suite; every untrusted position can carry the same input. */
object PackagedFixtures {
    /** Mixed Arabic and Latin text with literal markup and a directional override. */
    const val HOSTILE: String = "<b onclick=\"x()\">قائمة</b> \u202Eabc ${'$'}{doc.title} <#if x>"

    val ENGLISH: SitePresentation = presentation("en-US", "UTC")
    val ARABIC: SitePresentation = presentation("ar-AE", "Asia/Dubai")

    fun presentation(
        tag: String,
        zone: String,
    ): SitePresentation = SitePresentations.create(PresentationSettings(Locale.forLanguageTag(tag), ZoneId.of(zone), null))

    val TEXT_FIELD = DisplayField(LogicalType.STRING, nullable = false)
    val COUNT_FIELD = DisplayField(LogicalType.INTEGER, nullable = false)

    val texts =
        DocumentTexts(
            navigation = "Site navigation",
            pager = "Pages of results",
            previous = "Previous",
            next = "Next",
            empty = "Nothing to show yet.",
            unavailable = "Unavailable",
            filters = "Filters",
            submit = "Apply filters",
            utc = "Time in UTC",
            aside = "Related content",
        )

    fun passive(html: String) = (PassiveHtml.validate(html) as PassiveHtmlResult.Valid).html

    /** One of each catalog component; [untrusted] goes in every position that prints untrusted inline text. */
    fun components(
        untrusted: String,
        pager: PagerView? = PagerView("Page 2", PagerLink("/d?p_rows=1", "/_pages/fragment/d/1/rows/fp"), PagerLink("/d?p_rows=3", null)),
    ): List<ComponentView> =
        listOf(
            ComponentView.Heading("head", InlineText(untrusted)),
            ComponentView.Text("para", InlineText(untrusted)),
            ComponentView.Passive("block", passive("<p>Read <a href=\"/faq\" title=\"FAQ\">the FAQ</a> <em>now</em></p>")),
            ComponentView.Navigation("nav", listOf(LinkView(InlineText(untrusted), "/about"))),
            ComponentView.Items("items", listOf(CellView(TEXT_FIELD, CanonicalValue.Text(untrusted)) to "/d/one"), pager = null),
            ComponentView.Table(
                "rows",
                InlineText(untrusted),
                listOf(InlineText(untrusted), InlineText("Count")),
                listOf(
                    listOf(CellView(TEXT_FIELD, CanonicalValue.Text(untrusted)), CellView(COUNT_FIELD, CanonicalValue.Integral(1234567))),
                ),
                pager,
            ),
        )

    fun view(
        variant: DocumentVariant,
        layout: LayoutTemplate = LayoutTemplate.SINGLE_COLUMN,
        untrusted: String = "Plain text",
        components: List<ComponentView> = components(untrusted),
    ): DocumentView {
        val sample = variant == DocumentVariant.SAMPLE
        val logo = BundledLogo.png
        val slots =
            if (layout == LayoutTemplate.SINGLE_COLUMN) {
                mapOf("main" to components)
            } else {
                mapOf("main" to components.take(3), "aside" to components.drop(3))
            }
        return DocumentView(
            variant = variant,
            layout = layout,
            title = InlineText("Directory"),
            description = "A synthetic page",
            indexable = true,
            canonicalUrl = "https://example.test/d",
            style = if (sample) StyleRef.Inline(":root{--dp-bg:#fff}") else StyleRef.Linked("/_pages/css/${"0".repeat(64)}.css"),
            logo = LogoRef(if (sample) logo.dataUrl else "/_pages/logo/${logo.sha256Hex}.png", "Logo", logo.width, logo.height),
            runtimeUrl = "/_pages/runtime/${"1".repeat(64)}.js",
            sampleLabel = if (sample) "Version 1 · Sample data" else null,
            filters = FilterView("/d", listOf(FilterControl("job", InlineText("Job"), FilterKind.TEXT, "eng"))),
            slots = slots,
            texts = texts,
        )
    }
}
