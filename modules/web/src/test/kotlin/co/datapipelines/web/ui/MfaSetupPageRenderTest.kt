package co.datapipelines.web.ui

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockServletContext
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver
import org.thymeleaf.web.servlet.JakartaServletWebApplication

class MfaSetupPageRenderTest {
    private val engine =
        SpringTemplateEngine().apply {
            setTemplateResolver(
                ClassLoaderTemplateResolver().apply {
                    prefix = "templates/"
                    suffix = ".html"
                    characterEncoding = "UTF-8"
                },
            )
        }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `enrollment renders the QR or manual setup instructions`(hasImage: Boolean) {
        assertSetupPage("mfa/enroll-verify", hasImage)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `replacement renders the QR or manual setup instructions`(hasImage: Boolean) {
        assertSetupPage("mfa/replace-verify", hasImage)
    }

    @Test
    fun `every code and currentCode input across MFA templates carries the browser-valid six-digit pattern (#1237 r9 C13)`() {
        val resources = PathMatchingResourcePatternResolver().getResources("classpath*:templates/mfa/*.html")
        val checked = mutableListOf<String>()
        resources.sortedBy { it.filename }.forEach { resource ->
            val doc = Jsoup.parse(resource.inputStream.bufferedReader().readText())
            doc.select("input[name=code], input[name=currentCode]").forEach { input ->
                val label = "${resource.filename}#${input.id()}"
                checked += label
                withClue(label) {
                    input.attr("pattern") shouldBe CODE_PATTERN
                }
            }
        }
        checked.size shouldBe 6
    }

    private fun assertSetupPage(
        template: String,
        hasImage: Boolean,
    ) {
        val html = engine.process(template, context(hasImage))
        val card = Jsoup.parse(html).select(".app-mfa-card").single()
        card.select("#mfa-manual-secret").single().text() shouldBe MANUAL_KEY
        card.select("#mfa-otpauth-uri").single().text() shouldBe PROVISIONING_LABEL
        card.select("img").size shouldBe if (hasImage) 1 else 0
        card.text().contains(FALLBACK) shouldBe !hasImage
        if (hasImage) {
            card.select("img.app-mfa-qr").single().attr("src") shouldBe IMAGE
        }
    }

    private fun context(hasImage: Boolean): WebContext =
        WebContext(
            JakartaServletWebApplication
                .buildApplication(MockServletContext())
                .buildExchange(MockHttpServletRequest(), MockHttpServletResponse()),
        ).withRoles().apply {
            setVariable("activeTheme", "light")
            setVariable("manualSecret", MANUAL_KEY)
            setVariable("otpauthUri", PROVISIONING_LABEL)
            setVariable("qrDataUri", if (hasImage) IMAGE else null)
        }

    private companion object {
        const val MANUAL_KEY = "SAMPLE KEY"
        const val PROVISIONING_LABEL = "Sample provisioning URI"
        const val IMAGE = "data:image/svg+xml;base64,PHN2Zy8+"
        const val FALLBACK = "This address is too long for a QR code. Enter the manual key in your authenticator app."
        const val CODE_PATTERN = """\s*[0-9]{3} ?[0-9]{3}\s*"""
    }
}
