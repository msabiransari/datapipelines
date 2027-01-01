package co.datapipelines.integration

import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.SettingsProjection
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.text.html.HTMLEditorKit
import javax.swing.text.html.parser.ParserDelegator

internal fun FleetInstallation.heldValue(key: String): Pair<JsonNode, JsonNode> =
    migrator
        .query(
            """
            SELECT r.values_json::text, r.origins_json::text
            FROM public.system_config_revisions r JOIN public.system_config_state s
              ON r.generation = s.generation AND r.revision = s.head_revision
            """.trimIndent(),
        ) { row, _ -> parsedJson(row.getString(1)).path(key) to parsedJson(row.getString(2)).path(key) }
        .single()

internal fun FleetServer.readinessWithUnsupportedKey(key: String) {
    ready() shouldBe 200
    val reports = ownSetting(key)
    reports.path("reason_code").asText() shouldBe "unsupported_key"
    reports.path("actual").isNull shouldBe true
}

internal fun seedLegacy(
    proxy: ConfigurationCachingProxy,
    routes: List<ConfigurationHelpRoute>,
) {
    routes.forEach { route ->
        proxy.seed(route.path, route.accept, ConfigurationHelpRoute.SHORT, legacyBody(route))
        legacyHit(proxy, route)
    }
}

internal fun legacyHit(
    proxy: ConfigurationCachingProxy,
    route: ConfigurationHelpRoute,
) {
    route.copy(policy = ConfigurationHelpRoute.SHORT).verify(proxy.uri) shouldBe legacyBody(route)
    proxy.originRequests(route.path, route.accept) shouldBe 0
}

private fun legacyBody(route: ConfigurationHelpRoute) = "Legacy setting definition for ${route.path} at ${route.accept}."

internal fun assertFresh(
    proxy: ConfigurationCachingProxy,
    route: ConfigurationHelpRoute,
) {
    repeat(2) { index ->
        route.verify(proxy.uri) shouldContain FleetHelpRelease.HELP_TEXT
        proxy.originRequests(route.path, route.accept) shouldBe (index + 1).toLong()
    }
}

internal fun assertPublicDefault(
    server: FleetServer,
    mcp: ConfigurationHelpMcp,
    value: Int,
) {
    val key = FleetHelpRelease.DEFAULT_KEY
    val markdown = ConfigurationHelpRoute("/docs/configuration.md").verify(server.origin)
    val row = markdown.substringAfter("### `$key`").lineSequence().single { it.startsWith("| default |") }
    row shouldBe "| default | `$value` |"
    val html = ConfigurationHelpRoute("/docs/configuration").verify(server.origin)
    check(html.substringAfter(key).contains("<code>$value</code>"))
    val setting = entries(mcp.parts().map { it.path("markdown").asText() }).getValue(key)
    setting.lineSequence().single { it.startsWith("- default: ") } shouldBe "- default: `$value`"
}

internal fun assertConfigurationExportParity(
    server: FleetServer,
    mcp: ConfigurationHelpMcp,
) {
    val fields = SettingsProjection.of(SettingsCatalogLoader.loadPackagedReference())
    val servedMarkdown = ConfigurationHelpRoute("/docs/configuration.md").verify(server.origin)
    val servedReference = mcp.resource()
    val offlineWeb = Path.of(requireNotNull(System.getProperty("dp.configuration.websiteReference")))
    val offlineSkill = Path.of(requireNotNull(System.getProperty("dp.configuration.skillReference")))
    equalDocumentation("website Markdown", Files.readString(offlineWeb), servedMarkdown)
    val html = ConfigurationHelpRoute("/docs/configuration").verify(server.origin)
    val exportedHtml = Files.readString(offlineWeb.parent.resolve("configuration/index.html"))
    equalDocumentation("website HTML article", documentArticle(exportedHtml), documentArticle(html))
    val exportedReference = Files.readString(offlineSkill)
    equalDocumentation("MCP resource", exportedReference, servedReference)
    val parts = mcp.parts()
    val servedEntries = entries(parts.map { it.path("markdown").asText() })
    val exportedEntries = entries(listOf(exportedReference))
    servedEntries.keys.toList() shouldBe fields.map { it.getValue("key") }
    parts.forEach { part -> check(part.path("markdown").asText().length <= 24_000) }
    check(parts.size > mcp.discovery().path("sections").size()) { "The release never exercised a budget continuation." }
    fields.forEach { descriptor ->
        val key = descriptor.getValue("key").toString()
        val entry = servedEntries.getValue(key)
        withClue(key) {
            val displayed = entry.lineSequence().filter { it.startsWith("- ") }.toList()
            val names = displayed.map { it.removePrefix("- ").substringBefore(": ") }
            names shouldBe descriptor.keys.filterNot { it == "key" }
            displayed shouldBe
                exportedEntries
                    .getValue(key)
                    .lineSequence()
                    .filter { it.startsWith("- ") }
                    .toList()
            entry shouldContain "- example_help: "
            entry shouldContain "- default: "
        }
    }
}

private fun documentArticle(html: String): String {
    val start = """<article class="doc-body">"""
    check(start in html)
    return html.substringAfter(start).substringBefore("</article>")
}

private fun equalDocumentation(
    surface: String,
    expected: String,
    actual: String,
) {
    if (expected == actual) return
    val pair =
        expected
            .lineSequence()
            .zip(actual.lineSequence())
            .withIndex()
            .firstOrNull { it.value.first != it.value.second }
    error("$surface parity failed at ${pair?.index?.plus(1)}. Offline: ${pair?.value?.first}\nServed: ${pair?.value?.second}")
}

private fun entries(parts: List<String>): Map<String, String> {
    val result = linkedMapOf<String, String>()
    parts.forEach { part ->
        part.split("\n### ").drop(1).forEach { chunk ->
            val key = chunk.substringBefore('\n').trim('`')
            check(result.put(key, chunk) == null) { "Repeated configuration entry for $key." }
        }
    }
    return result
}

internal fun assertOnlyPublicSettings(
    server: FleetServer,
    site: FleetInstallation,
) {
    val key = FleetHelpRelease.PUBLIC_KEY
    val literal = FleetHelpRelease.PUBLIC_EXAMPLE
    val privateValue = FleetHelpRelease.PRIVATE_VALUE
    val placement = SettingsCatalogLoader.loadPackagedReference().reference.single { key in it.keys }
    site.heldValue(FleetHelpRelease.PRIVATE_KEY).first.asText() shouldBe privateValue
    server.ask("private-help-value-bound").path("matches").asBoolean() shouldBe true
    for (authenticated in listOf(false, true)) {
        val html = ConfigurationHelpRoute("/docs/configuration", authenticated = authenticated).verify(server.origin)
        html shouldNotContain privateValue
        val probe = parseHelpProbe(html)
        check(probe.code.any { it == literal }) { "The public example is missing or changed in the DOM." }
        probe.rowCellCounts shouldBe listOf(placement.columns.size)
        probe.probeLinks shouldBe listOf("/docs/deployment")
        probe.code.count { it == "left|right" } shouldBe 1
        probe.executable shouldBe false
    }
    for (path in listOf("/docs/configuration.md", "/llms-full.txt")) {
        val markdown = ConfigurationHelpRoute(path).verify(server.origin)
        markdown shouldContain "`$literal`"
        markdown shouldContain "`left\\|right` and [the deployment guide](/docs/deployment.md)"
        markdown shouldNotContain privateValue
    }
    val mcp = ConfigurationHelpMcp(server.origin, ConfigurationHelpMcp.mint(server))
    val parts = mcp.parts()
    parts.forEach { it.toString() shouldNotContain privateValue }
    val docs = entries(parts.map { it.path("markdown").asText() })
    docs.getValue(key) shouldContain "- example: `$literal`"
    docs.getValue(key) shouldContain "`left|right` and [the deployment guide](https://datapipelines.co/docs/deployment)"
    docs.getValue(FleetHelpRelease.ENUM_KEY) shouldContain "`` literal`choice ``"
    mcp.resource() shouldNotContain privateValue
    mcp.discovery().toString() shouldNotContain privateValue
    assertNoLiveInputInArtifacts(server, privateValue)
    ConfigurationHelpMcp.confinedKey(server).shouldRefuseConfinedKey()
    val denied = ConfigurationHelpMcp(server.origin, null)
    denied
        .invoke("tools/call", mapOf("name" to "docs_get", "arguments" to mapOf("name" to ConfigurationHelpMcp.NAME)))
        .statusCode() shouldBe 401
    denied.invoke("resources/read", mapOf("uri" to ConfigurationHelpMcp.RESOURCE)).statusCode() shouldBe 401
}

private fun assertNoLiveInputInArtifacts(
    server: FleetServer,
    privateValue: String,
) {
    val routes = ConfigurationHelpRoute.fixed + ConfigurationHelpRoute.installed + ConfigurationHelpRoute.rejects
    routes.forEach { it.verify(server.origin) shouldNotContain privateValue }
    for (path in listOf("/health", "/ready")) {
        val response = server.get(path, null)
        response.statusCode() shouldBe 200
        response.body() shouldNotContain privateValue
    }
    val website = Path.of(requireNotNull(System.getProperty("dp.configuration.websiteReference")))
    val skill = Path.of(requireNotNull(System.getProperty("dp.configuration.skillReference")))
    val outputs = listOf(website, website.parent.resolve("configuration/index.html"), website.parent.parent.resolve("llms-full.txt"), skill)
    for (export in outputs) {
        check(!Files.readString(export).contains(privateValue)) { "The offline output contained an installation value." }
    }
    val marker = FleetHelpRelease.DEPLOYMENT_MARKER_VALUE
    routes.forEach { it.verify(server.origin) shouldNotContain marker }
    val adminApi = ConfigurationApiClient(server)
    for (route in listOf("catalog", "values", "status", "history", "history/1")) {
        val answer = adminApi.get(route)
        answer.statusCode() shouldBe 200
        answer.body() shouldNotContain marker
        if (route == "status") {
            val running = answer.answerJson["data"]["running_values"]
            running[FleetHelpRelease.DEPLOYMENT_MARKER_KEY]["state"].textValue() shouldBe "masked"
            running[FleetHelpRelease.PRIVATE_KEY]["state"].textValue() shouldBe "masked"
        }
    }
    server.logs() shouldNotContain privateValue
    server.logs() shouldNotContain marker
}

private data class HelpProbe(
    val code: List<String>,
    val rowCellCounts: List<Int>,
    val probeLinks: List<String>,
    val executable: Boolean,
)

private fun parseHelpProbe(html: String): HelpProbe {
    val parser = HelpProbeParser()
    ParserDelegator().parse(html.reader(), parser, true)
    return parser.result()
}

/** Collects node text and link attributes from the parsed DOM events, including the containing row's cell count. */
private class HelpProbeParser : HTMLEditorKit.ParserCallback() {
    private val code = mutableListOf<String>()
    private val counts = mutableListOf<Int>()
    private val links = mutableListOf<String>()
    private var codeText: StringBuilder? = null
    private var href: String? = null
    private var row: MutableList<String>? = null
    private var cell: StringBuilder? = null
    private var executable = false

    override fun handleStartTag(
        tag: javax.swing.text.html.HTML.Tag,
        attributes: javax.swing.text.MutableAttributeSet,
        pos: Int,
    ) {
        when (tag.toString()) {
            "a" -> href = attributes.getAttribute(javax.swing.text.html.HTML.Attribute.HREF)?.toString()
            "code" -> codeText = StringBuilder()
            "tr" -> row = mutableListOf()
            "td" -> cell = StringBuilder()
        }
    }

    override fun handleText(
        data: CharArray,
        pos: Int,
    ) {
        val text = String(data)
        codeText?.append(text)
        cell?.append(text)
        if (text == "the deployment guide") href?.let(links::add)
    }

    override fun handleEndTag(
        tag: javax.swing.text.html.HTML.Tag,
        pos: Int,
    ) {
        when (tag.toString()) {
            "a" -> {
                href = null
            }

            "code" -> {
                codeText?.let { code += it.toString() }
                codeText = null
            }

            "td" -> {
                cell?.let { row?.add(it.toString()) }
                cell = null
            }

            "tr" -> {
                row?.takeIf { FleetHelpRelease.PUBLIC_KEY in it }?.let { counts += it.size }
                row = null
            }
        }
    }

    override fun handleComment(
        data: CharArray,
        pos: Int,
    ) {
        if (String(data).trim() == "example_probe") executable = true
    }

    fun result(): HelpProbe = HelpProbe(code, counts, links, executable)
}
