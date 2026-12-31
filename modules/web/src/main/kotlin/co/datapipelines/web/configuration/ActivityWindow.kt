package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmissionDecision
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationUnavailableException
import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingType
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import com.fasterxml.jackson.databind.JsonNode

/**
 * The live consumer of `datapipelines.ui.actively-developed-days`: the days since a draft's last write within which every
 * lifecycle home counts its object as actively developed. The readback asks this same bean.
 */
interface ActivityWindow {
    /** The days for one new page. Call it once for each page. */
    fun activeDays(): Int

    /** What a page would be given now, or null while this consumer serves nothing. */
    fun inUse(): Int?
}

/** The window of a build whose deployment owns the setting. It was read and checked before this process served. */
class DeployedActivityWindow(
    private val days: Int,
) : ActivityWindow {
    override fun activeDays(): Int = days

    override fun inUse(): Int = days
}

/** The window of a build whose database owns the setting. It never reads the deployment. */
class ManagedActivityWindow(
    private val configuration: ConfigurationAdmissionDecision,
    private val published: ConfigurationSnapshotProvider,
) : ActivityWindow {
    override fun activeDays(): Int =
        configuration.capture().bound(ActivitySetting.KEY) as? Int
            ?: throw ConfigurationUnavailableException(ConfigurationReason.BIND_FAILED)

    override fun inUse(): Int? = published.capture()?.bound(ActivitySetting.KEY) as? Int
}

/** The names both owners of the setting share. */
object ActivitySetting {
    const val KEY = "datapipelines.ui.actively-developed-days"
    const val DEFAULT_DAYS = 14
}

/**
 * Whether this build registers a consumer for the setting, and so takes it from the database. The early validation and the
 * wiring ask this same bean, which needs no database, no provider and no deployment value.
 */
class ActivityOwnership internal constructor(
    adapters: SettingsAdapterRegistry,
) {
    val managed: Boolean = adapters.find(ActivitySetting.KEY) != null
}

/**
 * Connects [ActivityWindow] to the managed setting. The window reads the published target itself, so the publication is the
 * switch and there is nothing left to give it. Resolve the window lazily after the first publication.
 */
class ActivityWindowAdapter(
    private val window: () -> ActivityWindow?,
) : SettingAdapter<Int> {
    override val settingId: String = ActivitySetting.KEY

    /** The catalog already limits the value to whole days of at least one. */
    override fun validate(candidate: JsonNode): List<String> = emptyList()

    override fun snapshot(candidate: JsonNode): Int =
        IsolatedConfigurationBinder.bind(settingId, SettingType.INTEGER, candidate, Int::class.javaObjectType)

    override fun activate(snapshot: Int) = Unit

    override fun readBack(): Int? = window()?.inUse()
}
