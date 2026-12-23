package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.UUID

internal const val WINDOW = "datapipelines.fixture.window-days"
internal const val LIMIT = "datapipelines.fixture.ceiling"
internal const val SUSPENDED = "datapipelines.fixture.suspended"
internal const val EMPTY = "datapipelines.fixture.empty"
internal const val EXTRA = "datapipelines.fixture.extra"
internal const val WINDOW_ALIAS = "FIXTURE_WINDOW_DAYS"
internal const val CANARY = "canary-invalid-setting-9f3a"
internal val GEN: UUID = UUID.fromString("00000000-0000-4000-8000-000000000135")
internal val OTHER_GEN: UUID = UUID.fromString("00000000-0000-4000-8000-000000000136")
internal val NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")
internal val json: JsonNodeFactory = JsonNodeFactory.instance

internal fun num(value: Int): JsonNode = json.numberNode(value)

internal class EngineFixture(
    private val text: String = engineCatalogText,
    private val rules: List<ConfigurationRule> = listOf(windowWithinCeiling),
    private val editCatalog: (SettingsCatalog) -> SettingsCatalog = { it },
) {
    val events = mutableListOf<String>()
    val window = RecordingAdapter(WINDOW, events)
    val limit = RecordingAdapter(LIMIT, events)
    val textAdapter = RecordingAdapter(EMPTY, events)
    val registry = SettingsAdapterRegistry(listOf(window, limit, textAdapter))
    val catalog = editCatalog(load(text))
    val provider = ConfigurationSnapshotProvider()
    val store = RecordingStore(provider, events)
    var inputs = FirstRunInputs()
    var supplierCalls = 0
    var failSupplier = false
    val signals = mutableListOf<ConfigurationHead>()

    val engine = engine(catalog, provider)

    /** Another process with its own build of the catalog over the same store. */
    fun engine(
        catalog: SettingsCatalog,
        provider: ConfigurationSnapshotProvider = ConfigurationSnapshotProvider(),
        publishes: Boolean = true,
    ): ConfigurationEngine =
        ConfigurationEngine(
            catalog = catalog,
            adapters = registry,
            store = store,
            provider = provider,
            firstRunInputs = {
                check(store.locked)
                supplierCalls++
                check(!failSupplier) { CANARY }
                inputs
            },
            newGeneration = { GEN },
            now = { NOW },
            notifier = { generation, revision ->
                events += "notify"
                signals += ConfigurationHead(generation, revision)
            },
            rules = rules,
            publishes = publishes,
        )

    fun load(source: String): SettingsCatalog = SettingsCatalogLoader(registry).load(source.toByteArray())

    fun boot(): ConfigurationRevision {
        val value = (engine.initialize() as ConfigurationOutcome.Applied).snapshot.target
        store.state?.head?.id shouldBe value.id
        return value
    }

    fun set(
        base: ConfigurationHead,
        value: Int,
    ): ConfigurationOutcome = engine.save(base, listOf(ConfigurationEdit.Set(WINDOW, num(value))))

    fun target(): ConfigurationRevision = requireNotNull(store.state?.head)
}

private val windowWithinCeiling =
    ConfigurationRule { values ->
        val windowDays = values[WINDOW]?.intValue()
        val ceiling = values[LIMIT]?.intValue()
        windowDays != null && ceiling != null && windowDays <= ceiling
    }

internal val engineCatalogText: String by lazy {
    checkNotNull(EngineFixture::class.java.getResourceAsStream("/configuration/engine-catalog.yml"))
        .use { it.readBytes().decodeToString() }
}

internal class RecordingAdapter(
    override val settingId: String,
    private val events: MutableList<String>,
) : SettingAdapter<BoundNumber> {
    var failBind = false
    var rejectText = false

    /** One value this adapter refuses, while it accepts every other. */
    var rejectValue: JsonNode? = null

    /** Whether the consumer refuses what it is given. */
    var failActivation = false

    /** Whether the consumer cannot be asked. */
    var failReading = false

    /** Whether the consumer serves at all. */
    var serving = true

    /** What the consumer uses. A test sets it to stand for a consumer that did not follow. */
    var active: BoundNumber? = null

    override fun validate(candidate: JsonNode): List<String> {
        events += "validate:$settingId"
        return if (rejectText || candidate == rejectValue) listOf("refused input $candidate") else emptyList()
    }

    override fun snapshot(candidate: JsonNode): BoundNumber {
        events += "bind:$settingId"
        check(!failBind) { CANARY }
        return BoundNumber(candidate.intValue(), candidate.deepCopy())
    }

    override fun activate(snapshot: BoundNumber) {
        check(!failActivation) { CANARY }
        active = snapshot
        events += "activate:$settingId"
    }

    override fun readBack(): BoundNumber? {
        check(!failReading) { CANARY }
        return active.takeIf { serving }
    }

    override fun encode(snapshot: BoundNumber): JsonNode = snapshot.stored
}

internal class BoundNumber(
    val value: Int,
    /** The typed value it was prepared from. */
    val stored: JsonNode = num(value),
)

internal class RecordingStore(
    private val provider: ConfigurationSnapshotProvider,
    private val events: MutableList<String>,
) : ConfigurationStore {
    var state: ConfigurationState? = ConfigurationState(firstRun = true)
    var failCommit = false
    var failRead = false
    var locked = false
        private set
    val history = mutableMapOf<ConfigurationHead, ConfigurationRevision>()
    val writes = mutableListOf<ConfigurationRevision>()
    val upgrades = mutableListOf<ConfigurationUpgrade>()

    override fun <T> withLockedState(block: (LockedConfiguration) -> T): T {
        check(!locked)
        locked = true
        val before = provider.capture()
        var pending: ConfigurationRevision? = null
        val tx =
            object : LockedConfiguration {
                override fun readState(): ConfigurationState? {
                    check(!failRead) { CANARY }
                    return state
                }

                override fun readRevision(id: ConfigurationHead): ConfigurationRevision? = history[id]

                override fun append(target: ConfigurationRevision) {
                    check(pending == null)
                    events += "stage"
                    pending = target
                }

                override fun install(upgrade: ConfigurationUpgrade) {
                    append(upgrade.target)
                    upgrades += upgrade
                }
            }
        try {
            val result = block(tx)
            provider.capture() shouldBe before
            pending?.let { commit(it) }
            return result
        } finally {
            locked = false
        }
    }

    private fun commit(target: ConfigurationRevision) {
        check(!failCommit) { CANARY }
        events += "commit"
        writes += target
        history[target.id] = target
        install(target)
    }

    fun install(target: ConfigurationRevision) {
        state =
            ConfigurationState(
                firstRun = false,
                generation = target.id.generation,
                headRevision = target.id.revision,
                initializedAt = NOW,
                hasHistory = true,
                head = target,
            )
    }
}

internal fun ConfigurationRevision.revise(
    id: ConfigurationHead = this.id,
    catalog: SettingsCatalog = this.catalog,
    values: Map<String, JsonNode?> = this.values,
    origins: Map<String, ConfigurationOrigin> = this.origins,
    floor: Int = minimumReaderVersion,
): ConfigurationRevision = ConfigurationRevision(id, NOW, catalog, values, origins, floor)

internal fun ConfigurationOutcome.reason(): ConfigurationReason = (this as ConfigurationOutcome.Refused).reason
