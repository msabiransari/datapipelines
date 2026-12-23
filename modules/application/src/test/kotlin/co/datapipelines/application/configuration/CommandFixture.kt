package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.UUID

/** The mapper that reads and writes documents as a caller would. */
internal object CommandDocuments {
    val JSON = ObjectMapper()
}

internal const val DAYS = "test.window-days"
internal const val NOTE = "test.window-note"
internal val FIRST: UUID = id("001")
internal val SECOND: UUID = id("002")
internal val ADMIN = ConfigurationCaller.Session(id("0a1"))
internal val OTHER_ADMIN = ConfigurationCaller.Session(id("0a2"))
internal val OPERATOR = ConfigurationCaller.Host("Operator One")
internal val CORRELATION: UUID = id("0c1")

internal fun id(suffix: String): UUID = UUID.fromString("00000000-0000-4000-8000-000000000$suffix")

internal fun edit(
    value: Any?,
    key: String = DAYS,
): ByteArray = proposal(mapOf("key" to key, "action" to "set", "value" to value))

/** A proposal that sets [key] to the JSON number [token] exactly as written: `7`, `7.0` and `7e0` are three requests. */
internal fun numberToken(
    token: String,
    key: String = DAYS,
): ByteArray = """{"changes":[{"key":"$key","action":"set","value":$token}]}""".toByteArray()

internal fun reset(key: String = DAYS): ByteArray = proposal(mapOf("key" to key, "action" to "reset"))

internal fun restore(revision: Long): ByteArray = proposal(mapOf("key" to DAYS, "action" to "restore", "from_revision" to revision))

internal fun proposal(vararg changes: Map<String, Any?>): ByteArray = CommandDocuments.JSON.writeValueAsBytes(mapOf("changes" to changes))

internal fun ConfigurationHead.tag(): List<String> = listOf(ConfigurationTag.format(this))

internal fun golden(name: String): JsonNode =
    checkNotNull(
        CommandDocuments::class.java.getResourceAsStream("/configuration/commands/$name.json"),
    ).use(CommandDocuments.JSON::readTree)

/** What a caller would parse from the wire. */
internal fun JsonNode.wire(): JsonNode = CommandDocuments.JSON.readTree(CommandDocuments.JSON.writeValueAsBytes(this))

internal fun ConfigurationAnswer.payload(): JsonNode {
    check(this is ConfigurationAnswer.Given) { "refused: ${(this as ConfigurationAnswer.Refused).refusal.reason}" }
    return payload.wire()
}

internal fun ConfigurationAnswer.refusal(): ConfigurationRefusal {
    check(this is ConfigurationAnswer.Refused) { "given: ${(this as ConfigurationAnswer.Given).payload}" }
    return refusal
}

internal fun ConfigurationAnswer.shouldRefuse(
    code: ConfigurationRefusalCode,
    reason: ConfigurationReason,
    key: String? = null,
) = with(refusal()) { Triple(this.code, this.reason, this.key) shouldBe Triple(code, reason, key) }

/** Where one installation keeps its rows, and what a test may see of them. */
internal interface CommandRows {
    fun startupStore(): ConfigurationStore

    fun commandStore(): ConfigurationCommandStore

    fun head(): ConfigurationHead

    /** Every configuration row but the failure events. */
    fun durable(): List<String>

    /** Action, actor, reason, target revision, changes and correlation ID of each failure event, oldest first. */
    fun failures(): List<List<String?>>

    /** Revisions, receipts and success events. */
    fun counts(): List<Int>
}

/** One installation over [rows], and the builds that work on it. */
internal class CommandFixture(
    private val rows: CommandRows,
) {
    var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    var generation: UUID = FIRST

    fun build(
        text: String = releases(1),
        rules: List<ConfigurationRule> = emptyList(),
        readerVersion: Int = ConfigurationEngine.READER_CONTRACT_VERSION,
        store: ConfigurationCommandStore = rows.commandStore(),
    ): Build = Build(text, rules, readerVersion, store)

    /** One process with its own catalog, provider and signals. */
    inner class Build(
        text: String,
        rules: List<ConfigurationRule>,
        readerVersion: Int,
        val store: ConfigurationCommandStore,
    ) {
        private val adapters = SettingsAdapterRegistry(listOf(RecordingAdapter(DAYS, mutableListOf())))
        val provider = ConfigurationSnapshotProvider()
        val signals = mutableListOf<ConfigurationHead>()
        val storageFailures = mutableListOf<RuntimeException>()
        var failSignal = false
        var live: (UUID) -> Boolean = { true }
        val engine =
            ConfigurationEngine(
                catalog = SettingsCatalogLoader(adapters).load(text.toByteArray()),
                adapters = adapters,
                store = rows.startupStore(),
                provider = provider,
                firstRunInputs = { FirstRunInputs() },
                newGeneration = { generation },
                now = { now },
                notifier = { generation, revision ->
                    signals += ConfigurationHead(generation, revision)
                    check(!failSignal) { CANARY }
                },
                rules = rules,
                readerVersion = readerVersion,
            )
        val server = service(InteractiveConfigurationAccess { live(it) })
        val host = service(HostConfigurationAccess)

        fun service(
            access: ConfigurationAccess?,
            serving: ConfigurationAdmissionDecision? = null,
        ): ConfigurationCommands = ConfigurationCommands(engine, store, access, serving) { storageFailures += it }

        fun start(): Build = apply { check(engine.initialize() is ConfigurationOutcome.Applied) { "the build did not start" } }

        fun save(
            base: ConfigurationHead,
            proposal: ByteArray,
            operation: UUID = UUID.randomUUID(),
            caller: ConfigurationCaller = ADMIN,
        ): ConfigurationAnswer = server.save(request(caller), base.tag(), operation.toString(), proposal)

        fun preview(
            base: ConfigurationHead,
            proposal: ByteArray,
        ): ConfigurationAnswer = server.preview(request(ADMIN), base.tag(), proposal)

        fun repair(
            base: ConfigurationHead,
            proposal: ByteArray,
            operation: UUID = UUID.randomUUID(),
            caller: ConfigurationCaller = OPERATOR,
            reason: String = "Restore the approved window",
        ): ConfigurationAnswer = host.reset(request(caller), HostCommand(base, operation, reason), proposal)

        fun rotate(
            base: ConfigurationHead,
            operation: UUID = UUID.randomUUID(),
            caller: ConfigurationCaller = OPERATOR,
            reason: String = "Restored backup",
            backup: String = "backup-2026-01-01",
        ): ConfigurationAnswer = host.rotate(request(caller), HostCommand(base, operation, reason), backup)
    }

    fun request(caller: ConfigurationCaller = ADMIN) = ConfigurationRequest(caller, CORRELATION)

    fun head(): ConfigurationHead = rows.head()

    fun failures(): List<List<String?>> = rows.failures()

    fun counts(): List<Int> = rows.counts()

    /** Runs [block] and requires that it leaves every durable row as it was. */
    fun <T> unchanged(block: () -> T): T {
        val before = rows.durable()
        return block().also { withClue("a refused command changed the store") { rows.durable() shouldBe before } }
    }

    companion object {
        private val first = resource("first-writer-catalog")
        private val later =
            resource("window-history")
                .substringAfter("settings:\n")
                .trimEnd()
                .split("\n\n")
                .drop(1)

        /** The catalog of the goldens with the first [count] releases of [DAYS]. The note stays at its first. */
        fun releases(count: Int): String = first.trimEnd() + later.take(count - 1).joinToString("") { "\n\n$it" } + "\n"

        private fun resource(name: String): String =
            checkNotNull(CommandFixture::class.java.getResourceAsStream("/configuration/upgrade/$name.yml")).use {
                it.readBytes().decodeToString()
            }
    }
}
