package co.datapipelines.web.executions

import io.kotest.matchers.shouldBe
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
}
