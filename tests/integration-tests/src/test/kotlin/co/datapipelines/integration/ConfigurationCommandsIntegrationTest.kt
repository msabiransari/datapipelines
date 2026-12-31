package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.configuration.ConfigurationAnswer
import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationProposal
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.application.configuration.HostCommand
import co.datapipelines.application.configuration.HostConfigurationAccess
import co.datapipelines.application.configuration.HostText
import co.datapipelines.application.configuration.SettingOwner
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.integration.CommandActors.ADMIN
import co.datapipelines.integration.CommandActors.BACKUP
import co.datapipelines.integration.CommandActors.HOST
import co.datapipelines.integration.CommandActors.OTHER_ADMIN
import co.datapipelines.integration.CommandActors.REASON
import co.datapipelines.integration.CommandBuild.Companion.request
import co.datapipelines.integration.Proposals.RESET
import co.datapipelines.integration.Proposals.change
import co.datapipelines.integration.Proposals.restore
import co.datapipelines.integration.Proposals.set
import co.datapipelines.integration.ShippedSettings.Companion.definitionOnly
import co.datapipelines.integration.ShippedSettings.Companion.history
import co.datapipelines.web.configuration.ActivitySetting
import co.datapipelines.web.configuration.ConfigurationCatalogConfiguration
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The configuration commands over real databases, processes and connections (#1362). Row 6 builds on this class. */
@Suppress("LargeClass") // The ten named scenarios stay one class, so that one test filter runs all of them.
@ExtendWith(OutputCaptureExtension::class)
class ConfigurationCommandsIntegrationTest {
    @TempDir
    lateinit var outside: Path

    private val v1 = history(1)

    @Test
    fun packagedCommands() {
        outside.toRealPath().startsWith(PackagedDpAdmin.repoRoot().toPath().toRealPath()) shouldBe false
        val never = CommandInstallation(UpgradeInstallation.create("commands_never"))
        val live = CommandInstallation(UpgradeInstallation.preModule("commands_packaged"))
        val settings = live.database.bootProperties()
        ConfigurationBootProcess.jar(outside, settings, settings.getValue("spring.datasource.password")).use { it.awaitReady() }
        val base = live.head()
        val operation = UUID.randomUUID()

        val untouched = listOf(live, never).map { metadataFingerprint(it.database) }
        val names = listOf("config-export", "config-reset", "config-rotate-generation")
        val usage = names.map { name -> concurrently { packaged(live, name, "surplus") } }
        val absent = ConfigurationHead(base.generation, 1)
        val refused =
            listOf(arrayOf("config-export"), arrayOf("config-reset") + commandFlags(absent, operation), rotationArgs(absent, operation))
                .map { args -> concurrently { packaged(never, *args, stdin = RESET) } }
        usage.forEach { it.outcome().let { (exit, out) -> exit to out } shouldBe (2 to "") }
        refused.forEach { it.outcome().shouldRefuse("not_initialized") }
        listOf(live, never).map { metadataFingerprint(it.database) } shouldBe untouched

        // No refusal left an event, audit included, so this same database still completes an ordinary first import.
        never.installation.counts() shouldBe ConfigurationCounts(entries = 0, revisions = 0, audits = 0, signals = 0)
        ConfigurationBootProcess.jar(outside, never.database.bootProperties(), never.database.database.password).use { it.awaitReady() }
        (never.head().revision to never.failures()) shouldBe (1L to emptyList())
        never.effects() shouldBe listOf(1, 0, 1)

        val exported = packaged(live, "config-export").payload()
        exported["generation"].textValue() shouldBe base.generation.toString()
        exported["revision"].longValue() shouldBe 1
        for (part in listOf("values", "origins")) exported[part].fieldNames().asSequence().toSet() shouldBe packagedKeys()
        packagedKeys() shouldBe setOf(ActivitySetting.KEY)
        exported["values"][ActivitySetting.KEY].intValue() shouldBe ActivitySetting.DEFAULT_DAYS
        val origin = exported["origins"][ActivitySetting.KEY]
        origin["value"].intValue() shouldBe ActivitySetting.DEFAULT_DAYS
        origin["input_kind"].asText() shouldBe "file"
        origin["alias"].isNull shouldBe true
        live.changesNothing {
            packaged(live, "config-reset", *commandFlags(base, operation), stdin = RESET).shouldRefuse("unknown_key")
        }
        val first = live.accepts { packaged(live, *rotationArgs(base, operation)).payload() }
        first["old_generation"].textValue() shouldBe base.generation.toString()
        live.head() shouldBe ConfigurationHead(UUID.fromString(first["new_generation"].textValue()), 1)
        live.head().generation shouldNotBe base.generation
        val replayed = live.changesNothing { packaged(live, *rotationArgs(base, operation)).payload() }
        replayed.toString() shouldBe first.toString().replace("\"replayed\":false", "\"replayed\":true")
        replayed["replayed"].booleanValue() shouldBe true
        val rotated = packaged(live, "config-export").payload()
        rotated["values"] shouldBe exported["values"]
        rotated["origins"] shouldBe exported["origins"]
    }

    private fun packaged(
        store: CommandInstallation,
        vararg args: String,
        stdin: String = "",
    ): DpAdminCli.Result {
        // The other two commands refuse a document.
        val document = if (args.first() == "config-reset") stdin else ""
        return PackagedDpAdmin.run(store.database.database, *args, directory = outside, stdin = document.toByteArray())
    }

    /** What the shipped catalog gives the database. The first managed key is the activity window. */
    private fun packagedKeys(): Set<String> =
        AnnotationConfigApplicationContext(ConfigurationCatalogConfiguration::class.java).use { context ->
            context
                .getBean(SettingsCatalog::class.java)
                .settings
                .map { it.definition }
                .filter { it.change.owner == SettingOwner.DATABASE }
                .mapTo(mutableSetOf()) { it.key }
        }

    private fun <T> concurrently(block: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(block)

    private fun <T> CompletableFuture<T>.outcome(): T = get(DEADLINE_SECONDS, TimeUnit.SECONDS)

    @Test
    fun cliContracts(output: CapturedOutput) {
        val store = CommandInstallation.started("cli")
        store.changesNothing {
            shouldRefuseUsage(store)
            shouldRefuseDocuments(store, output)
            shouldRefuseAnOversizeDocument(store)
        }
        store.changesNothing { shouldAnswerWithIdleInput(store) }
        shouldKeepEachTextInItsField(store)
        shouldAcceptTheLargestInput(store)
        shouldSurviveAFailedRead(store, output)
        shouldRefuseWithoutTheModule()
    }

    private fun shouldRefuseUsage(store: CommandInstallation) {
        val base = store.head()
        val failures = store.failures()
        val reset = commandFlags(base, commandId("0b1"))
        val rotate = commandFlags(base, commandId("0b1"), backup = BACKUP)
        val calls =
            listOf(arrayOf("config-export", "surplus"), arrayOf("config-export", "--operator", "x")) +
                invalidFlags(reset).map { arrayOf("config-reset") + it } +
                invalidFlags(rotate).map { arrayOf("config-rotate-generation") + it } +
                listOf(arrayOf("config-reset") + rotate, arrayOf("config-rotate-generation") + reset)
        assertSoftly {
            // Wrong flags are refused before anything is read, and a document where none is taken is refused as it is.
            calls.forEach { withClue(it.joinToString(" ")) { store.cli(v1, *it, stdin = UnreadableInput).shouldBeUsage() } }
            for (document in listOf("", " \r\n\t")) {
                store.cli(v1, "config-reset", *reset, stdin = document.byteInputStream()).shouldBeUsage()
            }
            for (args in listOf(arrayOf("config-export"), arrayOf("config-rotate-generation") + rotate)) {
                store.cli(v1, *args, stdin = RESET.byteInputStream()).shouldBeUsage()
            }
        }
        store.failures() shouldBe failures
    }

    private fun DpAdminCli.Result.shouldBeUsage() {
        (exitCode to stdout) shouldBe (2 to "")
        stderr shouldContain "  dp-admin config-export"
    }

    /** Every way to get one flag of [valid] wrong, with the others right. */
    private fun invalidFlags(valid: Array<String>): List<Array<String>> {
        val names = valid.filterIndexed { index, _ -> index % 2 == 0 }

        fun with(
            name: String,
            value: String,
        ) = valid.copyOf().also { it[valid.indexOf(name) + 1] = value }

        val invalidValues =
            mapOf(
                "--operator" to listOf("", " ", "a\nb", "a\u0000", "x".repeat(HostText.MAX_OPERATOR + 1)),
                "--reason" to listOf("", " ", "a\u2028b", "x".repeat(HostText.MAX_REASON + 1)),
                "--backup-ref" to listOf("", " ", "a\tb", "x".repeat(HostText.MAX_BACKUP_REFERENCE + 1)),
                "--expected-generation" to listOf("", "x", commandId("0ab").toString().uppercase(), "1-2-3-4-5"),
                "--expected-revision" to listOf("", "0", "-1", "+1", "01", "1.0", "x", "9223372036854775808"),
                "--operation-id" to listOf("", "x", commandId("0ab").toString().uppercase()),
            )
        return names.map { name -> (valid.toList() - listOf(name, valid[valid.indexOf(name) + 1]).toSet()).toTypedArray() } +
            names.map { name -> valid + arrayOf(name, valid[valid.indexOf(name) + 1]) } +
            names.flatMap { name -> invalidValues.getValue(name).map { with(name, it) } } +
            listOf(valid + "surplus", valid + arrayOf("--force", "yes"), valid.copyOf(valid.size - 1).requireNoNulls(), emptyArray())
    }

    /** Input that must not be touched. It holds nothing yet, and reading it is an error. */
    private object UnreadableInput : InputStream() {
        override fun read(): Int = error("dp-admin read an input it must refuse first")
    }

    /** [document] and then no end: a read past it does not return until the stream is closed. */
    private class UnendingInput(
        private val document: ByteArray,
    ) : InputStream() {
        private val closed = CountDownLatch(1)
        private var given = 0

        override fun read(): Int {
            if (given < document.size) return document[given++].toInt() and 0xFF
            closed.await()
            return -1
        }

        override fun close() = closed.countDown()
    }

    /** [document], then an [IOException] carrying [canary] on every further read. There is no end. */
    private class FailingInput(
        private val document: ByteArray,
        private val canary: String,
    ) : InputStream() {
        private var given = 0

        /** How many reads have failed. */
        var failures = 0
            private set

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (given == document.size) {
                failures++
                throw IOException(canary)
            }
            val size = minOf(length, document.size - given)
            document.copyInto(buffer, offset, given, given + size)
            given += size
            return size
        }
    }

    /**
     * A read of the reset document that fails after valid flags is one safe line and exit 1. No command reached the store, and
     * the same flags, ID and document on a sound stream then commit once and replay (#1362 r3.2).
     */
    private fun shouldSurviveAFailedRead(
        store: CommandInstallation,
        output: CapturedOutput,
    ) {
        val args = arrayOf("config-reset") + commandFlags(store.head(), commandId("0b7"))
        val document = set(31)
        val rows = store.durable()
        val events = store.failures()
        val broken = FailingInput(document.toByteArray(), READ_CANARY)

        val attempt = runCatching { store.cli(v1, *args, stdin = broken) }
        withClue("a failed read did not return normally: ${attempt.exceptionOrNull()?.cause}") { attempt.isSuccess shouldBe true }
        val failed = attempt.getOrThrow()
        broken.failures shouldBe 1
        (failed.exitCode to failed.stdout) shouldBe (1 to "")
        failed.stderr shouldBe "$READ_FAILURE${System.lineSeparator()}"
        // Neither stream of `dp-admin` nor anything the test JVM printed holds the input, the failure or a frame.
        for (unsafe in listOf(READ_CANARY, document, "Exception", "\tat ")) {
            failed.stdout shouldNotContain unsafe
            failed.stderr shouldNotContain unsafe
        }
        output.all shouldNotContain READ_CANARY
        output.all shouldNotContain "\tat co.datapipelines.web.admin"
        // Nothing of the command the operator tried to send is stored.
        store.columnsHolding(commandId("0b7").toString()).shouldBeEmpty()
        store.durable() shouldBe rows
        store.failures() shouldBe events

        // The control that moves the state: the same command on a sound stream commits once, and then replays.
        val before = store.durable()
        val committed = store.accepts { store.cli(v1, *args, stdin = document.byteInputStream()).payload() }
        store.durable() shouldNotBe before
        val replay = store.changesNothing { store.cli(v1, *args, stdin = document.byteInputStream()).payload() }
        replay["replayed"].booleanValue() shouldBe true
        committed["replayed"].booleanValue() shouldBe false
        (replay as ObjectNode).without<JsonNode>("replayed") shouldBe (committed as ObjectNode).without<JsonNode>("replayed")
    }

    /**
     * A document of the limit plus one byte is longer than any accepted one whatever it holds, so it is refused as a proposal
     * and not taken for a missing one, which would be a usage error that leaves no event (#1362 r3.1).
     */
    private fun shouldRefuseAnOversizeDocument(store: CommandInstallation) {
        val blank = " ".repeat(ConfigurationProposal.MAX_BYTES + 1)
        val args = arrayOf("config-reset") + commandFlags(store.head(), commandId("0b4"))

        /** The refusal comes within the deadline, writes one sanitized event and nothing else. */
        fun refused(input: InputStream) {
            val rows = store.durable()
            val events = store.failures()
            val from = store.databaseClock()
            val result = concurrently { store.cli(v1, *args, stdin = input) }.outcome().shouldRefuse("malformed_proposal")
            store.failureEvent(result.correlationId(), from, store.databaseClock(), "repair", HOST.actor, "invalid", null)
            store.failures() shouldBe events + "invalid"
            store.durable() shouldBe rows
        }

        refused((blank + set(31)).byteInputStream())
        // The read stops at the limit, so a suffix that never arrives is not waited for.
        UnendingInput(blank.toByteArray()).use { refused(it) }
    }

    private fun shouldRefuseDocuments(
        store: CommandInstallation,
        output: CapturedOutput,
    ) {
        val base = store.head()
        val largest = RESET.padEnd(ConfigurationProposal.MAX_BYTES + 1)
        store.reset(v1, base, "{").shouldRefuse("malformed_proposal")
        store.reset(v1, base, largest).shouldRefuse("malformed_proposal")
        store.reset(v1, base, """{"$CANARY":1}""").shouldRefuse("malformed_proposal")
        store.reset(v1, base, set(7, key = "$CANARY.key")).shouldRefuse("unknown_key").stderr shouldNotContain "key="
        val invalid = store.reset(v1, base, set("\"$CANARY\"")).shouldRefuse("invalid_value")
        invalid.stderr shouldContain "key=$UPGRADE_TEST_KEY generation=${base.generation} revision=${base.revision} "
        store.reset(v1, base.copy(revision = 9), RESET).shouldRefuse("stale").stderr shouldContain "revision=${base.revision} "
        store.reset(v1, base, RESET).shouldRefuse("no_change")
        store.cli(v1, *rotationArgs(base.copy(revision = 9), commandId("0b1"))).shouldRefuse("stale")
        store.failures() shouldBe listOf("invalid", "invalid", "invalid", "invalid", "invalid", "stale", "invalid", "stale")
        store.columnsHolding(CANARY).shouldBeEmpty()
        output.all shouldContain "HikariPool"
        output.all shouldNotContain CANARY
        invalid.stderr shouldNotContain CANARY
    }

    /** A terminal or a pipe that nobody writes to. */
    private fun shouldAnswerWithIdleInput(store: CommandInstallation) =
        PipedOutputStream().use { writer ->
            val idle = PipedInputStream(writer)
            concurrently { store.cli(v1, "config-export", stdin = idle) }.outcome().payload() shouldBe store.build(v1).values()
            concurrently { store.cli(v1, *rotationArgs(ConfigurationHead(UUID.randomUUID(), 1), commandId("0b1")), stdin = idle) }
                .outcome()
                .shouldRefuse("stale")
        }

    private fun shouldKeepEachTextInItsField(store: CommandInstallation) {
        val member = UUID.randomUUID().toString()
        val names = listOf("system:upgrade", member, "canary-operator-7b1e")
        names.forEachIndexed { index, name ->
            store.accepts { store.reset(v1, store.head(), set(20 + index), operator = name, reason = "canary-reason-$index").payload() }
        }
        val items = store.build(v1).history()["items"]
        items.map { it["actor"].textValue() } shouldBe names.reversed().map { "host:$it" } + "system:import"
        items.map { it["action"].textValue() } shouldBe listOf("repair", "repair", "repair", "import")
        store.columnsHolding(names.last()) shouldContainExactlyInAnyOrder listOf("revisions.actor", "commands.actor", "audit.actor")
        store.columnsHolding("canary-reason") shouldBe setOf("commands.command_json")
        items.toString() shouldNotContain "canary-reason"

        val old = store.head()
        val args = rotationArgs(old, commandId("0b2"), reason = "canary-reason-rotation", backup = "canary-backup-4c")
        val rotated = store.accepts { store.cli(v1, *args) }
        listOf("canary-backup", "canary-reason", CommandActors.OPERATOR).forEach { rotated.stdout + rotated.stderr shouldNotContain it }
        store.columnsHolding("canary-backup") shouldBe setOf("commands.command_json")
        val command = store.installation.json("system_config_commands", "command_json", "action = 'rotate'")
        listOf(command["reason"], command["backup_ref"]).map { it.textValue() } shouldBe
            listOf("canary-reason-rotation", "canary-backup-4c")
        store.changesNothing {
            store.cli(v1, *rotationArgs(old, commandId("0b2"))).shouldRefuse("command_conflict")
        }
    }

    private fun shouldAcceptTheLargestInput(store: CommandInstallation) {
        val wide = "\uD83D\uDE00"
        val operator = wide.repeat(HostText.MAX_OPERATOR)
        val reason = wide.repeat(HostText.MAX_REASON)
        val document = set(30).padEnd(ConfigurationProposal.MAX_BYTES)
        store.accepts { store.reset(v1, store.head(), document, operator = operator, reason = reason).payload() }
        val actor = store.build(v1).history()["items"].first()["actor"]
        actor.textValue() shouldBe "host:$operator"
        val backup = wide.repeat(HostText.MAX_BACKUP_REFERENCE)
        store.accepts { store.cli(v1, *rotationArgs(store.head(), commandId("0b3"), backup = backup)).payload() }
    }

    private fun shouldRefuseWithoutTheModule() {
        val old = CommandInstallation(UpgradeInstallation.preModule("commands_old"))
        val base = ConfigurationHead(UUID.randomUUID(), 1)
        val before = metadataFingerprint(old.database)
        old.cli(v1, "config-export").shouldRefuse("store_unavailable")
        old.reset(v1, base, RESET).shouldRefuse("store_unavailable")
        old.cli(v1, *rotationArgs(base, commandId("0b1"))).shouldRefuse("store_unavailable")
        metadataFingerprint(old.database) shouldBe before
        old.installation.shouldStillBootstrapMfa()
        val unreachable = old.cli(v1, "config-export", properties = mapOf("spring.datasource.password" to CANARY))
        (unreachable.exitCode to unreachable.stdout) shouldBe (1 to "")
        unreachable.stderr shouldNotContain CANARY
    }

    @Test
    fun validationAndTags() {
        val store = CommandInstallation.started("validation")
        val build = store.build(v1)
        val refused = listOf("0", "36501", "2147483647", "2147483648", "9".repeat(40), "1.5", "\"7\"")
        for (value in refused) {
            withClue(value) {
                store.changesNothing {
                    val base = store.head()
                    build.preview(base, set(value)) shouldRefuse "invalid/invalid_value/$UPGRADE_TEST_KEY"
                    build.save(base, set(value)) shouldRefuse "invalid/invalid_value/$UPGRADE_TEST_KEY"
                    store.reset(v1, base, set(value)).shouldRefuse("invalid_value")
                    store.baseline(value) { store.reset(v1, base, RESET).shouldRefuse("invalid_value") }
                }
            }
        }
        for (value in listOf(1, 36_500)) {
            withClue(value) {
                build
                    .preview(store.head(), set(value))
                    .payload()["changes"]
                    .single()["after"]["value"]
                    .intValue() shouldBe value
                store.accepts { build.save(store.head(), set(value)).payload() }
                build.values()["values"][UPGRADE_TEST_KEY].intValue() shouldBe value
                store.accepts { store.reset(v1, store.head(), set(value + 1 - 2 * (value / 36_500))).payload() }
                store.baseline(value.toString()) { store.accepts { store.reset(v1, store.head(), RESET).payload() } }
                build.values()["values"][UPGRADE_TEST_KEY].intValue() shouldBe value
            }
        }
        shouldJudgeTagsAlike(store, build)
        shouldMatchTheGoldens()
    }

    /** Runs [block] with [value] as the head's baseline of the window, then puts the baseline back in every revision. */
    private fun CommandInstallation.baseline(
        value: String,
        block: () -> Unit,
    ) {
        val path = "origins_json, '{$UPGRADE_TEST_KEY,value}'"
        damage("origins_json", "jsonb_set($path, '$value')")
        try {
            block()
        } finally {
            migrator.update("UPDATE public.system_config_revisions SET origins_json = jsonb_set($path, '14')")
        }
    }

    private fun shouldJudgeTagsAlike(
        store: CommandInstallation,
        build: CommandBuild,
    ) {
        val head = store.head()
        val good = ConfigurationTag.format(head)
        val other = ConfigurationTag.format(ConfigurationHead(UUID.randomUUID(), head.revision))
        val tags =
            listOf(
                emptyList<String>() to "precondition_required/precondition_required",
                listOf("*") to "invalid/malformed_tag",
                listOf("W/$good") to "invalid/malformed_tag",
                listOf(good.trim('"')) to "invalid/malformed_tag",
                listOf("$good, $good") to "invalid/malformed_tag",
                listOf(good, good) to "invalid/malformed_tag",
                listOf(ConfigurationTag.format(head.copy(revision = 1))) to "stale/stale",
                listOf(other) to "stale/stale",
            )
        val proposal = set(99).toByteArray()
        store.changesNothing {
            val failures = store.failures().size
            for ((tag, expected) in tags) {
                build.server.preview(request(), tag, proposal) shouldRefuse expected
                store.failures().size shouldBe failures + tags.indexOfFirst { it.first === tag }
                build.server.save(request(), tag, UUID.randomUUID().toString(), proposal) shouldRefuse expected
            }
            val mixed = Proposals.of(change(98), change(1, key = "test.unknown"))
            build.save(head, mixed) shouldRefuse "invalid/unknown_key"
            build.server
                .preview(request(), listOf(good), proposal)
                .payload()["changes"]
                .single()["after"]["value"]
                .intValue() shouldBe 99
        }
        store.accepts { build.server.save(request(), listOf(good), UUID.randomUUID().toString(), proposal).payload() }
    }

    /** The documented examples from the real serializers over a real start, upgrade and rotation. */
    private fun shouldMatchTheGoldens() {
        val first = ShippedSettings.firstWriter
        val third = first.plus(ShippedSettings.window.entry(1), ShippedSettings.window.entry(2))
        val store = CommandInstallation.started("goldens", first)
        val rotated = UUID.randomUUID()
        val old = store.head()
        val goldens = CommandGoldens(mapOf(old.generation to commandId("001"), rotated to commandId("002")))
        val proposal = goldens.read("proposal").toString()
        val saver = store.build(first)
        goldens.shouldMatch("preview", saver.preview(old, proposal).payload())
        val refusal = saver.preview(old, set(0)).refusal()
        goldens.shouldMatch("validation-error", parsedJson(refusal.details().toString()))
        goldens.shouldMatch("receipt", saver.save(old, proposal, commandId("0b1")).payload())
        goldens.shouldMatch("stored-command", store.installation.json("system_config_commands", "command_json", "TRUE"))
        store.installation.start(third) {}

        val build = store.build(third, newGeneration = { rotated })
        val detail = build.detail(3)
        store.reset(third, store.head(), RESET, commandId("0b2")).payload()
        val exported = store.cli(third, "config-export")
        val values = build.values()
        // Check B. An origin has the three documented names, whatever else the store keeps beside them.
        for (document in listOf(values, exported.payload(), detail)) {
            document["origins"].map { origin -> origin.fieldNames().asSequence().toList() } shouldBe
                List(2) { listOf("value", "input_kind", "alias") }
            document.toString() shouldNotContain "initial_absent"
        }
        exported.stdout shouldNotContain "initial_absent"
        store.installation.json("system_config_revisions", "origins_json", "revision = 4").toString() shouldContain "initial_absent"
        exported.payload() shouldBe values
        goldens.shouldMatch("history-detail", detail)
        goldens.shouldMatch("values", values)
        goldens.shouldMatch("catalog", build.server.catalog(request()).payload())
        goldens.shouldMatch("history", build.history())
        val command = HostCommand(store.head(), commandId("0b3"), REASON)
        goldens.shouldMatch("rotation-receipt", build.host.rotate(request(HOST), command, BACKUP).payload())
    }

    @Test
    fun historyAcrossSave() {
        val promoted = ShippedSettings.promoted
        val store = CommandInstallation.started("history", promoted.first(1).external())
        store.installation.start(promoted) {}
        val build = store.build(promoted)
        listOf(7, 8, 9).forEach { store.accepts { build.save(store.head(), set(it)).payload() } }
        val pinned = store.head()

        val first = build.server.history(request(), limit = 2).payload()
        build.save(store.head(), set(10)).payload()
        val second = build.server.history(request(), limit = 2, cursor = first["next_cursor"].textValue()).payload()
        val last = build.server.history(request(), limit = 2, cursor = second["next_cursor"].textValue()).payload()
        listOf(first, second, last).flatMap { it["items"] }.map { it["revision"].longValue() } shouldBe listOf(5L, 4L, 3L, 2L, 1L)
        listOf(first, second, last).map { it["revision"].longValue() }.toSet() shouldBe setOf(pinned.revision)
        last["next_cursor"].isNull shouldBe true

        for (limit in listOf(0, 101)) build.server.history(request(), limit = limit) shouldRefuse "invalid/limit_out_of_range"
        build.server.history(request(), cursor = "x") shouldRefuse "invalid/malformed_cursor"

        val detail = build.detail(4)
        val where = "revision = 4"
        detail["values"] shouldBe store.installation.json("system_config_revisions", "values_json", where)
        detail["versions"] shouldBe store.installation.json("system_config_revisions", "versions_json", where)
        val origin = store.installation.json("system_config_revisions", "origins_json", where)[UPGRADE_TEST_KEY]
        listOf("value", "input_kind", "alias").forEach { detail["origins"][UPGRADE_TEST_KEY][it] shouldBe origin[it] }

        store.changesNothing {
            build.save(store.head(), restore(1)) shouldRefuse "invalid/key_absent_at_revision/$UPGRADE_TEST_KEY"
            build.save(store.head(), restore(99)) shouldRefuse "revision_missing/revision_missing/$UPGRADE_TEST_KEY"
            build.server.historyDetail(request(), 99) shouldRefuse "revision_missing/revision_missing"
        }
        store.accepts { build.save(store.head(), restore(3)).payload() }
        build.values()["values"][UPGRADE_TEST_KEY].intValue() shouldBe 7

        store.cli(promoted, *rotationArgs(store.head(), commandId("0b1"))).payload()
        store.build(promoted).server.history(request(), cursor = first["next_cursor"].textValue()) shouldRefuse "stale/stale"
    }

    @Test
    fun concurrentRetry() {
        val store = CommandInstallation.started("retry")
        val base = store.head()
        lateinit var loser: CompletableFuture<ConfigurationAnswer>
        val contender = store.build(v1)
        val lostReply =
            StoreFault(
                beforeCommit = {
                    loser = concurrently { contender.save(base, set(8)) }
                    shouldWaitForTheLock(store)
                },
                afterCommit = { error("the reply was lost") },
            )
        val winner = store.build(v1, fault = lostReply)
        val operation = commandId("0b1")
        store.accepts {
            winner.save(base, set(7), operation) shouldRefuse "unavailable/commit_failed"
            loser.outcome() shouldRefuse "stale/stale"
        }
        store.failures() shouldBe listOf("stale")
        store.accepts { contender.save(store.head(), set(9)).payload() }

        store.changesNothing {
            shouldKeepTheNumberKind(store, winner, base, operation)

            val conflict = "command_conflict/command_conflict"
            winner.save(base, set(8), operation) shouldRefuse conflict
            winner.save(store.head(), set(7), operation) shouldRefuse conflict
            winner.save(base, set(7), operation, OTHER_ADMIN) shouldRefuse conflict
            winner.repair(base, set(7), operation) shouldRefuse conflict
            store.cli(v1, *rotationArgs(base, operation)).shouldRefuse("command_conflict")
            winner.live = { it != ADMIN.principalId }
            winner.save(base, set(7), operation) shouldRefuse "denied/denied"

            val absent = contender.service(access = null)
            val tag = listOf(ConfigurationTag.format(base))
            absent.save(request(), tag, operation.toString(), set(7).toByteArray()) shouldRefuse "denied/denied"
            contender.server.save(request(HOST), tag, operation.toString(), set(7).toByteArray()) shouldRefuse "denied/denied"
            contender.server.export(request()) shouldRefuse "denied/denied"
            contender.service(HostConfigurationAccess).values(request()) shouldRefuse "denied/denied"
            contender.service(HostConfigurationAccess).export(request()) shouldRefuse "denied/denied"
        }
    }

    private fun shouldWaitForTheLock(store: CommandInstallation) =
        check(store.database.awaitLockOrSecondSupplier(ConfigurationBootInputs())) { "The second writer did not wait for the singleton" }

    /**
     * The exact integer replays after a later save. `7.0` and `7e0` have its magnitude, and JSONB respelled the stored request
     * to `7`, so the accepted number kind is read again from the result revision: each is another request, and conflicts.
     */
    private fun shouldKeepTheNumberKind(
        store: CommandInstallation,
        winner: CommandBuild,
        base: ConfigurationHead,
        operation: UUID,
    ) {
        val effects = store.effects()
        val failures = store.failures()
        val from = store.databaseClock()
        val replayed = winner.save(base, set(7), operation).payload()
        val receipt = store.installation.json("system_config_commands", "receipt_json", "operation_id = '$operation'")
        (replayed["replayed"].booleanValue() to store.failures()) shouldBe (true to failures)
        (replayed as ObjectNode).without<JsonNode>("replayed") shouldBe receipt
        replayed["revision"].longValue() shouldBe base.revision + 1

        for (token in listOf("7.0", "7e0")) {
            withClue(token) {
                val events = store.failures()
                val refused = winner.save(base, set(token), operation)
                refused shouldRefuse CONFLICT
                val refusal = refused.refusal()
                store.failureEvent(refusal.correlationId, from, store.databaseClock(), "save", ADMIN.actor, "conflict", store.head())
                store.failures() shouldBe events + "conflict"
            }
        }
        val events = store.failures()
        val again = winner.save(base, set(7), operation).payload()
        ((again["replayed"].booleanValue() to store.failures()) to store.effects()) shouldBe ((true to events) to effects)
        (again as ObjectNode).without<JsonNode>("replayed") shouldBe receipt
    }

    /** The correlation ID a refusal of `dp-admin` names on stderr. */
    private fun DpAdminCli.Result.correlationId(): UUID =
        UUID.fromString(STDERR_CORRELATION.find(stderr)?.groupValues?.get(1) ?: error("dp-admin printed no correlation ID: $stderr"))

    @Test
    fun installerRace() {
        val released = ShippedSettings.window.first(3)
        val saveFirst = CommandInstallation.started("save_first")
        lateinit var start: CompletableFuture<ConfigurationFirstRead>
        val edge =
            StoreFault(beforeCommit = {
                start = concurrently { saveFirst.installation.start(released) { it.firstRead } }
                shouldWaitForTheLock(saveFirst)
            })
        saveFirst.build(v1, fault = edge).save(saveFirst.head(), set(7)).payload()
        start.outcome() shouldBe ConfigurationFirstRead(saveFirst.head(), 10)
        saveFirst.head().revision shouldBe 3
        saveFirst.effects() shouldBe listOf(3, 1, 3)
        val build = saveFirst.build(released)
        build.values()["origins"][UPGRADE_TEST_KEY]["value"].intValue() shouldBe 14

        // Check A. One change for each installed step and only the documented names of each.
        val installed =
            parsedJson(
                """
                [{"key":"test.window-days","action":"define","before":{"version":1,"value":7},"after":{"version":2,"value":7}},
                 {"key":"test.window-days","action":"set","before":{"version":2,"value":7},"after":{"version":3,"value":10}}]
                """.trimIndent(),
            )
        for (item in listOf(build.history()["items"].first(), build.detail(3))) {
            listOf(item["action"], item["actor"]).map { it.textValue() } shouldBe listOf("upgrade", "system:upgrade")
            item["changes"].toPrettyString() shouldBe installed.toPrettyString()
            for (name in listOf("release_identity", "policy")) item.toString() shouldNotContain name
        }
        val audit = saveFirst.installation.json("system_config_audit", "changes_json", "action = 'upgrade'").toString()
        for (name in listOf("release_identity", "policy")) audit shouldContain name

        val installerFirst = CommandInstallation.started("installer_first")
        val superseded = installerFirst.head()
        val waiting = installerFirst.build(released)
        lateinit var saved: CompletableFuture<ConfigurationAnswer>
        val installing =
            StoreFault(beforeCommit = {
                saved = concurrently { waiting.save(superseded, set(7)) }
                shouldWaitForTheLock(installerFirst)
            })
        installerFirst.installation.start(released, fault = installing) { it.firstRead.value } shouldBe 10
        saved.outcome() shouldRefuse "stale/stale"
        installerFirst.head() shouldBe superseded.copy(revision = 2)
        installerFirst.effects() shouldBe listOf(2, 0, 2)
        installerFirst.failures() shouldBe listOf("stale")
    }

    @Test
    fun auditAndSignalFaults() {
        val store = CommandInstallation.started("faults")
        val signals = RecordedSignals()
        val build = store.build(v1, notifier = signals)
        val base = store.head()
        store.failingAudit("success") {
            // Compared after each command from a connection of its own, so a revision that outlives its audit row shows here.
            store.changesNothing { build.save(base, set(7)) shouldRefuse "unavailable/audit_failed" }
            store.changesNothing { store.reset(v1, base, set(7)).shouldRefuse("audit_failed") }
            store.changesNothing { store.cli(v1, *rotationArgs(base, commandId("0b1"))).shouldRefuse("audit_failed") }
        }
        store.head() shouldBe base
        store.failures() shouldBe listOf("audit_failed", "audit_failed", "audit_failed")

        store.changesNothing {
            build.save(base, Proposals.of(change("\"$CANARY\""), change(1, key = CANARY))) shouldRefuse "invalid/unknown_key"
            store.failures().last() shouldBe "invalid"
            store.columnsHolding(CANARY).shouldBeEmpty()
            val events = store.failures().size
            store.failingAudit("failure") { build.save(base, set("\"$CANARY\"")) } shouldRefuse "invalid/invalid_value/$UPGRADE_TEST_KEY"
            store.failures().size shouldBe events
        }
        signals.heads.shouldBeEmpty()

        val calls = mutableListOf<ConfigurationHead>()
        val throwing =
            ConfigurationChangeNotifier { generation, revision ->
                calls += ConfigurationHead(generation, revision)
                error("the channel is down")
            }
        val unheard = store.build(v1, notifier = throwing)
        val operation = commandId("0b2")
        val receipt = store.accepts { unheard.save(base, set(7), operation).payload() }
        calls shouldBe listOf(store.head())
        receipt["revision"].longValue() shouldBe store.head().revision
        store.changesNothing { unheard.save(base, set(7), operation).payload()["replayed"].booleanValue() shouldBe true }
        calls.size shouldBe 1
    }

    @Test
    fun invalidHeadRepair() {
        for (business in listOf(false, true)) shouldRepairForTheNextBoot(business)
        shouldNotRepairAnythingElse()
    }

    /** Two managed targets that must both hold a value. */
    private val required =
        ShippedSettings.firstWriter.edit(1, "default: {kind: absent}", "default: {kind: literal, value: hello}")

    private fun shouldRepairForTheNextBoot(business: Boolean) {
        val store = CommandInstallation(UpgradeInstallation.create("commands_repair_$business"))
        val properties = mapOf("datapipelines.business.enabled" to business.toString())
        val fallback = mapOf(UPGRADE_TEST_KEY to "21", UPGRADE_NOTE_KEY to "deployed")
        store.boot(required, properties).use { observed(it).value shouldBe 14 }
        store.damage("values_json", "jsonb_set(values_json - '$UPGRADE_NOTE_KEY', '{$UPGRADE_TEST_KEY}', '\"mistyped\"')")
        val base = store.head()
        store.changesNothing {
            refusal { store.boot(required, properties + fallback) } shouldContain "(missing_managed_value)"
            val export = store.cli(required, "config-export", properties = properties).shouldRefuse("invalid_value")
            export.stderr shouldContain "generation=${base.generation} revision=${base.revision}"
            store.reset(required, base, RESET, properties = properties).shouldRefuse("missing_managed_value")
        }
        val both = Proposals.of("""{"key":"$UPGRADE_NOTE_KEY","action":"reset"}""", change(9))
        store.accepts { store.reset(required, base, both, properties = properties).payload() }
        val events = "SELECT count(*) FROM public.system_config_audit WHERE outcome = 'success' AND action = 'repair'"
        store.migrator.queryForObject(events, Int::class.java) shouldBe 1
        store.boot(required, properties + fallback).use { observed(it) shouldBe ConfigurationFirstRead(store.head(), 9) }
        store.cli(required, "config-export", properties = properties).payload()["values"] shouldBe
            parsedJson("""{"$UPGRADE_TEST_KEY":9,"$UPGRADE_NOTE_KEY":"hello"}""")
    }

    /** Starts the whole application with [shipped] as its catalog and one eager reader of the window. */
    private fun CommandInstallation.boot(
        shipped: ShippedSettings,
        overrides: Map<String, String>,
    ) = SpringApplicationBuilder(DatapipelinesApplication::class.java)
        .registerShutdownHook(false)
        .initializers(shipped.wholeApplication())
        .run(*(database.bootProperties() + overrides).map { (key, value) -> "--$key=$value" }.toTypedArray())

    private fun shouldNotRepairAnythingElse() {
        val sound = CommandInstallation.started("unrepairable", required)
        val head = sound.head()

        /** [event] is the audit reason of the refusal and the target it may name, or none when no head was known. */
        fun damaged(
            name: String,
            reason: String,
            event: Pair<String, ConfigurationHead?>,
            proposal: String = set(9),
            damage: CommandInstallation.() -> Unit,
        ) = withClue(name) {
            val store = sound.copy("commands_$name")
            store.damage()
            val rows = store.durable()
            val events = store.failures()
            val from = store.databaseClock()
            val repair = store.reset(required, head, proposal).shouldRefuse(reason)
            // `durable` leaves failure events out, so the event this refusal records is read from this connection.
            store.failureEvent(repair.correlationId(), from, store.databaseClock(), "repair", HOST.actor, event.first, event.second)
            store.failures() shouldBe events + event.first
            store.durable() shouldBe rows
        }

        damaged("baseline", "invalid_state", event = "unavailable" to head) { damage("origins_json", "origins_json - '$UPGRADE_NOTE_KEY'") }
        damaged("reset_baseline", "invalid_value", event = "invalid" to head, proposal = RESET) {
            damage("origins_json", "jsonb_set(origins_json, '{$UPGRADE_TEST_KEY,value}', '0')")
        }

        // Each copy keeps its revisions. A completion marker that was reset, or removed, is no installation that never started.
        damaged("pointer", "invalid_state", event = "unavailable" to null) {
            migrator.update(
                "UPDATE public.system_config_state SET first_run = TRUE, generation = NULL, head_revision = NULL, initialized_at = NULL",
            )
        }
        damaged(
            "singleton",
            "missing_singleton",
            event = "unavailable" to null,
        ) { migrator.update("DELETE FROM public.system_config_state") }
        damaged("history", "version_gap", event = "unavailable" to null) {
            migrator.update("DELETE FROM public.system_config_settings WHERE key = '$UPGRADE_NOTE_KEY'")
        }
    }

    @Test
    fun olderWriter() {
        val store = CommandInstallation.started("older")
        val saver = store.build(v1)
        store.accepts { saver.save(store.head(), set(7)).payload() }
        store.installation.open(v1).use { context ->
            val provider = context.getBean(ConfigurationSnapshotProvider::class.java)
            val base = store.head()
            val newer = v1.plus(definitionOnly(2))

            // Check C. A build with one more step may not write the installation it has not upgraded yet.
            store.shouldRefuseWritesOf(newer, base)
            store.accepts { store.reset(v1, base, set(8)).payload() }

            store.installation.start(newer) { it.shouldServe(version = 2, value = 8) }
            provider.capture()?.target?.id shouldBe base
            store.shouldRefuseWritesOf(v1, base, store.build(v1, provider = provider))
            store.shouldRefuseWritesOf(v1, store.head(), store.build(v1, provider = provider))
        }
        // An older build gives out the whole installation or nothing. This one changed no value the older build cannot read.
        val export = store.cli(v1, "config-export").payload()
        export shouldBe store.cli(v1.plus(definitionOnly(2)), "config-export").payload()
        export["values"][UPGRADE_TEST_KEY].intValue() shouldBe 8
        val lost = store.copy("commands_older_lost")
        lost.damage("values_json", "'{}'")
        lost.cli(v1, "config-export").shouldRefuse("missing_managed_value")

        store.migrator.update(
            "UPDATE public.system_config_revisions SET minimum_reader_version = 2 WHERE revision = ?",
            store.head().revision,
        )
        refusal { store.installation.open(v1) } shouldContain "(reader_floor_incompatible)"
        store.changesNothing {
            store.cli(v1, "config-export").shouldRefuse("reader_floor_incompatible")
            store.reset(v1, store.head(), RESET).shouldRefuse("reader_floor_incompatible")
            store.cli(v1, *rotationArgs(store.head(), commandId("0b1"))).shouldRefuse("reader_floor_incompatible")
        }
    }

    private fun CommandInstallation.shouldRefuseWritesOf(
        shipped: ShippedSettings,
        base: ConfigurationHead,
        build: CommandBuild = build(shipped),
    ) = changesNothing {
        val failures = failures()
        reset(shipped, base, set(9)).shouldRefuse("incompatible")
        failures() shouldBe failures + "incompatible"
        cli(shipped, *rotationArgs(base, commandId("0b9"))).shouldRefuse("incompatible")
        build.preview(base, set(9)) shouldRefuse "incompatible/incompatible"
        build.save(base, set(9)) shouldRefuse "incompatible/incompatible"
        failures() shouldBe failures + List(3) { "incompatible" }
    }

    @Test
    fun rotateAcrossCommit() {
        val source = CommandInstallation.started("rotation")
        source.accepts { source.build(v1).save(source.head(), set(7), commandId("0b0")).payload() }
        source.installation.shouldStillBootstrapMfa()
        val others = metadataFingerprint(source.database).filterKeys { !it.startsWith("system_config") }
        val old = source.head()
        val operation = commandId("0b1")
        for (edge in listOf("before", "after")) {
            withClue("halted $edge the commit") {
                val store = source.copy("commands_rotation_$edge")
                haltedRotation(store, edge, old, operation)
                val committed = edge == "after"
                store.effects() shouldBe source.effects().map { it + if (committed) 1 else 0 }
                (store.head() == old) shouldBe !committed

                val receipt = store.cli(v1, *rotationArgs(old, operation)).payload()
                receipt["replayed"].booleanValue() shouldBe committed
                store.effects() shouldBe source.effects().map { it + 1 }
                shouldCarryTheHead(store, old, receipt)
                shouldRestartAndReplay(store, old, operation, receipt)
                metadataFingerprint(store.database).filterKeys { it in others } shouldBe others
            }
        }
    }

    private fun haltedRotation(
        store: CommandInstallation,
        edge: String,
        base: ConfigurationHead,
        operation: UUID,
    ) {
        val login =
            mapOf(
                "SPRING_DATASOURCE_URL" to store.database.database.jdbcUrl,
                "SPRING_DATASOURCE_USERNAME" to MetadataLogins.RUNTIME,
                "SPRING_DATASOURCE_PASSWORD" to store.database.database.password,
            )
        ConfigurationBootProcess.commandProbe(outside, login, edge, rotationArgs(base, operation).toList()).use { child ->
            child.await("the $edge edge") { ConfigurationCommandProbe.MARKER + edge in it }
            child.kill()
        }
    }

    private fun shouldCarryTheHead(
        store: CommandInstallation,
        old: ConfigurationHead,
        receipt: JsonNode,
    ) {
        val target = store.head()
        target.revision shouldBe 1
        receipt["new_generation"].textValue() shouldBe target.generation.toString()
        val columns = "versions_json, values_json, origins_json, exact_numbers_json, minimum_reader_version"

        fun carried(id: ConfigurationHead) =
            store.migrator.queryForMap(
                "SELECT ($columns)::text AS carried FROM public.system_config_revisions WHERE generation = ? AND revision = ?",
                id.generation,
                id.revision,
            )
        carried(target) shouldBe carried(old)
        store.migrator.queryForMap(
            "SELECT parent_generation, parent_revision, action, actor FROM public.system_config_revisions WHERE generation = ?",
            target.generation,
        ) shouldBe
            mapOf(
                "parent_generation" to old.generation,
                "parent_revision" to old.revision,
                "action" to "rotate",
                "actor" to HOST.actor,
            )
        val recoveries = "SELECT count(*) FROM public.system_config_audit WHERE action = 'rotate' AND outcome = 'success'"
        store.migrator.queryForObject(recoveries, Int::class.java) shouldBe 1
    }

    private fun shouldRestartAndReplay(
        store: CommandInstallation,
        old: ConfigurationHead,
        operation: UUID,
        receipt: JsonNode,
    ) {
        store.changesNothing { store.installation.start(v1) { it.shouldServe(version = 1, value = 7) } }
        store.accepts { store.reset(v1, store.head(), RESET).payload() }
        val current = store.head()
        store.changesNothing {
            val again = store.cli(v1, *rotationArgs(old, operation)).payload()
            for (name in listOf("operation_id", "old_generation", "new_generation", "head_revision")) again[name] shouldBe receipt[name]
            again["replayed"].booleanValue() shouldBe true
            val varied =
                listOf(
                    rotationArgs(old, operation, operator = "Another"),
                    rotationArgs(old, operation, reason = "Another"),
                    rotationArgs(old, operation, backup = "another"),
                    rotationArgs(old.copy(revision = 1), operation),
                    rotationArgs(old, commandId("0b0")),
                )
            varied.forEach { store.cli(v1, *it).shouldRefuse("command_conflict") }
            store.cli(v1, *rotationArgs(old, commandId("0b5"))).shouldRefuse("stale")
            store.cli(v1, *rotationArgs(old.copy(generation = UUID.randomUUID()), operation)).shouldRefuse("stale")
            // The old generation reached the same revision number as the new one.
            old.revision shouldBe current.revision
            store.build(v1).save(old, set(9)) shouldRefuse "stale/stale"
            store.reset(v1, old, set(9), operation).shouldRefuse("stale")
        }
        store.accepts { store.cli(v1, *rotationArgs(current, commandId("0b6"))).payload() }
        store.changesNothing { store.cli(v1, *rotationArgs(old, operation)).shouldRefuse("stale") }
    }

    private companion object {
        const val CANARY = "canary-configuration-5d20"
        const val DEADLINE_SECONDS = 120L
        const val CONFLICT = "command_conflict/command_conflict"
        const val READ_CANARY = "canary-stdin-read-6e91"
        const val READ_FAILURE =
            "dp-admin: config-reset could not read its proposal from stdin; nothing was submitted. Run the command again."
        val STDERR_CORRELATION = Regex("correlation_id=([0-9a-f-]{36})")
    }
}
