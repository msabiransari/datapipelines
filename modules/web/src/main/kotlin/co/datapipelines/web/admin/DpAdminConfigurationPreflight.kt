package co.datapipelines.web.admin

import co.datapipelines.application.configuration.ReleasePreview
import co.datapipelines.application.configuration.ReleaseReport
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.ConfigurationPreflight
import co.datapipelines.web.configuration.DeploymentConfigurationInputs
import org.springframework.beans.factory.getBean
import org.springframework.context.ConfigurableApplicationContext
import javax.sql.DataSource

/** `dp-admin config-preflight` (#1361): what starting this build would do to the installation's settings. It changes nothing. */
internal object DpAdminConfigurationPreflight {
    /** The parts are made here, not as beans, so no other command reads a configuration table or a managed setting. */
    fun run(ctx: ConfigurableApplicationContext): ReleaseReport {
        val catalog = ctx.getBean<SettingsCatalog>()
        val inputs = DeploymentConfigurationInputs(ctx.environment, catalog)
        val preview =
            ReleasePreview(catalog, ctx.getBean<SettingsAdapterRegistry>(), ctx.environment.activeProfiles.toList(), inputs::read)
        return ConfigurationPreflight(ctx.getBean<DataSource>(), preview).report()
    }
}
