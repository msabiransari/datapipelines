package co.datapipelines.pages

/** A private refusal uses its own budget even when a sample is limited to one byte. */
const val STATUS_DOCUMENT_BYTES: Long = 4096

/** Isolated HTML for a refusal whose status the caller already established. */
interface StatusDocuments {
    /** Accepts a 4xx or 5xx status and placeholder-free text. Only a 413 may name a sample limit. */
    fun render(
        status: Int,
        title: PagesTextKey,
        message: PagesTextKey,
        setting: String?,
        presentation: PagesPresentation,
    ): SampleResult.Document
}
