package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files

/** Installations that packaged releases made. A case copies the one it needs, so one boot serves several cases. */
internal object RolloutSites {
    /** The first start of the release in which the deployment owns the setting, with 21 as its input. */
    val older: FleetInstallation by lazy {
        prepared("rollout_older", FleetInstallation.pristine) { start(RolloutRelease.OLDER, it, environment = windowInput(21)) }
    }

    /** [older] after the release that takes the setting over, whose first bean is judged here, and a save of 7. */
    val promoted: FleetInstallation by lazy {
        prepared("rollout_promoted", older) { site ->
            val server = start(RolloutRelease.CURRENT, site, environment = windowInput(21))
            server.shouldUse(RolloutRelease.WINDOW, 14)
            site.shouldHold(RolloutRelease.WINDOW, 14, RELEASE_SEED)
            server.savesTarget(site, 7)
            site.shouldHold(RolloutRelease.WINDOW, 7, RELEASE_SEED)
        }
    }

    /** The first start of the release in which the database owns the setting. */
    val current: FleetInstallation by lazy {
        prepared("rollout_current", FleetInstallation.pristine) { start(RolloutRelease.CURRENT, it) }
    }

    /** The first start of the control. */
    val shipped: FleetInstallation by lazy {
        prepared("rollout_shipped", FleetInstallation.pristine) { start(RolloutRelease.SHIPPED, it) }
    }

    /** The first start of the release with a second managed setting. */
    val additive: FleetInstallation by lazy {
        prepared("rollout_additive", FleetInstallation.pristine) { start(RolloutRelease.ADDITIVE, it) }
    }

    /** The baseline that a takeover with an explicit seed leaves. */
    val RELEASE_SEED: JsonNode = parsedJson("""{"value":14,"input_kind":"release_seed","alias":null}""")

    fun windowInput(value: Any): Map<String, String> = mapOf("TEST_WINDOW_DAYS" to "$value")

    private fun prepared(
        name: String,
        source: FleetInstallation,
        work: Rollout.(FleetInstallation) -> Unit,
    ): FleetInstallation =
        source.copy(name).also { site ->
            val directory = Files.createTempDirectory("rollout-site")
            Rollout(directory).use { it.work(site) }
            directory.toFile().deleteRecursively()
        }
}

/** The stored target and baseline of [key], read on a connection of the test. */
internal fun FleetInstallation.shouldHold(
    key: String,
    value: Int,
    origin: JsonNode,
) {
    val (target, baseline) = heldValue(key)
    withClue("$key holds $target from $baseline") {
        target.intValue() shouldBe value
        for (field in listOf("value", "input_kind", "alias")) baseline.path(field) shouldBe origin[field]
    }
}

/** The successful events of [action]. */
internal fun FleetInstallation.auditedEvents(action: String): Int =
    count("SELECT count(*) FROM public.system_config_audit WHERE outcome = 'success' AND action = '$action'")

/** Every installed entry without the time of its row. */
internal fun FleetInstallation.installedEntries(): List<JsonNode> =
    migrator
        .queryForList(
            "SELECT jsonb_build_object('key', key, 'version', version, 'policy', policy, 'release', release_json, " +
                "'descriptor', descriptor_json)::text FROM public.system_config_settings ORDER BY key, version",
            String::class.java,
        ).map { parsedJson(checkNotNull(it)) }

internal fun FleetInstallation.commandInstallation() = CommandInstallation(UpgradeInstallation(database))

/** One accepted save of [value] at the present head, through the route the editor uses, until this server itself uses it. */
internal fun FleetServer.savesTarget(
    site: FleetInstallation,
    value: Int,
    key: String = RolloutRelease.WINDOW,
): JsonNode {
    val base = site.head()
    val answer = ConfigurationApiClient(this).save(ConfigurationApiClient.window(value, key), listOf(ConfigurationApiClient.tag(base)))
    withClue(answer.body()) { answer.statusCode() shouldBe 200 }
    val saved = base.copy(revision = base.revision + 1)
    site.head() shouldBe saved
    awaitApplied(saved)
    return answer.answerJson["data"]
}

/** Waits until this server serves [head] in one piece. */
internal fun FleetServer.awaitApplied(head: ConfigurationHead) =
    FleetServer.awaitTrue("$head in this server's own row") {
        rowNow().let { it["generation"].textValue() == head.generation.toString() && it["applied_revision"].asLong() == head.revision }
    }

/** Every page counts the drafts of [days] days, nothing else moved and the server says that it uses [days]. */
internal fun FleetServer.shouldChart(days: Int) {
    active() shouldBe setOf(FleetInstallation.AGES.count { it <= days })
    shouldUse(ActivitySetting.KEY, days)
}

/** This server proved that its primary holds another history. Only the two probes pass. */
internal fun FleetServer.shouldBeFenced(client: ConfigurationHelpMcp) {
    val api = ConfigurationApiClient(this)
    ready() shouldBe 503
    health()["status"].textValue() shouldBe "UP"
    val paths = listOf("/", "/login", "/info", "/css/app.css", "/docs/configuration", "/overview/pipelines", "/api/v1/pipelines")
    for (path in paths + ConfigurationApiClient.ROUTES.filter { it.first == "GET" }.map { "${ConfigurationApiClient.BASE}/${it.second}" }) {
        for (cookie in listOf(FleetServer.session, null)) {
            withClue("$path signed in: ${cookie != null}") {
                api.send(ConfigurationCall("GET", path, cookie = cookie, origin = null)).shouldBeTheLatch(path)
            }
        }
    }
    client.invoke("tools/list", emptyMap()).shouldBeTheLatch("/mcp")
    client.invoke("resources/list", emptyMap()).shouldBeTheLatch("/mcp")
    ConfigurationHelpMcp(origin, null).invoke("tools/list", emptyMap()).shouldBeTheLatch("/mcp")
}

/** Waits until this server refuses its public manual, which a server that merely lost its primary still shows. */
internal fun FleetServer.awaitFenced(client: ConfigurationHelpMcp) {
    FleetServer.awaitTrue("the fence of this server") { get("/docs/configuration", null).statusCode() == 503 }
    shouldBeFenced(client)
}

/**
 * What [release] serves is what its own build exported without a database: the manual as Markdown and as a page, the searchable
 * reference, the resource and every part of it.
 */
internal fun FleetServer.shouldEqualExportsOf(
    release: RolloutRelease,
    mcp: ConfigurationHelpMcp,
) {
    fun exported(path: String) = Files.readString(release.export(path))

    fun article(html: String) = html.substringAfter("<article class=\"doc-body\">", "").substringBefore("</article>")
    val pairs =
        listOf(
            "Markdown" to (exported("website/docs/configuration.md") to ConfigurationHelpRoute("/docs/configuration.md").verify(origin)),
            "page" to
                (
                    article(exported("website/docs/configuration/index.html")) to
                        article(ConfigurationHelpRoute("/docs/configuration").verify(origin))
                ),
            "reference" to (exported("website/llms-full.txt") to ConfigurationHelpRoute("/llms-full.txt").verify(origin)),
            "resource" to (exported("skill-docs/core-configuration.md") to mcp.resource()),
        )
    for ((surface, both) in pairs) {
        withClue("$surface of ${release.name}") {
            (both.first.isNotBlank() && both.first == both.second) shouldBe true
        }
    }
    mcp.shouldDefineAllOf(release)
}

/** Every setting of [release] with all its definition lines, across the parts that an agent reads one after another. */
private fun ConfigurationHelpMcp.shouldDefineAllOf(release: RolloutRelease) {
    val reference = settingEntries(listOf(Files.readString(release.export("skill-docs/core-configuration.md"))))
    val parts = settingEntries(parts().map { it["markdown"].textValue() })
    parts.keys shouldBe reference.keys
    for ((key, lines) in reference) withClue(key) { parts[key] shouldBe lines }
}

/**
 * A server of [own] beside [newer] keeps its own manual and adds the definition of [key], which its layout has no place for, at
 * the end. An agent finds that key among the others, as [newer] exports it.
 */
internal fun FleetServer.shouldTeachBeyondItsLayout(
    own: RolloutRelease,
    newer: RolloutRelease,
    key: String,
    mcp: ConfigurationHelpMcp,
) {
    mcp.shouldDefineAllOf(newer)
    val served = ConfigurationHelpRoute("/docs/configuration.md").verify(origin)
    val (manual, added) = served.split("\n## Additional installed settings\n").also { it.size shouldBe 2 }
    (manual.trimEnd() == Files.readString(own.export("website/docs/configuration.md")).trimEnd()) shouldBe true
    val item = Files.readString(newer.export("website/docs/configuration.md")).lines().single { it.startsWith("- `$key`: for example") }
    added.lines().filter { it.startsWith("### ") || it.startsWith("- ") } shouldBe listOf("### `$key`", item)
    val definition = settingEntries(listOf(Files.readString(newer.export("skill-docs/core-configuration.md")))).getValue(key)
    val rows =
        added
            .lines()
            .filter { it.startsWith("| ") }
            .drop(1)
            .map { it.removePrefix("| ").removeSuffix(" |").split(" | ", limit = 2) }
    rows.map { (field, value) -> "- $field: $value" } shouldBe definition
    val described = definition.single { it.startsWith(DESCRIPTION) }.removePrefix(DESCRIPTION)
    for (path in listOf("/docs/configuration", "/llms-full.txt")) {
        withClue(path) { ConfigurationHelpRoute(path).verify(origin) shouldContain described }
    }
}

/** The definition lines of each setting in the reference that agents read, by key. */
internal fun settingEntries(parts: List<String>): Map<String, List<String>> =
    parts
        .flatMap { it.split("\n### ").drop(1) }
        .associate { chunk -> chunk.substringBefore('\n').trim('`') to chunk.lines().filter { it.startsWith("- ") } }

/** [text] is in every refreshed variant, its discovery stays title-only and [former] is gone everywhere. */
internal fun ConfigurationHelpReaders.shouldRefresh(
    text: String,
    former: String,
) {
    shouldShow(text, former)
    for (route in ConfigurationHelpRoute.installed) {
        withClue("${route.path} ${route.accept}") {
            val before = proxy.originRequests(route.path, route.accept)
            repeat(2) { route.verify(proxy.uri) shouldContain text }
            proxy.originRequests(route.path, route.accept) shouldBe before + 2
        }
    }
    for (route in ConfigurationHelpRoute.fixed) {
        withClue("${route.path} ${route.accept}") {
            repeat(2) { route.verify(proxy.uri) shouldNotContain text }
            proxy.originRequests(route.path, route.accept) shouldBe 1
        }
    }
}

/** The example sentences of the rehearsal setting, as its releases state them. */
internal object RolloutHelp {
    const val FORMER = "A draft edited 10 days ago drops out with a 7-day window."
    const val CHANGED = "A draft edited 5 days ago drops out with a 3-day window."
}

private const val DESCRIPTION = "- description: "

/** Not a configuration table, and not one of the two in which every server start records its login directory (#1337). */
internal fun isApartFromStarts(table: String): Boolean =
    !table.startsWith("system_config") && table !in setOf("auth_directory_audit", "auth_directory_readiness")
