package co.datapipelines.components.packaged

import co.datapipelines.components.PassiveHtml
import co.datapipelines.components.PassiveHtmlRefusal
import co.datapipelines.components.PassiveHtmlResult
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.concurrent.FutureTask

class PackagedPathTest {
    @Test
    fun `many path segments fit the link limit`() {
        checkLink("/a".repeat(1024))
    }

    @Test
    fun `many slug parts fit the link limit`() {
        checkLink("/" + "a-".repeat(1023) + "a")
    }

    private fun checkLink(path: String) {
        val task =
            FutureTask({
                val bad = path.dropLast(1) + "A"
                (PassiveHtml.validate("""<a href="$path">link</a>""") is PassiveHtmlResult.Valid) shouldBe true
                PassiveHtml.validate("""<a href="$bad">link</a>""") shouldBe PassiveHtmlResult.Invalid(PassiveHtmlRefusal.LINK)
            }, Unit)
        val thread = Thread(null, task, "href", 524288)
        thread.start()
        thread.join()
        task.get()
    }
}
