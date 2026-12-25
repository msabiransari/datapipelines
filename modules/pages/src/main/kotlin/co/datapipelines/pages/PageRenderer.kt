package co.datapipelines.pages

/** The full documents the live renderer produces. Saved samples use [SavedSampleRenderer]. */
enum class RenderVariant {
    CUSTOMER,
    PREVIEW,
}

/**
 * The canonical navigation of one request: the page and version, the resolved route [path], the validated
 * canonical filter values in parameter order, each pageable binding's position (absent is page 1), the asset and
 * fragment base of the host (`/_pages` on a customer site), and the absolute canonical URL of an indexable page.
 * In a preview [assetBase] is the verified handoff scope /preview/{pageId}/{hash} and [path] equals that scope.
 * [detail] is the verified placeholder value. Supply it for a detail route when a fragment URL will be emitted.
 * A supplied value must be one route slug and the route must have a placeholder.
 */
data class PageNavigation(
    val pageId: String,
    val version: Int,
    val path: String,
    val query: Map<String, String> = emptyMap(),
    val positions: Map<String, Int> = emptyMap(),
    val assetBase: String = DEFAULT_ASSET_BASE,
    val canonicalUrl: String? = null,
    val detail: String? = null,
) {
    companion object {
        const val DEFAULT_ASSET_BASE: String = "/_pages"
    }
}

/**
 * The selected assets: verified local branding bytes (null uses the bundled DP logo) with their approved alt, and
 * the runtime URL Web selected for its single htmx file. The renderer verifies the PNG and derives the CSS and logo
 * digest paths itself.
 */
class RenderAssets(
    localBranding: ByteArray?,
    val brandingAlt: String?,
    val runtimeUrl: String,
) {
    private val branding = localBranding?.copyOf()
    val localBranding: ByteArray? get() = branding?.copyOf()
}

/** The projected plain values of one binding. */
sealed interface BindingValues {
    /** At most the page's rows, in order; [hasNext] is the lookahead result. */
    data class Rows(
        val rows: List<Map<String, PagesValue?>>,
        val hasNext: Boolean = false,
    ) : BindingValues

    /** An optional binding whose read failed: render its localized unavailable block. */
    data object Unavailable : BindingValues
}

/**
 * One render: the validated [plan], the required binding values, the selected assets, the deployment presentation, the
 * navigation and, for a fragment, the component [instance] and the opaque [fingerprint] P7 computed. [limit] is
 * the effective max-response-bytes.
 */
data class RenderRequest(
    val plan: RenderPlan,
    val values: Map<String, BindingValues>,
    val assets: RenderAssets,
    val presentation: PagesPresentation,
    val navigation: PageNavigation,
    val variant: RenderVariant = RenderVariant.CUSTOMER,
    val instance: String? = null,
    val fingerprint: String? = null,
    val limit: Long = MAX_RESPONSE_BYTES,
) {
    companion object {
        /** The ceiling and default of `max-response-bytes`. */
        const val MAX_RESPONSE_BYTES: Long = 1_048_576
    }
}

/** Response metadata of a rendered body. */
data class RenderMetadata(
    val contentType: String,
    val cacheControl: String,
    val length: Int,
)

/** What a render produced. */
sealed interface RenderResult {
    /** The bounded escaped UTF-8 body. */
    class Html(
        body: ByteArray,
        val metadata: RenderMetadata,
    ) : RenderResult {
        private val bytes = body.copyOf()
        val body: ByteArray get() = bytes.copyOf()
        val text: String get() = String(bytes, Charsets.UTF_8)
    }

    /** The body crossed max-response-bytes at its first excess byte; everything rendered was discarded. */
    data object Overflow : RenderResult {
        val setting: String get() = "max-response-bytes"
    }

    /** The local branding is not a verified PNG (400 page.invalid_asset at an authoring boundary). */
    data class InvalidAsset(
        val reason: String,
    ) : RenderResult

    /** A value did not match its field or plan, at [path]. */
    data class ValueRejected(
        val path: String,
        val message: String,
    ) : RenderResult
}

/** The canonical size of a zero-binding page. */
sealed interface MeasureResult {
    /** The exact escaped UTF-8 body length before transport encoding. */
    data class Fits(
        val length: Long,
    ) : MeasureResult

    /** The body crossed the ceiling at its first excess byte. */
    data object Overflow : MeasureResult
}

/** Renders compiled pages from plain values (#1347). Reads no repository, binding or saved sample. */
interface PageRenderer {
    /** A full document, or the fragment of [RenderRequest.instance]. */
    fun render(request: RenderRequest): RenderResult

    /**
     * The canonical full customer render of a zero-binding [plan] with the query omitted and normal defaults: its
     * exact escaped length within [limit], or overflow at the first excess byte. The body is discarded.
     */
    fun measureCanonical(
        plan: RenderPlan,
        assets: RenderAssets,
        presentation: PagesPresentation,
        navigation: PageNavigation,
        limit: Long,
    ): MeasureResult
}

/** What a saved-sample render produced: an isolated document and its status, or a limit refusal. */
sealed interface SampleResult {
    /** The document, its HTTP [status] (200, or 409 for an unmet requirement) and the fixed document policy. */
    class Document(
        body: ByteArray,
        val status: Int,
        val code: String?,
        val contentSecurityPolicy: String,
    ) : SampleResult {
        private val bytes = body.copyOf()
        val body: ByteArray get() = bytes.copyOf()
        val text: String get() = String(bytes, Charsets.UTF_8)
    }

    /** The document crossed max-response-bytes: nothing is sent but P2's bounded refusal. */
    data object Overflow : SampleResult {
        val setting: String get() = "max-response-bytes"
    }
}

/**
 * Renders the saved version of a design from its own saved samples, with no script, active link, form, event or
 * network (behavior record §§4, 8). It has no reader: the only data is the design's `demo`.
 */
interface SavedSampleRenderer {
    fun render(
        design: CompiledDesign,
        presentation: PagesPresentation,
        localBranding: ByteArray?,
        version: Int,
        limit: Long,
    ): SampleResult
}

/** The fixed policy of every saved-sample and status document. */
object SampleDocumentPolicy {
    /**
     * `sandbox`, `default-src 'none'`, `base-uri 'none'`, `form-action 'none'`, `frame-ancestors 'self'`,
     * `img-src data:` and a `style-src` of exactly the five packaged sheet hashes.
     */
    val CONTENT_SECURITY_POLICY: String get() = co.datapipelines.pages.internal.SampleDocuments.POLICY
}

/** The bytes and digest of Web's single packaged htmx file, as the site asset handler serves it (I line 75). */
class RuntimeAsset(
    bytes: ByteArray,
    val sha256Hex: String,
) {
    private val content = bytes.copyOf()
    val bytes: ByteArray get() = content.copyOf()

    /** The immutable path the asset is served at under [assetBase]. */
    fun path(assetBase: String = PageNavigation.DEFAULT_ASSET_BASE): String = "$assetBase/runtime/$sha256Hex.js"

    /** The same runtime under the authorized preview [scope]. */
    fun previewPath(scope: String): String = "$scope/assets/$sha256Hex.js"
}

/** Supplies [RuntimeAsset]. Web implements it over `static/vendor/htmx/htmx.min.js`. */
fun interface HtmxRuntimeProvider {
    fun runtime(): RuntimeAsset
}
