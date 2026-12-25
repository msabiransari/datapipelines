package co.datapipelines.pages.internal

import co.datapipelines.components.BundledLogo
import co.datapipelines.components.DocumentVariant
import co.datapipelines.components.PageDocumentRenderer
import co.datapipelines.components.PngImages
import co.datapipelines.components.PngResult
import co.datapipelines.components.RenderOutcome
import co.datapipelines.components.StatusView
import co.datapipelines.components.TemplateLookupObserver
import co.datapipelines.components.VerifiedPng
import co.datapipelines.pages.BindingValues
import co.datapipelines.pages.CompiledDesign
import co.datapipelines.pages.MeasureResult
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.PageRenderer
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesText
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.RenderAssets
import co.datapipelines.pages.RenderMetadata
import co.datapipelines.pages.RenderPlan
import co.datapipelines.pages.RenderRequest
import co.datapipelines.pages.RenderResult
import co.datapipelines.pages.RenderVariant
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.SavedSampleRenderer
import co.datapipelines.styles.PagesStylesheets

/** The fixed policy of saved-sample and status documents (behavior record §8). */
internal object SampleDocuments {
    val POLICY: String =
        "sandbox; default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'self'; img-src data:; style-src " +
            PagesStylesheets.hashSources.joinToString(" ")

    /** The label of the bundled DP logo when no alt is authored or approved. */
    const val BUNDLED_ALT: String = "Datapipelines"

    /** The selected logo: verified local branding, or the bundled logo when none is given. Null for a refused PNG. */
    fun logo(localBranding: ByteArray?): VerifiedPng? =
        if (localBranding == null) {
            BundledLogo.png
        } else {
            (PngImages.verify(localBranding) as? PngResult.Verified)?.png
        }
}

private val FINGERPRINT = Regex("[A-Za-z0-9_-]{1,128}")
private val PREVIEW_SCRIPT = Regex("[0-9a-f]{64}\\.js")

private fun validatePreview(request: RenderRequest) {
    val navigation = request.navigation
    val scope = navigation.assetBase
    val prefix = "/preview/${navigation.pageId}/"
    require(FINGERPRINT.matches(navigation.pageId)) { "Invalid preview page ID" }
    require(scope.startsWith(prefix) && FINGERPRINT.matches(scope.removePrefix(prefix))) { "Invalid preview scope" }
    require(navigation.path == scope) { "The preview path must match its scope" }
    val assets = "$scope/assets/"
    val url = request.assets.runtimeUrl
    require(url.startsWith(assets) && PREVIEW_SCRIPT.matches(url.removePrefix(assets))) { "Invalid preview runtime" }
}

/** The live renderer: full customer and preview documents and their fragments. */
internal class LivePageRenderer(
    observer: TemplateLookupObserver = TemplateLookupObserver.NONE,
) : PageRenderer {
    private val documents = PageDocumentRenderer(observer)

    override fun render(request: RenderRequest): RenderResult {
        if (request.variant == RenderVariant.PREVIEW) validatePreview(request)
        require(request.fingerprint == null || FINGERPRINT.matches(request.fingerprint)) { "The fingerprint is not an opaque token" }
        val page = request.plan.page
        val detail = request.navigation.detail
        require(detail == null || (page.route.placeholder != null && SLUG.matches(detail))) { "Invalid route detail" }
        val logo =
            SampleDocuments.logo(request.assets.localBranding)
                ?: return RenderResult.InvalidAsset("The branding is not a verified PNG")
        val inputs =
            ViewInputs(
                variant = if (request.variant == RenderVariant.PREVIEW) DocumentVariant.PREVIEW else DocumentVariant.CUSTOMER,
                values = request.values,
                navigation = request.navigation,
                logo = logo,
                logoAlt = page.logoAlt ?: request.assets.brandingAlt ?: SampleDocuments.BUNDLED_ALT,
                runtimeUrl = request.assets.runtimeUrl,
                fingerprint = request.fingerprint,
            )
        val view =
            try {
                ViewBuilder(page, inputs).document(request.instance)
            } catch (mismatch: ValueMismatchSignal) {
                return RenderResult.ValueRejected(mismatch.path, mismatch.message.orEmpty())
            }
        val site = request.presentation.core.site
        val outcome =
            request.instance?.let { documents.fragment(view, it, site, request.limit) }
                ?: documents.document(view, site, request.limit)
        return html(outcome)
    }

    override fun measureCanonical(
        plan: RenderPlan,
        assets: RenderAssets,
        presentation: PagesPresentation,
        navigation: PageNavigation,
        limit: Long,
    ): MeasureResult {
        require(plan.bindings.isEmpty()) { "Only a zero-binding page has a canonical size" }
        val canonical = navigation.copy(query = emptyMap(), positions = emptyMap())
        val logo = requireNotNull(SampleDocuments.logo(assets.localBranding)) { "The branding is not a verified PNG" }
        val inputs =
            ViewInputs(
                DocumentVariant.CUSTOMER,
                emptyMap(),
                canonical,
                logo,
                plan.page.logoAlt ?: assets.brandingAlt ?: SampleDocuments.BUNDLED_ALT,
                assets.runtimeUrl,
                fingerprint = null,
            )
        val view = ViewBuilder(plan.page, inputs).document()
        return when (val outcome = documents.document(view, presentation.core.site, limit, countOnly = true)) {
            is RenderOutcome.Counted -> MeasureResult.Fits(outcome.length)
            RenderOutcome.Overflow -> MeasureResult.Overflow
            is RenderOutcome.Html -> MeasureResult.Fits(outcome.length.toLong())
            is RenderOutcome.ValueRejected -> error("A zero-binding page has no values to reject")
        }
    }

    private fun html(outcome: RenderOutcome): RenderResult =
        when (outcome) {
            is RenderOutcome.Html -> RenderResult.Html(outcome.bytes, RenderMetadata(CONTENT_TYPE, NO_STORE, outcome.length))
            RenderOutcome.Overflow -> RenderResult.Overflow
            is RenderOutcome.Counted -> error("A render is not a measurement")
            is RenderOutcome.ValueRejected -> RenderResult.ValueRejected("/values", "A value cannot be displayed under its field")
        }

    companion object {
        const val CONTENT_TYPE: String = "text/html; charset=utf-8"
        const val NO_STORE: String = "no-store"
    }
}

/** Renders a design's saved version from its own samples. It holds no reader. */
internal class PagesSampleRenderer(
    observer: TemplateLookupObserver = TemplateLookupObserver.NONE,
) : SavedSampleRenderer {
    private val documents = PageDocumentRenderer(observer)

    override fun render(
        design: CompiledDesign,
        presentation: PagesPresentation,
        localBranding: ByteArray?,
        version: Int,
        limit: Long,
    ): SampleResult {
        val page = requireNotNull(design.page) { "Only a page has a saved version view" }
        val plan = requireNotNull(design.plan) { "A compiled page has a plan" }
        val site = presentation.core.site
        if (presentation.unmetRequirements(plan).isNotEmpty()) {
            val status =
                StatusView(
                    title = PagesText.english(PagesTextKey.STATUS_REQUIREMENT_MISSING),
                    message = PagesText.english(PagesTextKey.CURRENCY_UNCONFIGURED),
                    code = PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                    setting = InstanceCompiler.CURRENCY_SETTING,
                )
            val document = documents.status(status, PagesStylesheets.status.text, site, limit)
            return status(document, PagesErrorCodes.PAGE_REQUIREMENT_MISSING)
        }
        val demo = page.demo
        if (demo == null && page.bindings.isNotEmpty()) {
            val status = StatusView(page.title, PagesText.english(PagesTextKey.DEMO_NO_SAMPLES))
            return status(documents.status(status, PagesStylesheets.status.text, site, limit), null)
        }
        val logo = SampleDocuments.logo(localBranding) ?: SampleDocuments.logo(null)
        val label =
            PagesText.english(PagesTextKey.DEMO_VERSION, mapOf("version" to version.toString())) + " · " +
                PagesText.english(PagesTextKey.DEMO_SAMPLE_DATA)
        val inputs =
            ViewInputs(
                variant = DocumentVariant.SAMPLE,
                values = demo?.rows.orEmpty().mapValues { BindingValues.Rows(it.value) },
                navigation = PageNavigation(design.name, version, page.route.path(null)),
                logo = requireNotNull(logo),
                logoAlt = page.logoAlt ?: SampleDocuments.BUNDLED_ALT,
                runtimeUrl = null,
                fingerprint = null,
                sampleLabel = label,
            )
        val outcome = documents.document(ViewBuilder(page, inputs).document(), site, limit)
        if (outcome is RenderOutcome.ValueRejected) {
            val status = StatusView(PagesText.english(PagesTextKey.STATUS_INCOMPATIBLE), page.title, PagesErrorCodes.PAGE_INCOMPATIBLE)
            return status(documents.status(status, PagesStylesheets.status.text, site, limit), PagesErrorCodes.PAGE_INCOMPATIBLE)
        }
        return status(outcome, null)
    }

    /** A sample result: [code] null is a 200 document, otherwise the code's own status. */
    private fun status(
        outcome: RenderOutcome,
        code: String?,
    ): SampleResult {
        val status = code?.let(PagesErrorCodes::status) ?: PagesErrorCodes.OK
        return when (outcome) {
            is RenderOutcome.Html -> SampleResult.Document(outcome.bytes, status, code, SampleDocuments.POLICY)
            RenderOutcome.Overflow -> SampleResult.Overflow
            is RenderOutcome.Counted, is RenderOutcome.ValueRejected -> error("A status document formats no values")
        }
    }
}
