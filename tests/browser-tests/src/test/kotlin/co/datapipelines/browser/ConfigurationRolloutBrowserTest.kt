package co.datapipelines.browser

import co.datapipelines.browser.ConfigurationEditorPage.Companion.ACTIVITY
import co.datapipelines.browser.ConfigurationEditorPage.Companion.FAMILIES
import co.datapipelines.browser.ConfigurationEditorPage.Companion.WINDOW_METRIC
import co.datapipelines.integration.ConfigurationCachingProxy
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Two packaged servers of one installation in Chromium, each behind its own caching proxy (#1367). The second one uses another
 * broker, so only its own timer tells it about a change, and the case asks it for nothing until the database shows its report.
 */
class ConfigurationRolloutBrowserTest {
    @Test
    fun firstChartOnBoth() {
        ConfigurationEditorHost().use { host ->
            val first = host.start().packaged(release("shipped"))
            val second = host.packaged(release("shipped"), hints = false)
            val editor = host.editor(first.uri.toString())
            val reader = host.person(second.uri.toString())
            host.seedOverview()
            val pages = mapOf(first to editor, second to ConfigurationEditorPage(reader.page, second.uri.toString()))
            val before = pages.mapValues { (_, page) -> page.overview() }
            before[first] shouldBe before[second]
            val drafts = host.recentDrafts(reader.id, 14)
            drafts shouldBe FAMILIES.associateWith { 2 }
            before.getValue(second).mapValues { (_, counts) -> counts[WINDOW_METRIC] } shouldBe drafts.mapValues { "${it.value}" }
            editor.previews("7")

            reader.page.navigate("about:blank")
            val asked = pages.mapValues { (_, page) -> mutableListOf<String>().also { log -> page.page.onRequest { log += it.url() } } }
            val served = pages.keys.associateWith(::charts)
            editor.saves(2)
            awaitReports(editor, servers = 2, revision = 2, ACTIVITY, value = 7)
            val others = instances(editor).map { it["boot_id"].asString } - editor.servingBoot()
            for ((server, log) in asked) {
                log.filter { "/overview/" in it }.shouldBeEmpty()
                charts(server) shouldBe served[server]
            }
            asked.getValue(second).shouldBeEmpty()

            val now = host.recentDrafts(reader.id, 7)
            now shouldBe FAMILIES.associateWith { 1 }
            for ((server, page) in pages) {
                if (server == second) reader.page.navigate(second.uri.resolve(QUIET_PAGE).toString())
                page.overview() shouldBe
                    before.getValue(server).mapValues { (family, counts) -> counts + (WINDOW_METRIC to "${now[family]}") }
                charts(server) shouldBe served.getValue(server).mapValues { it.value + 1 }
                val boot = if (server == second) others.single() else editor.servingBoot()
                val shown = now.values.toSet().single()
                println("event=rollout.order boot=$boot overview_since_save=0 applied_revision=2 first_overview=$shown")
            }
            observed("firstChartOnBoth", "shipped", listOf(editor))
        }
    }

    @Test
    fun browserHelp() {
        ConfigurationEditorHost().use { host ->
            val canary = mapOf("TEST_WINDOW_DAYS" to CANARY)
            val first = host.start().packaged(release("value"))
            val second = host.packaged(release("value"), canary, hints = false)
            val editors = listOf(first, second).associateWith { host.editor(it.uri.toString()) }
            val boots = editors.values.map { it.servingBoot() }
            boots.first() shouldNotBe boots.last()
            for ((server, editor) in editors) {
                editor.shouldTeach(server, "value", FORMER, CHANGED)
                editor.page.navigate("about:blank")
            }
            val targets = host.savedTargets(WINDOW)

            val starter = host.editor(host.packaged(release("help"), canary).uri.toString())
            awaitReports(starter, servers = 3, revision = targets.size + 1, WINDOW, value = 14)
            for ((server, editor) in editors) {
                editor.open()
                editor.shouldTeach(server, "help", CHANGED, FORMER)
                editor.servingBoot() shouldBe boots[editors.values.indexOf(editor)]
                editor.shouldKeepPrivate()
            }
            starter.shouldKeepPrivate()
            observed("browserHelp", "value,help", editors.values + starter)
            host.savedTargets(WINDOW).let { now ->
                now.size shouldBe targets.size + 1
                now.distinct() shouldBe listOf("14")
            }
        }
    }

    /** Every form entry equals this server's public reference, which is the export of the same build, byte for byte. */
    private fun ConfigurationEditorPage.shouldTeach(
        server: ConfigurationCachingProxy,
        release: String,
        text: String,
        former: String,
    ) {
        withClue("$release at ${server.uri.port}") {
            assertThat(card(WINDOW)).containsText(text)
            assertThat(card(WINDOW)).not().containsText(former)
            assertThat(card(WINDOW).locator("input")).hasValue("14")
            ConfigurationEditorHelpChecks.agree(this)
            val installed =
                server.uri
                    .resolve("/skill/core-configuration.md")
                    .toURL()
                    .readText()
            installed shouldContain text
            installed shouldNotContain former
            val exported = Files.readString(releases().resolve("$release/skill-docs/core-configuration.md"))
            (installed == exported) shouldBe true
        }
    }

    private fun ConfigurationEditorPage.shouldKeepPrivate() {
        val seen = listOf(page.content(), page.evaluate(ConfigurationEditorPage.STORES).toString(), page.url()) + READS.map(::api)
        for (text in seen) (CANARY in text) shouldBe false
    }

    /** Waits until [servers] rows, read at [editor]'s own server alone, stand at [revision] and say they use [value] for [key]. */
    private fun awaitReports(
        editor: ConfigurationEditorPage,
        servers: Int,
        revision: Int,
        key: String,
        value: Int,
    ) {
        val deadline = System.nanoTime() + FLEET_NANOS
        while (System.nanoTime() < deadline) {
            val rows = instances(editor)
            if (rows.size == servers && rows.all { it.stands(revision, key, value) }) return
            Thread.sleep(PAUSE)
        }
        error("The servers did not report revision $revision")
    }

    /** The servers of the installation, as the status answer of [editor]'s own server lists them. */
    private fun instances(editor: ConfigurationEditorPage): List<JsonObject> =
        JsonParser
            .parseString(editor.api("status"))
            .asJsonObject["data"]
            .asJsonObject["instances"]
            .asJsonArray
            .map { it.asJsonObject }

    private fun JsonObject.stands(
        revision: Int,
        key: String,
        value: Int,
    ): Boolean {
        val setting = this["settings"].asJsonObject[key].asJsonObject
        val current = !this["applied_revision"].isJsonNull && this["applied_revision"].asInt == revision
        return current && setting["status"].asString == "applied" && setting["actual"].asInt == value
    }

    /** Says which boots took part and how many others each of [editors] saw through its own server. */
    private fun observed(
        case: String,
        releases: String,
        editors: Collection<ConfigurationEditorPage>,
    ) {
        val boots = mutableSetOf<String>()
        var seen = 0
        for (editor in editors) {
            val rows = instances(editor)
            boots += rows.map { it["boot_id"].asString }
            seen += rows.size - 1
        }
        boots.forEach { println("event=rollout.boot case=$case boot=$it") }
        println("event=rollout.case name=$case releases=$releases boots=${boots.size} seen=$seen")
    }

    /** How often each overview page of this server's own process was asked for by script. */
    private fun charts(server: ConfigurationCachingProxy): Map<String, Long> =
        FAMILIES.associateWith { server.originRequests("/overview/$it", "*/*") }

    private fun releases(): Path = Path.of(requireNotNull(System.getProperty("dp.rollout.releases")))

    private fun release(name: String): Path = releases().resolve("$name/$name.jar")

    private companion object {
        const val WINDOW = "test.window-days"
        const val FORMER = "A draft edited 10 days ago drops out with a 7-day window."
        const val CHANGED = "A draft edited 5 days ago drops out with a 3-day window."
        const val CANARY = "rollout-private-canary-4c1e"
        const val QUIET_PAGE = "/docs/configuration"
        const val PAUSE = 250L
        const val FLEET_NANOS = 90_000_000_000L
        val READS = listOf("catalog", "values", "status", "history")
    }
}
