package co.datapipelines.web.ui.pages

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.logcapture.capturingLogEvents
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pipeline.OrgContext
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.servlet.HandlerMapping
import java.util.UUID

class PagesSampleControllerFaultTest {
    private val logger = LoggerFactory.getLogger(PagesSampleController::class.java) as Logger
    private val documents = SampleDocuments(OrgContext.of("Dollar", "$", "01-01", "monday", "UTC"))
    private val controller = PagesSampleController(mockk(), documents)
    private val workspace = UUID.randomUUID().toString()
    private val page = UUID.randomUUID().toString()
    private val hash = "b".repeat(64)

    private fun request(id: String = page) =
        MockHttpServletRequest("GET", "/pages-admin/$workspace/pages/$id/sample").apply {
            queryString = "version=1&hash=$hash"
            setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, mapOf("workspaceId" to workspace, "id" to id))
        }

    @Test
    fun `one fault identifies the cause without attaching the throwable or echoing sensitive inputs`() {
        val cause = IllegalArgumentException("SELECT secret FROM page_versions")
        val failure = IllegalStateException("private sample text", cause)
        val response = MockHttpServletResponse()
        val request = request()
        val events = capturingLogEvents(logger) { controller.fault(failure, request, response) }
        response.status shouldBe 500
        val key = PagesTextKey.STATUS_FAULT
        val expected = Pages.statusDocuments().render(500, key, key, null, documents.presentation)
        response.contentAsByteArray.contentEquals(expected.body) shouldBe true
        events.size shouldBe 1
        val event = events.single()
        event.level shouldBe Level.ERROR
        event.throwableProxy shouldBe null
        val frame = cause.stackTrace.first()
        for (part in listOf("500", "GET", workspace, page, failure.javaClass.name, cause.javaClass.name, frame.toString())) {
            event.formattedMessage shouldContain part
        }
        val captured = event.formattedMessage + event.argumentArray.orEmpty().joinToString()
        for (secret in listOf("private sample text", "SELECT secret FROM page_versions", requireNotNull(request.queryString), hash)) {
            captured shouldNotContain secret
        }
    }

    @Test
    fun `unparseable path ids are replaced with a dash`() {
        val request = request("untrusted")
        val events = capturingLogEvents(logger) { controller.fault(Exception(), request, MockHttpServletResponse()) }
        events.single().formattedMessage shouldContain "page=-"
        events.single().formattedMessage shouldNotContain "untrusted"
    }

    @Test
    fun `disconnected clients only produce one debug entry and no write`() {
        val previous = logger.level
        val response = MockHttpServletResponse()
        val failure = AsyncRequestNotUsableException("closed")
        val events =
            try {
                logger.level = Level.DEBUG
                capturingLogEvents(logger) { controller.fault(failure, request(), response) }
            } finally {
                logger.level = previous
            }
        events.single().level shouldBe Level.DEBUG
        events.single().formattedMessage shouldNotContain hash
        response.status shouldBe 200
        response.contentAsByteArray.size shouldBe 0
        response.isCommitted shouldBe false
    }
}
