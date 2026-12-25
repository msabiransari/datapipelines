package co.datapipelines.web.executions

import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpOutputMessage
import org.springframework.http.MediaType
import org.springframework.http.converter.AbstractHttpMessageConverter
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.server.ServletServerHttpResponse
import java.io.IOException
import java.io.OutputStream

/** An opened CSV result ([ResultCursor.openCsv]) as a response body: [writeTo] streams it, chunk by chunk. */
class CsvDownload(
    val writeTo: (OutputStream) -> Unit,
)

/**
 * A download that stopped after its status went out. `ApiExceptionHandler` leaves it to the container, which closes the
 * connection without the final chunk, so the client sees a broken transfer and never a short file that looks complete.
 */
class BrokenDownloadException(
    cause: Exception,
) : RuntimeException("A result download stopped before its last row.", cause)

/**
 * A CSV download whose session is no longer admitted before its next page (#1338 r7 V1). It never reaches the client: the
 * converter turns it into a [BrokenDownloadException], the same broken transfer as a mid-download expiry.
 */
class DownloadSessionRefusedException : RuntimeException("The session of this download is no longer admitted.")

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
    ) {
        try {
            // Opening the body applies the headers. Framework 7 suppresses page flushes on that stream.
            val body = outputMessage.body
            val stream = (outputMessage as? ServletServerHttpResponse)?.servletResponse?.outputStream ?: body
            download.writeTo(stream)
        } catch (e: IOException) {
            throw e // the client went away: the advice's #562 recognition needs the original
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception, // whatever stopped it, the file is short
        ) {
            throw BrokenDownloadException(e)
        }
    }

    companion object {
        val TEXT_CSV: MediaType = MediaType("text", "csv")
    }
}
