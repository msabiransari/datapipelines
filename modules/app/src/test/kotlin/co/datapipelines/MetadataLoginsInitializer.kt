package co.datapipelines

import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.Ordered
import org.springframework.core.env.MapPropertySource

/**
 * Boots every context in this module's tests the way an installation boots (#1236): the application signs in as the
 * runtime login, and Flyway as the migration login that owns the schema.
 *
 * A suite names its database as it always did — the container's URL and ADMINISTRATOR — and this provisions the two
 * logins on it and puts them in the administrator's place. It is registered in `META-INF/spring.factories` and runs
 * last, so it sees every property a suite set, however the suite set it. One place, so a new suite cannot boot the
 * application with more privilege than production gives it by forgetting a line.
 *
 * A suite that states `spring.flyway.user` itself has its own logins in mind, and is left alone; so is one that sets
 * [OFF], whose subject is the migration login being missing.
 */
internal class MetadataLoginsInitializer :
    ApplicationContextInitializer<ConfigurableApplicationContext>,
    Ordered {
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

    override fun initialize(context: ConfigurableApplicationContext) {
        val environment = context.environment

        // A suite about a missing setting leaves a placeholder unresolved; that failure is the suite's to assert.
        fun setting(name: String) = runCatching { environment.getProperty(name) }.getOrNull()?.ifBlank { null }
        if (setting("spring.flyway.user") != null || setting(OFF) != null) return
        val url = setting("spring.datasource.url") ?: return
        val administrator = setting("spring.datasource.username") ?: return
        val password = setting("spring.datasource.password") ?: return
        // Two contexts of one suite may start at once, and two provisioning runs would race on one catalog row.
        synchronized(MetadataLogins) { MetadataLogins.provision(url, administrator, password) }
        environment.propertySources.addFirst(
            MapPropertySource(
                "metadata-logins",
                mapOf(
                    "spring.datasource.username" to MetadataLogins.RUNTIME,
                    "spring.flyway.user" to MetadataLogins.MIGRATOR,
                    "spring.flyway.password" to password,
                ),
            ),
        )
    }

    companion object {
        /** Set to anything, it leaves a context's logins exactly as its suite stated them. */
        const val OFF = "test.metadata-logins.off"
    }
}
