package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.microsoft.playwright.Response
import com.microsoft.playwright.Route
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * The entry list of one Auth panel (#1338): its form, the request its script sends and the rows it shows. Both panels run
 * the same script, so [AdminAuthRegistryBrowserTest] W10 and [AdminAuthBusinessBrowserTest] W11 share these steps.
 */
internal class EntryListPanel(
    private val page: Page,
    private val api: String,
    private val form: String,
    private val table: String,
    private val verb: String,
) {
    /** Lists [target] as a person would: the field is filled, the button pressed, the answer awaited. */
    fun list(target: String): Response {
        aim(target)
        return page.waitForResponse({ it.url().substringBefore('?').endsWith("$api/$target") && it.request().method() == "GET" }) {
            press()
        }
    }

    fun aim(target: String) = page.fill("$form [name=target_id]", target)

    fun press() = page.click("$form [data-verb=$verb]")

    fun type(cursor: String) = page.fill("$form [name=cursor]", cursor)

    fun cursor(): String = page.inputValue("$form [name=cursor]")

    fun awaitRows(count: Int) = page.waitForCondition { page.locator("$table tbody tr").count() == count }

    /**
     * [long] has one row more than a page and [short] has [shortRows]. A next cursor pages the item it came from, is never
     * sent for another one, and a cursor somebody typed is sent whatever the item.
     */
    fun assertCursorBelongsToItsItem(
        long: String,
        short: String,
        shortRows: Int,
    ) {
        firstPageOf(long)
        val next = cursor()

        assertListedWithoutCursor(short, shortRows)
        withClue("the short item has no next page") { cursor() shouldBe "" }

        firstPageOf(long)
        val second = list(long)
        withClue(second.text()) { second.status() shouldBe HTTP_OK }
        sentCursor(second) shouldBe next
        awaitRows(1)

        firstPageOf(long)
        type(TYPED)
        val typed = list(short)
        sentCursor(typed) shouldBe TYPED
        typed.status() shouldBe HTTP_BAD_REQUEST
    }

    /** The item is changed while the first list is still on its way; the cursor that then arrives is the first item's. */
    fun assertCursorBelongsToTheItemSubmitted(
        long: String,
        short: String,
        shortRows: Int,
    ) {
        val held = mutableListOf<Route>()
        val url = "**$api/$long"
        page.route(url) { held += it }
        aim(long)
        press()
        page.waitForCondition { held.size == 1 }
        aim(short)
        held.single().resume()
        awaitRows(PAGE_ROWS)
        page.unroute(url)

        assertListedWithoutCursor(short, shortRows)
    }

    private fun assertListedWithoutCursor(
        target: String,
        rows: Int,
    ) {
        val listed = list(target)
        listed.url() shouldNotContain "cursor"
        withClue(listed.text()) { listed.status() shouldBe HTTP_OK }
        awaitRows(rows)
    }

    private fun firstPageOf(target: String) {
        type("")
        assertListedWithoutCursor(target, PAGE_ROWS)
        page.waitForCondition { cursor().isNotEmpty() }
    }

    private fun sentCursor(response: Response): String =
        URLDecoder.decode(response.url().substringAfter("?cursor=", ""), StandardCharsets.UTF_8)

    companion object {
        const val PAGE_ROWS = 50
        private const val TYPED = "typed-by-hand"
        private const val HTTP_OK = 200
        private const val HTTP_BAD_REQUEST = 400
    }
}
