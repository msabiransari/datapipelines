package co.datapipelines.web.executions

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.mock.http.MockHttpOutputMessage
import org.springframework.mock.web.MockHttpServletResponse

class CsvDownloadConverterTest {
    private val converter = CsvDownloadConverter()

    @Test
    fun `the first page flush commits headers before the next page is written`() {
        val response = MockHttpServletResponse()
        val download =
            CsvDownload { stream ->
                stream.write("first\n".toByteArray())
                stream.flush()
                response.isCommitted shouldBe true
                response.contentType shouldBe "text/csv"
                response.contentAsString shouldBe "first\n"
                stream.write("second\n".toByteArray())
            }

        converter.write(download, CsvDownloadConverter.TEXT_CSV, ServletServerHttpResponse(response))
        response.contentAsString shouldBe "first\nsecond\n"
    }

    @Test
    fun `a non-servlet response receives the download on its own body`() {
        val output = MockHttpOutputMessage()
        val download = CsvDownload { it.write("row\n".toByteArray()) }

        converter.write(download, CsvDownloadConverter.TEXT_CSV, output)
        output.bodyAsString shouldBe "row\n"
    }

    /** #1338 r7 V1: a session refused before the next page ends the committed response as a broken transfer, never a whole one. */
    @Test
    fun `a download cut because its session is refused ends as a broken download after the pages already written`() {
        val response = MockHttpServletResponse()
        val download =
            CsvDownload { stream ->
                stream.write("n\n1\n".toByteArray())
                stream.flush()
                throw DownloadSessionRefusedException()
            }

        val broken =
            shouldThrow<BrokenDownloadException> {
                converter.write(download, CsvDownloadConverter.TEXT_CSV, ServletServerHttpResponse(response))
            }

        broken.cause.shouldBeInstanceOf<DownloadSessionRefusedException>()
        response.isCommitted shouldBe true
        response.contentAsString shouldBe "n\n1\n"
    }
}
