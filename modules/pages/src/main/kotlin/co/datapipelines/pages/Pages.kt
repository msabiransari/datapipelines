package co.datapipelines.pages

import co.datapipelines.pages.internal.LivePageRenderer
import co.datapipelines.pages.internal.PagesDesignCompiler
import co.datapipelines.pages.internal.PagesSampleRenderer
import co.datapipelines.pages.internal.PagesStatusDocuments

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
}
