package co.datapipelines.pages.internal

import co.datapipelines.components.PageDocumentRenderer
import co.datapipelines.components.RenderOutcome
import co.datapipelines.components.StatusView
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.STATUS_DOCUMENT_BYTES
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.StatusDocuments
import co.datapipelines.styles.PagesStylesheets

internal object PagesStatusDocuments : StatusDocuments {
    private const val LAST_ERROR_STATUS = 599
    private val documents = PageDocumentRenderer()
    private val settings = LimitSetting.entries.map { it.key } + SampleResult.Overflow.setting

    override fun render(
        status: Int,
        title: PagesTextKey,
        message: PagesTextKey,
        setting: String?,
        presentation: PagesPresentation,
    ): SampleResult.Document {
        require(status in PagesErrorCodes.BAD_REQUEST..LAST_ERROR_STATUS) { "Expected an HTTP refusal" }
        require(title.placeholders.isEmpty() && message.placeholders.isEmpty()) { "Expected plain inventory text" }
        require(setting == null || (status == PagesErrorCodes.CONTENT_TOO_LARGE && setting in settings)) { "Invalid sample limit" }
        val code = setting?.let { PagesErrorCodes.PAGE_LIMIT_EXCEEDED }
        val view = StatusView(presentation.text(title), presentation.text(message), code, setting)
        val result = documents.status(view, PagesStylesheets.status.text, presentation.core.site, STATUS_DOCUMENT_BYTES)
        check(result is RenderOutcome.Html) { "Packaged refusal exceeds the status document allowance" }
        return SampleResult.Document(result.bytes, status, code, SampleDocuments.POLICY)
    }
}

/** Keep the typed reason for the caller while the frame receives only inventory text. */
internal fun sampleRefusal(
    code: String,
    title: PagesTextKey,
    message: PagesTextKey,
    presentation: PagesPresentation,
): SampleResult.Document {
    val document = PagesStatusDocuments.render(PagesErrorCodes.CONFLICT, title, message, null, presentation)
    return SampleResult.Document(document.body, document.status, code, document.contentSecurityPolicy)
}
