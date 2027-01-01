package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationHelpRoute.Companion.installed
import co.datapipelines.integration.FleetHelpRelease.Companion.ADDED_KEY
import co.datapipelines.integration.FleetHelpRelease.Companion.ADDITIVE_TEXT
import co.datapipelines.integration.FleetHelpRelease.Companion.DEFAULT_KEY
import co.datapipelines.integration.FleetHelpRelease.Companion.HELP_TEXT
import co.datapipelines.integration.FleetHelpRelease.Companion.NEW_DEFAULT
import co.datapipelines.integration.FleetHelpRelease.Companion.NEXT_HELP_TEXT
import co.datapipelines.integration.FleetHelpRelease.Companion.OLD_DEFAULT
import co.datapipelines.integration.FleetHelpRelease.Companion.OLD_HELP_TEXT
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

/** Real child servers, isolated installations, and actual HTTP/MCP readers after live definition changes. */
class ConfigurationHelpIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun helpOnlyHint() {
        fleet("help_hint") { site ->
            twoReaders(site) { a, b ->
                val originalHead = site.head()
                val saved = site.heldValue(ActivitySetting.KEY)
                val before = listOf(a.server.identity(), b.server.identity())
                listOf(a, b).forEach { it.shouldShow(OLD_HELP_TEXT) }
                val hints = listOf(a.server.reads("HINT"), b.server.reads("HINT"))
                val subscriptions = listOf(a.server.reads("SUBSCRIBED"), b.server.reads("SUBSCRIBED"))
                install(site, FleetHelpRelease.HELP)
                site.head().generation shouldBe originalHead.generation
                site.head().revision shouldBe 2
                listOf(a, b).forEachIndexed { index, peer ->
                    peer.server.awaitState("normal", 2).shouldServe(2, 14)
                    (peer.server.reads("HINT") > hints[index]) shouldBe true
                    peer.server.reads("SUBSCRIBED") shouldBe subscriptions[index]
                    peer.server.reads("TICK") shouldBe 0
                    peer.server.identity() shouldBe before[index]
                    peer.server.ready() shouldBe 200
                    peer.server
                        .ownSetting()
                        .path("actual")
                        .asInt() shouldBe 14
                    peer.shouldShow(HELP_TEXT, OLD_HELP_TEXT)
                }
                site.heldValue(ActivitySetting.KEY) shouldBe saved
                println("helpOnlyHint peers=$before committed=${site.head()} targetAndBaseline=$saved")
            }
        }
    }

    @Test
    fun missedHelpHint() {
        fleet("help_missed") { site ->
            val timers =
                mapOf(
                    "datapipelines.configuration.reconcile-seconds" to "4",
                    "datapipelines.configuration.expiry-seconds" to "12",
                )
            twoReaders(site, timers) { a, b ->
                listOf(a, b).forEach { it.shouldShow(OLD_HELP_TEXT) }
                val before = listOf(a.server.identity(), b.server.identity())
                val saved = site.heldValue(ActivitySetting.KEY)
                val bHint = b.server.reads("HINT")
                val bTimer = b.server.reads("TICK")
                val bSubscriptions = b.server.reads("SUBSCRIBED")
                val aHint = a.server.reads("HINT")
                b.server
                    .ask("stop-help-subscription")
                    .path("running")
                    .asBoolean() shouldBe false
                val starter = launch(site, listOf(FleetHelpRelease.HELP.option))
                FleetServer.awaitTrue("committed installed help") { site.head().revision == 2L }
                val observedCommit = Instant.now()
                a.server.awaitState("normal", 2).shouldServe(2, 14)
                FleetServer.awaitTrue("B's timer applied revision 2", seconds = 8) {
                    b.server
                        .state()
                        .path("revision")
                        .asLong() == 2L
                }
                val converged = Duration.between(observedCommit, Instant.now())
                check(converged < Duration.ofSeconds(8)) { "B converged after $converged." }
                starter.awaitReady()
                (a.server.reads("HINT") > aHint) shouldBe true
                (b.server.reads("TICK") > bTimer) shouldBe true
                b.server.reads("HINT") shouldBe bHint
                b.server.reads("SUBSCRIBED") shouldBe bSubscriptions
                site.heldValue(ActivitySetting.KEY) shouldBe saved
                println("missedHelpHint peers=$before timerConvergence=$converged commit=${site.head()}")
                listOf(a, b).forEachIndexed { index, peer ->
                    peer.server.identity() shouldBe before[index]
                    peer.server.ready() shouldBe 200
                    peer.server
                        .ownSetting()
                        .path("actual")
                        .asInt() shouldBe 14
                    peer.shouldShow(HELP_TEXT, OLD_HELP_TEXT)
                }
            }
        }
    }

    @Test
    fun atomicHelpViews() {
        fleet("help_atomic") { site ->
            val firstStartFailure = FleetInstallation.pristine.copy("help_first_failure")
            val failed = launch(firstStartFailure, listOf(FleetHelpRelease.FIRST.option, "fail-first-documents"))
            failed.awaitExit() shouldNotBe 0
            failed.listening shouldBe false

            val peer = start(site, helpFirst)
            ConfigurationHelpReaders(peer, ConfigurationHelpMcp.mint(peer)).use { reads ->
                reads.shouldShow(OLD_HELP_TEXT)
                val boot = peer.identity()
                val confined = ConfigurationHelpMcp.confinedKey(peer)
                assertHeldReads(site, reads)
                reads.shouldShow(HELP_TEXT, OLD_HELP_TEXT)
                val manual = ConfigurationHelpRoute("/docs/configuration.md")
                val beforeWebsite = manual.verify(peer.origin)
                val beforeResource = reads.mcp.resource()
                peer.ask("fail prepare-documents")
                install(site, FleetHelpRelease.NEXT_HELP)
                site.head().revision shouldBe 3
                peer.shouldBeDegraded("bind_failed", 2, 14)
                FleetServer.awaitTrue("report for failed document preparation") { peer.ownRow().path("attempted_revision").asLong() == 3L }
                reads.shouldShow(HELP_TEXT, NEXT_HELP_TEXT)
                (manual.verify(peer.origin) == beforeWebsite) shouldBe true
                (reads.mcp.resource() == beforeResource) shouldBe true
                confined.shouldRefuseConfinedKey()
                val anonymous = ConfigurationHelpMcp(peer.origin, null)
                anonymous.invoke("resources/read", mapOf("uri" to ConfigurationHelpMcp.RESOURCE)).statusCode() shouldBe 401

                peer.ask("pass prepare-documents")
                peer.ask("tick")
                peer.awaitState("normal", 3).shouldServe(3, 14)
                peer.ownRow().path("applied_revision").asLong() shouldBe 3L
                peer.ready() shouldBe 200
                peer.identity() shouldBe boot
                reads.shouldShow(NEXT_HELP_TEXT, HELP_TEXT)
                FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION.inflict(site)
                peer.ask("tick")
                peer.shouldBeLatched("generation_changed")
                for (route in installed + ConfigurationHelpRoute.indexes) {
                    route.copy(status = 503, policy = "no-store").verify(peer.origin) shouldNotContain NEXT_HELP_TEXT
                }
                val request = mapOf("name" to "docs_get", "arguments" to mapOf("name" to ConfigurationHelpMcp.NAME))
                val refused = reads.mcp.invoke("tools/call", request)
                refused.statusCode() shouldBe 503
                refused.headers().firstValue("Cache-Control").orElse("") shouldBe "no-store"
                parsedJson(refused.body()).path("error").path("code").asText() shouldBe "configuration.unavailable"
                refused.body() shouldNotContain NEXT_HELP_TEXT
                val resource = reads.mcp.invoke("resources/read", mapOf("uri" to ConfigurationHelpMcp.RESOURCE))
                resource.statusCode() shouldBe 503
                resource.headers().firstValue("Cache-Control").orElse("") shouldBe "no-store"
                parsedJson(resource.body()).path("error").path("code").asText() shouldBe "configuration.unavailable"
                resource.body() shouldNotContain NEXT_HELP_TEXT
                val listing = reads.mcp.invoke("resources/list", emptyMap())
                listing.statusCode() shouldBe 503
                listing.headers().firstValue("Cache-Control").orElse("") shouldBe "no-store"
                parsedJson(listing.body()).path("error").path("code").asText() shouldBe "configuration.unavailable"
                listing.body() shouldNotContain NEXT_HELP_TEXT
            }
        }
    }

    private fun Fleet.assertHeldReads(
        site: FleetInstallation,
        readers: ConfigurationHelpReaders,
    ) {
        val peer = readers.server
        val route = ConfigurationHelpRoute("/docs/configuration.md")
        peer.ask("hold web-help")
        peer.ask("hold mcp-help")
        val oldWeb = CompletableFuture.supplyAsync { route.verify(peer.origin) }
        peer.awaitHeld("web-help")
        val args = mapOf("name" to ConfigurationHelpMcp.NAME, "section" to "fixture-editing")
        val oldMcp =
            CompletableFuture.supplyAsync {
                readers.mcp
                    .tool("docs_get", args)
                    .path("markdown")
                    .asText()
            }
        peer.awaitHeld("mcp-help")
        try {
            install(site, FleetHelpRelease.HELP)
            peer.awaitState("normal", 2).shouldServe(2, 14)
            route.verify(peer.origin) shouldContain HELP_TEXT
            readers.mcp
                .tool("docs_get", args)
                .path("markdown")
                .asText() shouldContain HELP_TEXT
        } finally {
            peer.ask("release web-help")
            peer.ask("release mcp-help")
        }
        oldWeb.join() shouldContain OLD_HELP_TEXT
        oldMcp.join() shouldContain OLD_HELP_TEXT
    }

    @Test
    fun additiveHelp() {
        fleet("help_additive") { site ->
            twoReaders(site) { a, b ->
                val boots = listOf(a.server.identity(), b.server.identity())
                listOf(a, b).forEach { it.shouldShow(OLD_HELP_TEXT) }
                install(site, FleetHelpRelease.ADDITIVE)
                site.heldValue(ADDED_KEY).first.asInt() shouldBe FleetHelpRelease.ADDITIVE_SEED
                listOf(a, b).forEachIndexed { index, peer ->
                    peer.server.awaitState("normal", 2).shouldServe(2, 14)
                    peer.server.readinessWithUnsupportedKey(ADDED_KEY)
                    peer.server.identity() shouldBe boots[index]
                    peer.shouldShow(ADDITIVE_TEXT)
                    val html = ConfigurationHelpRoute("/docs/configuration").verify(peer.server.origin)
                    html shouldContain """id="additional-installed-settings""""
                    ConfigurationHelpRoute("/docs/configuration.md").verify(peer.server.origin) shouldContain
                        "## Additional installed settings"
                    peer.mcp
                        .parts()
                        .single { it.path("markdown").asText().contains("### `$ADDED_KEY`") }
                        .path("markdown")
                        .asText() shouldContain "## Configuration delivery tests"
                    ConfigurationHelpRoute.indexes.forEach { it.verify(peer.server.origin) shouldNotContain ADDED_KEY }
                }
            }
        }
    }

    @Test
    fun cacheVariants() {
        fleet("help_cache") { site ->
            val server = start(site, helpFirst)
            ConfigurationHelpReaders(server, ConfigurationHelpMcp.mint(server)).use { reads ->
                val proxy = reads.proxy
                ConfigurationHelpRoute.fixed.forEach { route ->
                    val direct = route.verify(server.origin)
                    repeat(2) { (route.verify(proxy.uri) == direct) shouldBe true }
                    proxy.originRequests(route.path, route.accept) shouldBe 1
                }
                val primed =
                    installed.associateWith { route ->
                        val before = route.read(server.origin)
                        before.statusCode() shouldBe 200
                        val cached = route.read(proxy.uri)
                        cached.statusCode() shouldBe 200
                        (cached.body() == before.body()) shouldBe true
                        before.body().contains(OLD_HELP_TEXT) shouldBe true
                        proxy.originRequests(route.path, route.accept) shouldBe 1
                        cached.headers().firstValue("Cache-Control").orElse("")
                    }
                install(site, FleetHelpRelease.HELP)
                server.awaitState("normal", 2)
                installed.forEach { route ->
                    withClue("installed help cache ${route.path}, Accept ${route.accept}") {
                        val fresh = route.read(proxy.uri)
                        proxy.originRequests(route.path, route.accept) shouldBe 2
                        fresh.statusCode() shouldBe 200
                        fresh.body().contains(HELP_TEXT) shouldBe true
                        fresh.body().contains(OLD_HELP_TEXT) shouldBe false
                        primed.getValue(route) shouldBe route.policy
                        fresh.headers().firstValue("Cache-Control").orElse("") shouldBe route.policy
                    }
                }
                ConfigurationHelpRoute.fixed.forEach { it.verify(proxy.uri) shouldNotContain HELP_TEXT }
                for (route in listOf("/docs", "/docs/auth", "/docs/configuration")) {
                    val signed = ConfigurationHelpRoute(route, authenticated = true)
                    val start = proxy.originRequests(route)
                    repeat(2) { (signed.verify(proxy.uri) == signed.verify(server.origin)) shouldBe true }
                    proxy.originRequests(route) shouldBe start + 2
                }
                ConfigurationHelpRoute.rejects.forEach { route -> assertUncachedRefusal(server, proxy, route) }
            }
        }
    }

    private fun assertUncachedRefusal(
        server: FleetServer,
        proxy: ConfigurationCachingProxy,
        route: ConfigurationHelpRoute,
    ) {
        val direct = route.verify(server.origin)
        repeat(2) {
            val proxied = route.verify(proxy.uri)
            when {
                route.path.startsWith("/skill/") -> {
                    for (body in listOf(direct, proxied)) {
                        parsedJson(body)
                            .path("error")
                            .path("details")
                            .path("reason")
                            .asText() shouldBe "skill_reference_not_found"
                    }
                }

                route.path.startsWith("/api/") -> {
                    for (body in listOf(direct, proxied)) {
                        parsedJson(body)
                            .path("error")
                            .path("code")
                            .asText()
                            .isNotBlank() shouldBe true
                    }
                }

                route.accept == "text/markdown" || route.path.endsWith(".md") -> {
                    proxied shouldBe direct
                }

                else -> {
                    direct shouldContain "Page Not Found"
                    proxied shouldContain "Page Not Found"
                }
            }
        }
        proxy.originRequests(route.path, route.accept) shouldBe 2
    }

    @Test
    fun legacyCacheRollout() {
        fleet("help_rollout") { site ->
            val server = start(site, helpFirst)
            val routes = installed.filterNot { it.path.startsWith("/skill/") }
            install(site, FleetHelpRelease.HELP)
            server.awaitState("normal", 2)
            ConfigurationCachingProxy(server.origin).use { proxy ->
                seedLegacy(proxy, routes)
                routes.map { it.path }.distinct().forEach(proxy::purge)
                routes.forEach { route -> assertFresh(proxy, route) }
            }
            ConfigurationCachingProxy(server.origin).use { proxy ->
                seedLegacy(proxy, routes)
                proxy.advance(299)
                routes.forEach { route -> legacyHit(proxy, route) }
                proxy.advance(1)
                routes.forEach { route -> assertFresh(proxy, route) }
            }
        }
    }

    @Test
    fun changedDefault() {
        fleet("help_default") { site ->
            val server = start(site, helpFirst)
            val before = site.heldValue(DEFAULT_KEY)
            before.first.asInt() shouldBe OLD_DEFAULT
            server.ownSetting(DEFAULT_KEY).path("actual").asInt() shouldBe OLD_DEFAULT
            val reader = ConfigurationHelpMcp(server.origin, ConfigurationHelpMcp.mint(server))
            assertPublicDefault(server, reader, OLD_DEFAULT)
            install(site, FleetHelpRelease.DEFAULT)
            server.awaitState("normal", 2)
            assertPublicDefault(server, reader, NEW_DEFAULT)
            site.heldValue(DEFAULT_KEY) shouldBe before
            server.ownSetting(DEFAULT_KEY).path("actual").asInt() shouldBe OLD_DEFAULT

            val fresh = FleetInstallation.pristine.copy("help_default_fresh")
            val first = start(fresh, listOf(FleetHelpRelease.DEFAULT.option))
            val freshValue = fresh.heldValue(DEFAULT_KEY)
            freshValue.first.asInt() shouldBe NEW_DEFAULT
            freshValue.second.path("value").asInt() shouldBe NEW_DEFAULT
            first.ownSetting(DEFAULT_KEY).path("actual").asInt() shouldBe NEW_DEFAULT
            first
                .ownSetting(DEFAULT_KEY)
                .path("startup_input")
                .path("state")
                .asText() shouldBe "absent"
        }
    }

    @Test
    fun offlineParity() {
        fleet("help_parity") { site ->
            val server = start(site, listOf("packaged"))
            assertConfigurationExportParity(server, ConfigurationHelpMcp(server.origin, ConfigurationHelpMcp.mint(server)))
        }
    }

    @Test
    fun publicOnly() {
        fleet("help_public") { site ->
            val server =
                start(
                    site,
                    listOf(FleetHelpRelease.PUBLIC.option),
                    properties =
                        Fleet.QUIET_TIMERS +
                            (FleetHelpRelease.PRIVATE_KEY to FleetHelpRelease.PRIVATE_VALUE) +
                            (FleetHelpRelease.DEPLOYMENT_MARKER_KEY to FleetHelpRelease.DEPLOYMENT_MARKER_VALUE),
                )
            assertOnlyPublicSettings(server, site)
        }
    }

    private fun fleet(
        name: String,
        scenario: Fleet.(FleetInstallation) -> Unit,
    ) {
        Fleet(directory).use { fleet -> fleet.scenario(FleetInstallation.pristine.copy(name)) }
    }

    private fun Fleet.twoReaders(
        site: FleetInstallation,
        peerProperties: Map<String, String> = Fleet.QUIET_TIMERS,
        check: (ConfigurationHelpReaders, ConfigurationHelpReaders) -> Unit,
    ) {
        val a = start(site, helpFirst)
        val b = start(site, helpFirst, properties = peerProperties)
        val key = ConfigurationHelpMcp.mint(a)
        ConfigurationHelpReaders(a, key).use { left ->
            ConfigurationHelpReaders(b, key).use { right -> check(left, right) }
        }
    }

    private fun Fleet.install(
        site: FleetInstallation,
        release: FleetHelpRelease,
    ) {
        start(site, listOf(release.option)).close()
    }

    private fun FleetServer.identity(): Pair<Long, String> = pid to status().path("serving_boot_id").asText()

    private val helpFirst = listOf(FleetHelpRelease.FIRST.option)
}
