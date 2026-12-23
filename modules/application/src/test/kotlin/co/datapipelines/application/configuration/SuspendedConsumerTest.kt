package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogFixture.WindowAdapter
import co.datapipelines.application.configuration.CatalogFixture.once
import co.datapipelines.application.configuration.CatalogProblem.Code
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/** A setting keeps the consumer registered for its exact ID when a release suspends its editing. */
class SuspendedConsumerTest {
    private val adapter = WindowAdapter(ACTIVITY)

    @Test
    fun `a suspended setting loads with its consumer`() {
        val latest = checkNotNull(load(suspended).find(ACTIVITY)?.definition)
        latest.uiEditable shouldBe false
        latest.managed shouldBe true
        checkNotNull(latest.change.instructions) shouldContain "dp-admin config-reset"
    }

    @Test
    fun `a suspended setting loads without a consumer and an editable one does not`() {
        checkNotNull(SettingsCatalogLoader(SettingsAdapterRegistry.PRODUCTION).load(suspended.toByteArray()).find(ACTIVITY))
        refusal(editable, SettingsAdapterRegistry.PRODUCTION) shouldContainExactly listOf(Code.MISSING_ADAPTER to ACTIVITY)
    }

    @Test
    fun `a consumer of an unknown, an external or a secret setting is refused`() {
        val near = SettingsAdapterRegistry(listOf(adapter, WindowAdapter("$ACTIVITY-2")))
        refusal(suspended, near) shouldContainExactly listOf(Code.UNKNOWN_ADAPTER to "$ACTIVITY-2")
        val external = SettingsAdapterRegistry(listOf(adapter, WindowAdapter("spring.datasource.url")))
        refusal(suspended, external) shouldContainExactly listOf(Code.UNKNOWN_ADAPTER to "spring.datasource.url")
        val secret = SettingsAdapterRegistry(listOf(WindowAdapter(), WindowAdapter(CatalogFixture.SECRET)))
        refusal(CatalogFixture.text, secret) shouldContainExactly listOf(Code.UNKNOWN_ADAPTER to CatalogFixture.SECRET)
        shouldThrow<SettingsCatalogException> { SettingsAdapterRegistry(listOf(adapter, WindowAdapter(ACTIVITY))) }
            .problems
            .map { it.code } shouldContainExactly listOf(Code.DUPLICATE_ADAPTER)
    }

    @Test
    fun `the approved value goes on through the suspension and no edit reaches it`() {
        val registry = SettingsAdapterRegistry(listOf(adapter))
        val store = RecordingStore(ConfigurationSnapshotProvider(), mutableListOf())
        val before = server(store, registry, editable)
        before.engine
            .save(checkNotNull(store.state?.head).id, listOf(ConfigurationEdit.Set(ACTIVITY, num(7))))
            .shouldBeInstanceOf<ConfigurationOutcome.Saved>()

        val after = server(store, registry, suspended)

        after.coordinator.admission shouldBe ConfigurationAdmission.Normal
        adapter.readBack() shouldBe 7
        val installed = checkNotNull(store.state?.head)
        installed.id.revision shouldBe 3
        installed.values[ACTIVITY] shouldBe num(7)
        after.observations.rows.values
            .single()
            .readings
            .getValue(ACTIVITY)
            .let { it.result to it.actual } shouldBe (SettingReading.Result.READ to num(7))
        val refused = after.engine.save(installed.id, listOf(ConfigurationEdit.Set(ACTIVITY, num(9))))
        refused.reason() shouldBe ConfigurationReason.READ_ONLY
        store.state?.head shouldBe installed
    }

    @Test
    fun `a suspended value the consumer refuses stops the start`() {
        val registry = SettingsAdapterRegistry(listOf(adapter))
        val store = RecordingStore(ConfigurationSnapshotProvider(), mutableListOf())
        server(store, registry, suspended)
        val head = checkNotNull(store.state?.head)
        store.install(head.revise(values = head.values + (ACTIVITY to num(OUT_OF_RANGE))))
        shouldThrow<IllegalStateException> { server(store, registry, suspended) }
            .message shouldBe "invalid_value"
    }

    private class Server(
        val engine: ConfigurationEngine,
        val coordinator: ConfigurationCoordinator,
        val observations: RecordingObservations,
    )

    private fun server(
        store: RecordingStore,
        registry: SettingsAdapterRegistry,
        text: String,
    ): Server {
        val provider = ConfigurationSnapshotProvider()
        val engine =
            ConfigurationEngine(
                catalog = SettingsCatalogLoader(registry).load(text.toByteArray()),
                adapters = registry,
                store = store,
                provider = provider,
                firstRunInputs = { FirstRunInputs() },
                newGeneration = { GEN },
                now = { NOW },
                notifier = ConfigurationChangeNotifier.NONE,
                publishes = false,
            )
        val observations = RecordingObservations()
        val reporter = ConfigurationReporter(observations, registry, { emptyMap() }, { ServingFixture.boot(1) })
        val coordinator = ConfigurationCoordinator(engine, provider, registry, reporter = reporter)
        val started = coordinator.initialize()
        check(started is ConfigurationOutcome.Applied) { started.reason().wire }
        coordinator.reconcile()
        return Server(engine, coordinator, observations)
    }

    private fun load(text: String): SettingsCatalog =
        SettingsCatalogLoader(SettingsAdapterRegistry(listOf(adapter))).load(text.toByteArray())

    private fun refusal(
        text: String,
        adapters: SettingsAdapterRegistry,
    ): List<Pair<Code, String>> = CatalogFixture.refusal(text, adapters).map { it.code to it.where }

    private companion object {
        const val ACTIVITY = "datapipelines.ui.actively-developed-days"

        val suspended: String by lazy {
            checkNotNull(SuspendedConsumerTest::class.java.getResourceAsStream("/configuration/suspended-activity.yml"))
                .use { it.readBytes().decodeToString() }
        }

        /** The build before the suspension. */
        val editable: String by lazy {
            val second = suspended.indexOf("\n  - key: $ACTIVITY\n    version: 2")
            check(second > 0)
            suspended.substring(0, second).also { it.once("version: 1\n    policy: BOTH", "") }
        }
    }
}
