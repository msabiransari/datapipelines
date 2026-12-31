package co.datapipelines.browser

import com.microsoft.playwright.Page
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.matchers.shouldBe
import java.util.regex.Pattern

/** Compare the table with a fresh catalog response, before opening a detail. */
internal class ConfigurationEditorTableChecks(
    private val page: Page,
) {
    fun checkCatalog() {
        val api = ConfigurationEditorPage.API
        val catalog = page.evaluate("async () => (await (await fetch('$api/catalog')).json()).data.descriptors")
        val rows = page.locator("#entries tr:visible")
        val query = page.locator("#query")
        for (term in listOf("password", "timeout", "redis", "login")) {
            query.fill(term)
            val expected =
                page.evaluate(
                    """([entries, term]) => entries.filter(d =>
                        [d.key,d.label,...d.aliases,d.description,d.example_help].some(v => String(v).toLowerCase().includes(term))
                    ).map(d => d.key).sort()""",
                    listOf(catalog, term),
                )
            rows.evaluateAll("nodes => nodes.map(n => n.dataset.key).sort()") shouldBe expected
            if (term == "redis") assertThat(rows.locator("a").first()).hasText("View")
        }
        page.click("#clear")
        val row = page.locator("#entries tr[data-key='spring.datasource.url']")
        page.fill("#query", "spring.datasource.url")
        page.selectOption("#category", row.locator("td").nth(1).innerText())
        page.selectOption("#via", "fixed")
        page.selectOption("#visibility", "readonly")
        assertThat(rows).hasCount(1)
        assertThat(row.locator("a")).hasText("View")
        page.selectOption("#visibility", "editable")
        assertThat(rows).hasCount(0)
        assertThat(page.locator("#empty")).isVisible()
        page.click("#clear")
        assertThat(rows).hasCount((catalog as List<*>).size)
        uniqueSearchFields()
        exerciseHeader()
        pagedControl()
        pollAndMove()
        query.focus()
        query.press("Enter")
        assertThat(query).isFocused()
        assertThat(page.locator("#settings th .dt-sort :is(input, select)")).hasCount(0)
        assertThat(page.locator("#settings th > .dt-sort")).hasCount(5)
        checkValueColumn()
        checkViewports(rows, query)
    }

    private fun checkViewports(
        rows: com.microsoft.playwright.Locator,
        query: com.microsoft.playwright.Locator,
    ) {
        for (width in listOf(1280, 390)) {
            page.setViewportSize(width, 800)
            rows.last().scrollIntoViewIfNeeded()
            val bounds =
                page.evaluate(
                    """() => [innerWidth, innerHeight, document.querySelector('#app-main').scrollHeight,
                        document.querySelector('#settings').offsetHeight]""",
                )
            println("1429-table|width,height,main,frame=$bounds")
            assertThat(query).isInViewport()
        }
        page.setViewportSize(1280, 800)
        val target = rows.last().locator("a")
        target.scrollIntoViewIfNeeded()
        assertThat(query).isInViewport()
        target.press("Enter")
        assertThat(page.locator("#detail h3")).isFocused()
        page.keyboard().press("Escape")
        assertThat(target).isFocused()
    }

    @Suppress("UNCHECKED_CAST")
    private fun uniqueSearchFields() {
        val hits =
            page.evaluate(
                """async () => {
                    const catalog = await (await fetch('${ConfigurationEditorPage.API}/catalog')).json();
                    const fields = d => [d.key,d.label,d.aliases.join(' '),d.description,d.example_help];
                    return [0,1,2,3].map(index => {
                        const setting = catalog.data.descriptors.find(d => {
                            const values = fields(d);
                            const query = values[index];
                            return query && query.length < 180 && !query.includes('`') && !query.includes('](') &&
                                values.every((v,i) => i === index || !String(v).toLowerCase().includes(query.toLowerCase()));
                        });
                        return [setting.key, fields(setting)[index]];
                    });
                }""",
            ) as List<*>
        for (pair in hits) {
            val (key, text) = pair as List<*>
            page.fill("#query", "  ${text.toString().uppercase()}  ")
            assertThat(page.locator("#entries tr[data-key='$key']")).isVisible()
        }
        page.click("#clear")
    }

    private fun pagedControl() {
        page.evaluate(
            """() => {
                const twin = document.createElement('div');
                twin.className = 'dt-frame';
                twin.id = 'paged-control';
                twin.setAttribute('data-dt-paged', '');
                twin.setAttribute('data-dt-filters', '');
                const view = twin.appendChild(document.createElement('div'));
                view.className = 'dt-viewport';
                const table = view.appendChild(document.createElement('table'));
                table.className = 'ds-table';
                const heading = table.createTHead().insertRow().appendChild(document.createElement('th'));
                heading.textContent = 'Ordinary';
                heading.appendChild(document.createElement('select'));
                table.createTBody().insertRow().insertCell().textContent = 'Example';
                document.querySelector('#inventory').appendChild(twin);
            }""",
        )
        assertThat(page.locator("#paged-control .dt-sort select")).hasCount(1)
        page.evaluate("() => document.querySelector('#paged-control').remove()")
    }

    private fun pollAndMove() {
        page.fill("#query", "redis")
        val matches = page.locator("#entries tr:visible a")
        page.evaluate(
            """() => {
                const first = document.querySelector('#entries tr:not([hidden])');
                const hidden = document.querySelector('#entries tr[hidden]');
                first.after(hidden);
            }""",
        )
        val second = matches.nth(1)
        val first = matches.first()
        first.focus()
        first.press("ArrowDown")
        assertThat(second).isFocused()
        page.focus("#query")
        page.evaluate("() => document.querySelector('#settings .dt-viewport').scrollTop = 100")
        val before = page.locator("#settings .dt-viewport").evaluate("n => n.scrollTop")
        page.waitForResponse({ it.url().endsWith("/status") }) {
            page.evaluate("() => document.dispatchEvent(new Event('visibilitychange'))")
        }
        assertThat(page.locator("#query")).hasValue("redis")
        assertThat(page.locator("#query")).isFocused()
        page.locator("#settings .dt-viewport").evaluate("n => n.scrollTop") shouldBe before
        assertThat(page.locator("#settings .dt-sort")).hasCount(5)
        page.click("#clear")
    }

    private fun checkValueColumn() {
        val valueHeader = page.locator("#settings th").nth(3)
        assertThat(valueHeader).containsText("Value")
        assertThat(valueHeader).not().hasClass(Pattern.compile(".*\\bnum\\b.*"))
        assertThat(valueHeader).not().hasAttribute("data-type", Pattern.compile(".+"))
        assertThat(page.locator("#entries td[data-sort-value]")).hasCount(0)
        val valueFilter = page.locator("#value-filter")
        valueFilter.fill("  14 DAYS  ")
        assertThat(page.locator("#entries tr[data-key='datapipelines.ui.actively-developed-days']")).isVisible()
        assertThat(page.locator("#entries tr[data-key='spring.datasource.url']")).isHidden()
        valueFilter.fill("masked")
        assertThat(page.locator("#entries tr:visible")).hasCount(0)
        valueFilter.fill("source unknown")
        assertThat(page.locator("#entries tr:visible")).hasCount(0)
        page.click("#clear")
        assertThat(valueFilter).hasValue("")
    }

    private fun exerciseHeader() {
        val header = page.locator("#settings th").first()
        val sort = header.locator(".dt-sort")
        val grip = header.locator(".dt-resizer")
        val query = page.locator("#query")
        val before = header.boundingBox()
        sort.click()
        assertThat(header).hasAttribute("aria-sort", "ascending")
        query.fill("redis")
        assertThat(header).hasAttribute("aria-sort", "ascending")
        val category = page.locator("#category")
        category.focus()
        category.press("ArrowDown")
        assertThat(category).isFocused()
        assertThat(page.locator("#settings th").nth(1)).hasAttribute("aria-sort", "none")
        page.click("#clear")
        val box = grip.boundingBox()
        page.mouse().move(box.x + box.width / 2, box.y + box.height / 2)
        page.mouse().down()
        page.mouse().move(box.x + RESIZE_PX, box.y + box.height / 2)
        page.mouse().up()
        check(header.boundingBox().width > before.width) { "Setting width failed to increase" }
        assertThat(header).hasAttribute("aria-sort", "ascending")
        sort.click()
        assertThat(header).hasAttribute("aria-sort", "descending")
        sort.click()
        assertThat(header).hasAttribute("aria-sort", "none")
    }

    private companion object {
        const val RESIZE_PX = 50
    }
}
