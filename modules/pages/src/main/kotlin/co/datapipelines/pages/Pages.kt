package co.datapipelines.pages

import co.datapipelines.components.BundledLogo
import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.pages.internal.LivePageRenderer
import co.datapipelines.pages.internal.PagesDesignCompiler
import co.datapipelines.pages.internal.PagesSampleRenderer
import co.datapipelines.pages.internal.PagesStatusDocuments
import co.datapipelines.styles.PagesStylesheets

/** The entry points of the Pages domain (#1347): the compiler, the live renderer and the saved-sample renderer. */
object Pages {
    /** The one compiler behind validate, save, receive and release. */
    fun compiler(): DesignCompiler = PagesDesignCompiler()

    /** The production live renderer over the packaged catalog. */
    fun renderer(): PageRenderer = LivePageRenderer()

    /** Standalone private refusal documents, including those issued before a design is visible. */
    fun statusDocuments(): StatusDocuments = PagesStatusDocuments

    /** The isolated renderer of saved versions. It has no reader, repository or loader input. */
    fun sampleRenderer(): SavedSampleRenderer = PagesSampleRenderer()

    /** Returns a defensive copy of the packaged Pages stylesheet matching [sha256Hex], or null if unknown. */
    fun packagedStylesheet(sha256Hex: String): ByteArray? = PagesStylesheets.all.firstOrNull { it.sha256Hex == sha256Hex }?.bytes

    /** Returns a defensive copy of the bundled default logo PNG when [sha256Hex] matches, or null otherwise. */
    fun bundledLogoPng(sha256Hex: String): ByteArray? = BundledLogo.png.takeIf { it.sha256Hex == sha256Hex }?.bytes

    /** Shipped layout metadata for `GET /pages/catalog` (B 231, 291). */
    fun catalogLayouts(): List<Map<String, Any?>> =
        LayoutTemplate.entries.map { layout -> mapOf("id" to layout.wire, "slots" to layout.slots) }

    /** Shipped component metadata for `GET /pages/catalog` (B 231, 291). */
    fun catalogComponents(): List<Map<String, Any?>> =
        ComponentTemplate.entries.map { component -> mapOf("id" to component.wire, "bound" to component.bound) }
}
