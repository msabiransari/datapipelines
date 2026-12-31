package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.application.configuration.ConfigurationUnavailableException
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import com.fasterxml.jackson.databind.node.IntNode
import com.fasterxml.jackson.databind.node.TextNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory

class ActivityWindowTest {
    private val served = ServedSettings(observations = AcceptingObservations()).initialized().apply { coordinator.reconcile() }
    private val window = ManagedActivityWindow(served.coordinator, served.provider)
    private val adapter = ActivityWindowAdapter { served.window }

    @Test
    fun `a page and the readback get the published target, and follow the next one together`() {
        listOf(window.activeDays(), window.inUse(), adapter.readBack()) shouldBe listOf(DEFAULT, DEFAULT, DEFAULT)

        served.saveElsewhere(CHANGED)
        listOf(window.activeDays(), adapter.readBack()) shouldBe listOf(DEFAULT, DEFAULT)
        served.coordinator.reconcile()

        listOf(window.activeDays(), window.inUse(), adapter.readBack()) shouldBe listOf(CHANGED, CHANGED, CHANGED)
        served.coordinator.admission shouldBe ConfigurationAdmission.Normal
    }

    @Test
    fun `while the settings are degraded a page is refused and the readback still names the value in use`() {
        served.store.outage = true
        served.coordinator.reconcile()

        shouldThrow<ConfigurationUnavailableException> { window.activeDays() }.reason shouldBe ConfigurationReason.STORE_UNAVAILABLE
        adapter.readBack() shouldBe DEFAULT
    }

    @Test
    fun `a server that does not serve the setting has no reading`() {
        served.window = null

        adapter.readBack() shouldBe null
    }

    @Test
    fun `the window of the deployment gives its own value for both`() {
        val deployed = DeployedActivityWindow(CHANGED)

        listOf(deployed.activeDays(), deployed.inUse()) shouldBe listOf(CHANGED, CHANGED)
    }

    @Test
    fun `the adapter binds a whole number and refuses text`() {
        adapter.snapshot(IntNode(CHANGED)) shouldBe CHANGED
        shouldThrow<IllegalArgumentException> { adapter.snapshot(TextNode("7")) }
    }

    @Test
    fun `the setting is managed exactly when this build has a consumer for it`() {
        ActivityOwnership(served.adapters).managed shouldBe true
        ActivityOwnership(SettingsAdapterRegistry.PRODUCTION).managed shouldBe false
        val beans = DefaultListableBeanFactory()
        beans.registerSingleton("activityWindow", window)
        val shipped = ConfigurationCatalogConfiguration().configurationSettingsAdapters(beans.getBeanProvider(ActivityWindow::class.java))
        ActivityOwnership(shipped).managed shouldBe true
        shipped.find(ActivitySetting.KEY)?.readBack() shouldBe DEFAULT
    }

    private companion object {
        const val DEFAULT = 14
        const val CHANGED = 7
    }
}
