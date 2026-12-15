package co.datapipelines.web.executions

import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpOutputMessage
import org.springframework.http.MediaType
import org.springframework.http.converter.AbstractHttpMessageConverter
import org.springframework.http.converter.HttpMessageNotReadableException
import java.io.OutputStream

/** An opened CSV result ([ResultCursor.openCsv]) as a response body: [writeTo] streams it, chunk by chunk. */
class CsvDownload(
    val writeTo: (OutputStream) -> Unit,
)

/**
 * Writes a [CsvDownload] onto the response (#1288). Both result routes answer `ResponseEntity<Any>` — JSON or CSV by
 * the `format` parameter — and Spring streams a `StreamingResponseBody` only where the handler DECLARES it, so under
 * that type the download was an unwritable body and a 500.
 */
class CsvDownloadConverter : AbstractHttpMessageConverter<CsvDownload>(TEXT_CSV) {
    override fun supports(clazz: Class<*>): Boolean = CsvDownload::class.java.isAssignableFrom(clazz)

    override fun canRead(
        clazz: Class<*>,
        mediaType: MediaType?,
    ): Boolean = false

    override fun readInternal(
        clazz: Class<out CsvDownload>,
        inputMessage: HttpInputMessage,
    ): CsvDownload = throw HttpMessageNotReadableException("a CSV download is only ever written", inputMessage)

    override fun writeInternal(
        download: CsvDownload,
        outputMessage: HttpOutputMessage,
    ) = download.writeTo(outputMessage.body)

    companion object {
        val TEXT_CSV: MediaType = MediaType("text", "csv")
    }
}
