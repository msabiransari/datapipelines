package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

internal fun observed(context: ConfigurableApplicationContext): ConfigurationFirstRead = context.getBean(ConfigurationFirstRead::class.java)

internal class ConfigurationBootDatabase(
    val database: SharedE2e.SharedPostgresRef,
) {
    constructor(name: String) : this(SharedE2e.scratchDatabase(name))

    private val administrator = JdbcTemplate(DriverManagerDataSource(database.jdbcUrl, database.username, database.password))
    val migrator = JdbcTemplate(DriverManagerDataSource(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password))

    init {
        MetadataLogins.provision(database.jdbcUrl, database.username, database.password)
    }

    fun boot(
        input: ConfigurationBootInputs = ConfigurationBootInputs(),
        overrides: Map<String, String> = emptyMap(),
        nextVersion: Boolean = false,
        managedFixture: Boolean = true,
        setting: ConfigurationTestSetting = ConfigurationTestSetting.WINDOW,
    ): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .registerShutdownHook(false)
            .initializers(
                ApplicationContextInitializer<GenericApplicationContext> { context ->
                    input.install(context)
                    if (managedFixture) installBootstrapFixture(context, nextVersion, setting)
                },
            ).run(*(bootProperties() + input.properties + overrides).map { (key, value) -> "--$key=$value" }.toTypedArray())

    fun bootProperties(): Map<String, String> =
        mapOf(
            "server.port" to "0",
            "server.address" to "127.0.0.1",
            "management.server.port" to "0",
            "spring.datasource.url" to database.jdbcUrl,
            "spring.datasource.username" to MetadataLogins.RUNTIME,
            "spring.datasource.password" to database.password,
            "spring.flyway.user" to MetadataLogins.MIGRATOR,
            "spring.flyway.password" to database.password,
            "datapipelines.metadata.migrator.username" to MetadataLogins.MIGRATOR,
            "datapipelines.metadata.migrator.password" to database.password,
            "datapipelines.metadata.runtime.username" to MetadataLogins.RUNTIME,
            "datapipelines.metadata.runtime.password" to database.password,
            "datapipelines.redis.host" to SharedE2e.redisHost,
            "datapipelines.redis.port" to SharedE2e.redisPort.toString(),
            "datapipelines.redis.password" to "",
            "datapipelines.jwt.secret" to SharedApp.jwtSecret,
            "datapipelines.db.encryption-key" to SharedApp.encryptionKey,
            "datapipelines.auth.local.enabled" to "true",
            "datapipelines.auth.base-url" to "http://localhost:8080",
            "datapipelines.scheduler.enabled" to "false",
            "datapipelines.business.enabled" to "false",
        )

    fun migrateThrough(version: String) {
        // As in MetadataTargetUpgradeE2eTest, use the app's runtime Flyway without adding a project dependency.
        val configuration = Class.forName("org.flywaydb.core.Flyway").getMethod("configure").invoke(null)
        val type = configuration.javaClass
        type.getMethod("dataSource", javax.sql.DataSource::class.java).invoke(configuration, migrator.dataSource)
        type.getMethod("locations", Array<String>::class.java).invoke(configuration, arrayOf("classpath:db/migration"))
        type.getMethod("placeholders", Map::class.java).invoke(configuration, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        type.getMethod("target", String::class.java).invoke(configuration, version)
        val flyway = type.getMethod("load").invoke(configuration)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }

    fun head(): ConfigurationHead? =
        migrator
            .query(
                "SELECT generation, head_revision FROM public.system_config_state WHERE NOT first_run",
            ) { row, _ -> ConfigurationHead(row.getObject("generation", UUID::class.java), row.getLong("head_revision")) }
            .singleOrNull()

    fun imports(): Int =
        requireNotNull(migrator.queryForObject("SELECT count(*) FROM public.system_config_audit WHERE action = 'import'", Int::class.java))

    fun revisions(): Int = requireNotNull(migrator.queryForObject("SELECT count(*) FROM public.system_config_revisions", Int::class.java))

    fun configurationDocuments(): List<String> =
        migrator
            .queryForList(
                "SELECT row_to_json(r)::text FROM public.system_config_revisions r ORDER BY generation, revision",
                String::class.java,
            ).map { checkNotNull(it) } +
            migrator
                .queryForList(
                    "SELECT row_to_json(a)::text FROM public.system_config_audit a ORDER BY event_id",
                    String::class.java,
                ).map { checkNotNull(it) } +
            migrator
                .queryForList(
                    "SELECT row_to_json(s)::text FROM public.system_config_settings s ORDER BY key, version",
                    String::class.java,
                ).map { checkNotNull(it) }

    /** Every row the running servers reported, oldest first. */
    fun reports(): List<String> =
        migrator
            .queryForList(
                "SELECT row_to_json(i)::text FROM public.system_config_instances i ORDER BY observed_at",
                String::class.java,
            ).map { checkNotNull(it) }

    /** What the last start said about its own deployment input of [key]. */
    fun lastStartupInput(key: String = CONFIGURATION_TEST_KEY): JsonNode =
        ObjectMapper().readTree(reports().last())["observations_json"][key]["startup_input"]

    fun awaitLockOrSecondSupplier(loser: ConfigurationBootInputs): Boolean {
        val deadline =
            System.nanoTime() +
                java.time.Duration
                    .ofSeconds(60)
                    .toNanos()
        while (System.nanoTime() < deadline && loser.supplies.get() == 0) {
            val waiters =
                administrator.queryForObject(
                    """
                    SELECT count(*) FROM pg_catalog.pg_stat_activity
                    WHERE datname = current_database() AND usename = ?
                      AND wait_event_type = 'Lock' AND query LIKE '%system_config_state%'
                    """.trimIndent(),
                    Int::class.java,
                    MetadataLogins.RUNTIME,
                )
            if (waiters == 1) return true
            Thread.sleep(50)
        }
        return false
    }

    /** Saves one target the way an operator's save leaves it: a revision over the head, every baseline kept. */
    fun saveWindow(
        window: Int,
        key: String = CONFIGURATION_TEST_KEY,
    ): ConfigurationHead {
        val base = requireNotNull(head())
        migrator.update(
            """
            WITH saved AS (
                INSERT INTO public.system_config_revisions (
                    generation, revision, versions_json, minimum_reader_version, values_json, origins_json,
                    parent_generation, parent_revision, actor, action
                )
                SELECT generation, revision + 1, versions_json, minimum_reader_version,
                       values_json || jsonb_build_object(CAST(? AS text), CAST(? AS integer)), origins_json,
                       generation, revision, 'fixture:operator', 'save'
                FROM public.system_config_revisions WHERE generation = ? AND revision = ?
                RETURNING generation, revision
            ), audit AS (
                INSERT INTO public.system_config_audit
                    (actor, action, generation, revision, changes_json, outcome, correlation_id)
                SELECT 'fixture:operator', 'save', generation, revision,
                       jsonb_build_array(jsonb_build_object('key', CAST(? AS text), 'action', 'set',
                           'before', jsonb_build_object('version', 1, 'value', 14),
                           'after', jsonb_build_object('version', 1, 'value', CAST(? AS integer)))),
                       'success', gen_random_uuid()
                FROM saved RETURNING generation, revision
            )
            UPDATE public.system_config_state SET head_revision = audit.revision
            FROM audit WHERE system_config_state.generation = audit.generation
            """.trimIndent(),
            key,
            window,
            base.generation,
            base.revision,
            key,
            window,
        )
        return ConfigurationHead(base.generation, base.revision + 1)
    }
}

internal fun assertConfigurationImport(
    context: ConfigurableApplicationContext,
    expected: Any,
    kind: ConfigurationInputKind,
    alias: String? = null,
    setting: ConfigurationTestSetting = ConfigurationTestSetting.WINDOW,
) {
    val firstRead = observed(context)
    firstRead.value shouldBe expected
    val published = requireNotNull(context.getBean(ConfigurationSnapshotProvider::class.java).capture()).target
    val saved =
        context.getBean(ConfigurationStore::class.java).withLockedState {
            requireNotNull(it.readRevision(published.id))
        }
    val node = ObjectMapper().valueToTree<JsonNode>(expected)
    saved.values shouldBe published.values
    published.values shouldBe mapOf(setting.key to node)
    saved.origins.keys shouldBe published.origins.keys
    val publishedOrigin = published.origins.getValue(setting.key)
    val origin = saved.origins.getValue(setting.key)
    publishedOrigin.value shouldBe node
    publishedOrigin.inputKind shouldBe kind
    publishedOrigin.alias shouldBe alias
    origin.value shouldBe publishedOrigin.value
    origin.inputKind shouldBe publishedOrigin.inputKind
    origin.alias shouldBe publishedOrigin.alias
}

internal fun refusal(start: () -> ConfigurableApplicationContext): String {
    val failure = shouldThrow<RuntimeException> { start().close() }
    return generateSequence<Throwable>(failure) { it.cause }.joinToString("\n") { it.message.orEmpty() }
}
