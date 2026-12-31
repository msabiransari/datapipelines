package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.integration.RolloutRelease.CURRENT
import co.datapipelines.integration.RolloutRelease.Companion.WINDOW
import co.datapipelines.integration.RolloutRelease.DEFAULT
import co.datapipelines.integration.RolloutRelease.HELP
import co.datapipelines.integration.RolloutRelease.OLDER
import co.datapipelines.integration.RolloutRelease.SHIPPED
import co.datapipelines.integration.RolloutRelease.VALUE
import co.datapipelines.integration.RolloutSites.RELEASE_SEED
import co.datapipelines.integration.RolloutSites.windowInput
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInfo
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * One installation across packaged releases (#1367): the takeover of a setting, a skipped release, two starters of a new release
 * at one lock, the public manual behind a cache, a rotation and an interrupted save. Every server and command is a release that
 * `configurationTestReleases` built, started outside the checkout, and every state is read back on a connection of the test.
 */
class ConfigurationRolloutIntegrationTest {
    @TempDir
    lateinit var outside: Path

    private lateinit var case: String

    @BeforeEach
    fun named(info: TestInfo) {
        case = info.testMethod.orElseThrow().name
    }

    private fun rollout(work: Rollout.() -> Unit) = Rollout(outside, case).use(work)

    @Test
    fun promotionAndSkippedSteps() {
        rollout {
            val fresh = FleetInstallation.pristine.copy("rollout_fresh")
            start(CURRENT, fresh, environment = windowInput(21)).use { it.shouldUse(WINDOW, 21) }
            fresh.shouldHold(WINDOW, 21, parsedJson("""{"value":21,"input_kind":"environment","alias":"TEST_WINDOW_DAYS"}"""))

            val upgraded = RolloutSites.older.copy("rollout_upgraded")
            val installed = upgraded.head()
            val before = metadataFingerprint(upgraded.database)
            val report = command(CURRENT, upgraded, "config-preflight", environment = windowInput(21))
            withClue(report.stderr) { report.exitCode shouldBe 0 }
            parsedJson(report.stdout) shouldBe fleetGolden("preflight/upgrade-promoted.json")
            metadataFingerprint(upgraded.database) shouldBe before
            start(CURRENT, upgraded, environment = windowInput(21)).use { it.shouldUse(WINDOW, 14) }
            upgraded.head() shouldBe installed.copy(revision = installed.revision + 1)
            upgraded.shouldHold(WINDOW, 14, RELEASE_SEED)
            // The other copy took the same step without a preview and then a save of 7.
            RolloutSites.promoted.shouldHold(WINDOW, 7, RELEASE_SEED)

            val stepped = RolloutSites.promoted.copy("rollout_stepped")
            val direct = RolloutSites.promoted.copy("rollout_direct")
            val saved = direct.head()
            start(VALUE, stepped).use { it.shouldUse(WINDOW, 10) }
            val shown =
                Fleet.together(listOf(stepped, direct).map { site -> { start(HELP, site).use { it.installedWindow() } } })
            shown.first() shouldBe shown.last()
            stepped.head().revision shouldBe saved.revision + 2
            direct.head() shouldBe saved.copy(revision = saved.revision + 1)
            direct.installedEntries() shouldBe stepped.installedEntries()
            direct.heldValue(WINDOW) shouldBe stepped.heldValue(WINDOW)
            direct.shouldHold(WINDOW, 10, RELEASE_SEED)

            val restored = direct.copy("rollout_restored")
            val durable = restored.commandInstallation().durable()
            start(HELP, restored).use { it.shouldUse(WINDOW, 10) }
            restored.commandInstallation().durable() shouldBe durable
        }
    }

    /** What the public manual, the catalog route and the live consumer say about the rehearsal setting. */
    private fun FleetServer.installedWindow(): List<Any> {
        shouldUse(WINDOW, 10)
        val api = ConfigurationApiClient(this)
        val definition = api.get("catalog").answerJson["data"]["descriptors"].single { it["key"].textValue() == WINDOW }
        definition["example"].intValue() shouldBe 3
        val manual = ConfigurationHelpRoute("/docs/configuration.md").verify(origin)
        manual shouldContain RolloutHelp.CHANGED
        manual shouldNotContain RolloutHelp.FORMER
        return listOf(definition, manual, api.get("values").answerJson["data"]["origins"][WINDOW])
    }

    @Test
    fun upgradeAcrossCommit() {
        rollout {
            val waits = RolloutSites.current.copy("rollout_save_first")
            val old = start(CURRENT, waits)
            val base = waits.head()
            val first = { url: String -> DoomedChild.of(launch(HELP, waits, mapOf("spring.datasource.url" to url))) }
            val save = waits.endAtCommit(CommitEdge.BEFORE, first, { saving(old, base, 7) }, waits = true) { waits.head() shouldBe base }
            save.join().statusCode() shouldBe 200
            waits.head() shouldBe base.copy(revision = 2)
            waits.auditedEvents("upgrade") shouldBe 0
            start(HELP, waits).use { it.shouldUse(WINDOW, 10) }
            waits.head() shouldBe base.copy(revision = 3)
            waits.auditedEvents("upgrade") shouldBe 1
            old.close()
            supersededSave()
            missedUpgradeHint()
        }
    }

    /** The installing starter commits first and dies before it can tell anyone. The save at the old tag comes last. */
    private fun Rollout.supersededSave() {
        val site = RolloutSites.current.copy("rollout_upgrade_first")
        val base = site.head()
        // A periodic refresh can exhaust its lock budget while the competing server boots and suspend this write.
        val writer = start(CURRENT, site, Rollout.withoutHints())
        val winner = { url: String -> DoomedChild.of(launch(HELP, site, mapOf("spring.datasource.url" to url))) }
        val rival = { launch(HELP, site) }
        val upgraded = base.copy(revision = 2)
        lateinit var save: CompletableFuture<ConfigurationAnswer>
        val other =
            site.endAtCommit(CommitEdge.AFTER, winner, rival, waits = true, late = { save = saving(writer, base, 7) }) {
                site.head() shouldBe upgraded
                site.auditedEvents("upgrade") shouldBe 1
                site.shouldHold(WINDOW, 10, parsedJson("""{"value":14,"input_kind":"packaged_default","alias":null}"""))
            }
        // This server cannot write what the new release installed. A server that can calls the same old tag stale.
        save.join().shouldRejectConfiguration(409, "configuration.incompatible")
        other.awaitServing(HELP).shouldUse(WINDOW, 10)
        saving(other, base, 7).join().shouldRejectConfiguration(412, "configuration.stale")
        site.head() shouldBe upgraded
        site.auditedEvents("upgrade") shouldBe 1
        writer.close()
        other.savesTarget(site, 8)
        other.close()
        val kept = site.commandInstallation().durable()
        start(HELP, site).use { it.shouldUse(WINDOW, 8) }
        site.commandInstallation().durable() shouldBe kept
    }

    /** Lose the upgrade reply again with an idle peer whose periodic reads run independently of the writer race. */
    private fun Rollout.missedUpgradeHint() {
        val site = RolloutSites.current.copy("rollout_upgrade_silent")
        val upgraded = site.head().copy(revision = 2)
        val idle = start(CURRENT, site, Rollout.withoutHints() + Rollout.timers(reconcile = 4, expiry = 12))
        val hints = idle.reads("HINT")
        val winner = { url: String -> DoomedChild.of(launch(HELP, site, mapOf("spring.datasource.url" to url))) }
        site.endAtCommit(CommitEdge.AFTER, winner, {}, waits = false) {
            site.head() shouldBe upgraded
            site.auditedEvents("upgrade") shouldBe 1
        }
        idle.awaitApplied(upgraded)
        idle.shouldUse(WINDOW, 10)
        idle.reads("HINT") shouldBe hints
        idle.close()
    }

    private fun saving(
        server: FleetServer,
        base: ConfigurationHead,
        value: Int,
    ): CompletableFuture<ConfigurationAnswer> =
        CompletableFuture.supplyAsync { ConfigurationApiClient(server).save(window(value, WINDOW), listOf(tag(base))) }

    @Test
    fun jointHelp() {
        rollout {
            val site = FleetInstallation.pristine.copy("rollout_help")
            val a = start(VALUE, site)
            val b = start(VALUE, site, Rollout.withoutHints() + Rollout.timers(reconcile = 4, expiry = 12))
            val key = ConfigurationHelpMcp.mint(a)
            val readers = listOf(a, b).map { own(ConfigurationHelpReaders(it, key)) }
            val boots = listOf(a, b).map { it.pid to it.bootId() }
            val held = site.heldValue(WINDOW)
            readers.forEach { it.shouldPrime(RolloutHelp.FORMER) }
            readers.forEach { it.server.shouldEqualExportsOf(VALUE, it.mcp) }
            val hints = listOf(a, b).map { it.reads("HINT") }

            start(HELP, site).close()
            for (reader in readers) {
                val server = reader.server
                server.awaitApplied(site.head())
                reader.shouldRefresh(RolloutHelp.CHANGED, RolloutHelp.FORMER)
                server.shouldEqualExportsOf(HELP, reader.mcp)
                reader.shouldEqualIndexesOf(HELP)
                RolloutPoolEntry.shouldBeReadEverywhere(reader)
                server.shouldUse(WINDOW, held.first.intValue())
            }
            RolloutPoolEntry.shouldMeanWhatTheBinaryDoes(readers.first().mcp, a.origin)
            (a.reads("HINT") > hints.first()) shouldBe true
            b.reads("HINT") shouldBe hints.last()
            (b.reads("TICK") > 0) shouldBe true
            listOf(a, b).map { it.pid to it.bootId() } shouldBe boots
            site.heldValue(WINDOW) shouldBe held
            listOf(a, b).forEach { it.close() }
            changedDefault()
        }
    }

    /** A new public default moves no installation that has a value, and is what a new installation starts with. */
    private fun Rollout.changedDefault() {
        val site = RolloutSites.current.copy("rollout_default")
        val peer = start(CURRENT, site)
        val mcp = ConfigurationHelpMcp(peer.origin, ConfigurationHelpMcp.mint(peer))
        val held = site.heldValue(WINDOW)
        peer.shouldEqualExportsOf(CURRENT, mcp)
        start(DEFAULT, site).use { it.shouldUse(WINDOW, 14) }
        peer.awaitApplied(site.head())
        peer.shouldEqualExportsOf(DEFAULT, mcp)
        settingEntries(mcp.parts().map { it["markdown"].textValue() }).getValue(WINDOW).single { it.startsWith("- default: ") } shouldBe
            "- default: `30`"
        peer.shouldUse(WINDOW, 14)
        site.heldValue(WINDOW) shouldBe held
        peer.close()
        val fresh = FleetInstallation.pristine.copy("rollout_default_new")
        start(DEFAULT, fresh).use { it.shouldUse(WINDOW, 30) }
        fresh.heldValue(WINDOW).second["value"].intValue() shouldBe 30
    }

    /** Fills the cache in front of this server and shows that a second read of each refreshable page still asks the server. */
    private fun ConfigurationHelpReaders.shouldPrime(text: String) {
        for (route in ConfigurationHelpRoute.fixed) repeat(2) { route.verify(proxy.uri) }
        shouldShow(text)
    }

    /** The title-only pages carry what the same release exported and still lead to the manual. */
    private fun ConfigurationHelpReaders.shouldEqualIndexesOf(release: RolloutRelease) {
        val text = ConfigurationHelpRoute("/llms.txt", policy = ConfigurationHelpRoute.SHORT).verify(proxy.uri)
        text shouldBe Files.readString(release.export("website/llms.txt"))
        text shouldContain "/docs/configuration"
        for (route in ConfigurationHelpRoute.indexes) {
            withClue(route.path) { (route.verify(proxy.uri) == route.verify(server.origin)) shouldBe true }
        }
        ConfigurationHelpRoute("/docs", policy = ConfigurationHelpRoute.SHORT).verify(proxy.uri) shouldContain "/docs/configuration"
        ConfigurationHelpRoute("/sitemap.xml", policy = "max-age=86400, public").verify(proxy.uri) shouldContain "/docs/configuration"
        ConfigurationHelpRoute("/skill.md", policy = ConfigurationHelpRoute.SKILL).verify(proxy.uri) shouldContain "core-configuration"
        mcp.discovery()["sections"].isEmpty shouldBe false
    }

    @Test
    fun fragmentedCommitReply() {
        fun frame(
            type: Char,
            body: ByteArray,
        ) = ByteArrayOutputStream()
            .apply {
                val output = DataOutputStream(this)
                output.writeByte(type.code)
                output.writeInt(Int.SIZE_BYTES + body.size)
                output.write(body)
            }.toByteArray()

        val commit = frame('C', "COMMIT\u0000".toByteArray())
        val ready = frame('Z', "I".toByteArray())
        val replies = CommitReplies()
        replies.arm(1)

        fun session(pid: Int): ByteArray {
            val startup =
                "N".toByteArray() +
                    frame(
                        'K',
                        java.nio.ByteBuffer
                            .allocate(8)
                            .putInt(pid)
                            .putInt(0)
                            .array(),
                    )
            val input =
                object : ByteArrayInputStream(startup + commit + ready) {
                    override fun read(
                        bytes: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        val split = startup.size + commit.size - 2
                        return super.read(bytes, offset, if (pos < split) minOf(length, split - pos) else length)
                    }
                }
            val output = ByteArrayOutputStream()
            replies.forward(input, output)
            return output.toByteArray().drop(startup.size).toByteArray()
        }
        session(2) shouldBe commit + ready
        replies.holds shouldBe false
        session(1) shouldBe byteArrayOf()
        replies.holds shouldBe true
    }

    @Test
    fun rotateAcrossCommit() {
        rollout {
            val backup = RolloutSites.promoted
            val old = backup.head()
            val operation = UUID.randomUUID()
            val others = backup.unrelatedData()
            val exported = command(CURRENT, backup, "config-export").payload()
            exported["values"][WINDOW].intValue() shouldBe 7
            for (edge in CommitEdge.entries) {
                withClue("a rotation that ended $edge its commit") {
                    val site = backup.copy("rollout_rotation_$edge".lowercase())
                    val before = site.commandInstallation().effects()
                    val committed = edge == CommitEdge.AFTER
                    val child = { url: String -> DoomedChild.of(beginCommand(CURRENT, site, rotationArgs(old, operation), url)) }
                    site.endAtCommit(edge, child, {}, waits = false) {
                        site.commandInstallation().effects() shouldBe before.map { it + if (committed) 1 else 0 }
                        (site.head() == old) shouldBe !committed
                    }
                    val receipt = command(CURRENT, site, *rotationArgs(old, operation)).payload()
                    receipt["replayed"].booleanValue() shouldBe committed
                    site.commandInstallation().effects() shouldBe before.map { it + 1 }
                    site.auditedEvents("rotate") shouldBe 1
                    site.head() shouldBe ConfigurationHead(UUID.fromString(receipt["new_generation"].textValue()), 1)
                    site.head().generation shouldNotBe old.generation
                    site.shouldHold(WINDOW, 7, RELEASE_SEED)
                    site.unrelatedData() shouldBe others
                    if (committed) continuesAfterRotation(site, old, operation, others)
                }
            }
        }
    }

    private fun Rollout.continuesAfterRotation(
        site: FleetInstallation,
        old: ConfigurationHead,
        operation: UUID,
        others: Map<String, String?>,
    ) {
        val rotated = site.head()
        val reset = """{"changes":[{"key":"$WINDOW","action":"reset"}]}"""
        command(CURRENT, site, "config-reset", *commandFlags(rotated, UUID.randomUUID()), stdin = reset).payload()
        site.shouldHold(WINDOW, 14, RELEASE_SEED)
        site.unchangedBy {
            val again = command(CURRENT, site, *rotationArgs(old, operation)).payload()
            again["replayed"].booleanValue() shouldBe true
            again["new_generation"].textValue() shouldBe rotated.generation.toString()
            val varied = listOf(rotationArgs(old, operation, operator = "Another"), rotationArgs(old, operation, backup = "another"))
            Fleet
                .together(varied.map { args -> { command(CURRENT, site, *args) } }, width = 2)
                .forEach { it.shouldRefuse("command_conflict") }
        }
        site.unrelatedData() shouldBe others
        // The installation stays apart from its clients until this server has shown what it reopens with.
        start(CURRENT, site).use { server ->
            val reopened = site.unrelatedData()
            reopened.withoutReconciliation() shouldBe others.withoutReconciliation()
            server.shouldUse(WINDOW, 14)
            site.unchangedBy {
                val late = ConfigurationApiClient(server).save(window(9, WINDOW), listOf(tag(old)))
                late.shouldRejectConfiguration(412, "configuration.stale")
            }
            site.unrelatedData() shouldBe reopened
        }
    }

    @Test
    fun receiptAcrossHttp() {
        rollout {
            val site = RolloutSites.shipped.copy("rollout_receipts")
            val server = start(SHIPPED, site)
            val api = ConfigurationApiClient(server)
            val base = site.head()
            site.unchangedBy { api.preview(window(7), listOf(tag(base))).statusCode() shouldBe 200 }
            val (rival, rivalCookie) = site.seatPerson("rollout-second-admin", "workspace_admin", admin = true)
            val writers = listOf(RolloutWriter(FleetControls.ADMIN, FleetServer.session), RolloutWriter(rival, rivalCookie))
            val winner = own(LostHttpReply(server.origin)).let { relay -> site.raceUnanswered(server, relay, writers) }
            site.head() shouldBe base.copy(revision = 2)
            site.auditedEvents("save") shouldBe 1

            val loser = writers.single { it != winner }
            loser.repeat(api, base).shouldRejectConfiguration(412, "configuration.stale")
            val page = api.get("history?limit=1").answerJson["data"]
            server.savesTarget(site, 9, ActivitySetting.KEY)
            val older = api.get("history?limit=5&cursor=${page["next_cursor"].textValue()}").answerJson["data"]["items"]
            older.map { it["revision"].longValue() } shouldBe listOf(1L)
            site.unchangedBy {
                val receipt = winner.repeat(api, base).answerJson["data"]
                receipt["replayed"].booleanValue() shouldBe true
                receipt["revision"].longValue() shouldBe 2
                receipt["operation_id"].textValue() shouldBe winner.operation.toString()
                val changed = api.save(window(5), listOf(tag(base)), "${winner.operation}", winner.cookie)
                changed.shouldRejectConfiguration(409, "configuration.command_conflict")
                changed.shouldHideReceipt()
            }
            site.failingAuditInserts {
                site.unchangedBy {
                    api.save(window(6), listOf(tag(site.head()))).shouldRejectConfiguration(503, "configuration.unavailable")
                }
            }
            site.demoteFromSuperAdmin(winner.person)
            site.unchangedBy {
                val denied = winner.repeat(api, base)
                denied.statusCode() shouldBe 403
                denied.answerCode shouldBe "auth.role_required"
                denied.shouldHideReceipt()
            }
            server.close()
            absentBeforePromotion()
        }
    }

    private fun Rollout.absentBeforePromotion() {
        val site = RolloutSites.promoted.copy("rollout_absent")
        start(CURRENT, site).use { server ->
            val restore = """{"changes":[{"key":"$WINDOW","action":"restore","from_revision":1}]}"""
            site.unchangedBy {
                val answer = ConfigurationApiClient(server).save(restore, listOf(tag(site.head())))
                answer.shouldRejectConfiguration(400, "configuration.invalid")
                answer.answerJson["error"]["details"]["reason"].textValue() shouldBe "key_absent_at_revision"
            }
            server.shouldUse(WINDOW, 7)
        }
    }
}

internal fun FleetInstallation.unrelatedData() = metadataFingerprint(database).filterKeys { !it.startsWith("system_config") }

internal fun Map<String, String?>.withoutReconciliation() = this - "auth_directory_audit" - "auth_directory_readiness"
