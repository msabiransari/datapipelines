package co.datapipelines.integration

import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingType
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.web.configuration.ActivityWindow
import co.datapipelines.web.configuration.ActivityWindowAdapter
import co.datapipelines.web.configuration.IsolatedConfigurationBinder
import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The builds a fleet runs. A child without one of them runs the shipped catalog, whose activity setting stays with the deployment. */
internal enum class FleetCatalog(
    val option: String,
) {
    /** The database owns the activity setting and an administrator may edit it. */
    EDITABLE("editable"),

    /** The next release of the same build: it suspends editing and keeps the consumer. */
    SUSPENDED("suspended"),

    /** A later release beside [EDITABLE] that adds one key, which a reader of [EDITABLE] does not know. */
    ADDITIVE("additive"),
    ;

    fun registry(window: () -> ActivityWindow?): SettingsAdapterRegistry {
        val activity = ActivityWindowAdapter(window)
        return SettingsAdapterRegistry(if (this == ADDITIVE) listOf(activity, AddedSetting()) else listOf(activity))
    }

    fun load(adapters: SettingsAdapterRegistry): SettingsCatalog {
        val source = requireNotNull(FleetCatalog::class.java.getResourceAsStream(RESOURCE)).use { it.readBytes().decodeToString() }
        // The entry keeps its shape and gets the alias that the packaged application binds.
        val releases = source.substringAfter("settings:\n").trimEnd().replace("FIXTURE_ACTIVITY_DAYS", CONFIGURATION_ACTIVITY_ALIAS)
        val entries = releases.split("\n\n")
        val shipped = if (this == SUSPENDED) entries else entries.dropLast(1)
        val added = if (this == ADDITIVE) listOf(added(shipped.last())) else emptyList()
        return SettingsCatalogLoader(adapters).load("settings:\n${(shipped + added).joinToString("\n\n")}\n".encodeToByteArray())
    }

    private fun added(activity: String): String =
        activity
            .replacingOnce("datapipelines.ui.actively-developed-days", ADDED_KEY)
            .replacingOnce("    policy: BOTH\n", "    policy: BOTH\n    value: 5\n")
            .replacingOnce(CONFIGURATION_ACTIVITY_ALIAS, "DP_FLEET_ADDED_DAYS")

    private class AddedSetting : SettingAdapter<Int> {
        private val served = AtomicReference<Int>()
        override val settingId = ADDED_KEY

        override fun validate(candidate: JsonNode): List<String> = emptyList()

        override fun snapshot(candidate: JsonNode): Int =
            IsolatedConfigurationBinder.bind(settingId, SettingType.INTEGER, candidate, Int::class.javaObjectType)

        override fun activate(snapshot: Int) = served.set(snapshot)

        override fun readBack(): Int? = served.get()
    }

    companion object {
        const val ADDED_KEY = "datapipelines.fixture.added-days"
        const val RESOURCE = "/suspended-activity.yml"
    }
}

/** A point in a child that a test can hold once, or make fail until it says otherwise. */
internal class FleetGate(
    val name: String,
) {
    private val armed = AtomicReference<CountDownLatch>()
    private val held = AtomicReference<CountDownLatch>()

    @Volatile
    private var failing = false

    /** True while someone waits here. */
    val holding: Boolean get() = held.get() != null

    /** Holds the next one that comes by, and only that one. */
    fun hold() = armed.set(CountDownLatch(1))

    fun release() {
        armed.set(null)
        held.getAndSet(null)?.countDown()
    }

    fun fail(fails: Boolean) {
        failing = fails
    }

    fun pass() {
        armed.getAndSet(null)?.let {
            held.set(it)
            check(it.await(HOLD_SECONDS, TimeUnit.SECONDS)) { "fleet_gate_left_closed" }
        }
        check(!failing) { "fleet_gate_failed" }
    }

    private companion object {
        const val HOLD_SECONDS = 120L
    }
}
