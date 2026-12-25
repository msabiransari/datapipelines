package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationSnapshot
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.LockedConfiguration
import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingDefinition
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.config.ConfigurationBootstrap
import co.datapipelines.config.TransactionConfiguration
import co.datapipelines.web.configuration.ConfigurationStartupFactory
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Supplier
import javax.sql.DataSource

/** One build's settings catalog. It is loaded when the build starts, as the packaged one is. */
internal class ShippedSettings(
    private val entries: List<String>,
    private val adapters: ShippedAdapters = ShippedAdapters.EDITABLE,
) {
    val text: String get() = "settings:\n" + entries.joinToString("\n\n") + "\n"

    fun first(count: Int): ShippedSettings = ShippedSettings(entries.take(count), adapters)

    fun plus(vararg more: String): ShippedSettings = ShippedSettings(entries + more, adapters)

    /** The build with [old] replaced in entry [index], where it occurs exactly once. */
    fun edit(
        index: Int,
        old: String,
        new: String,
    ): ShippedSettings =
        ShippedSettings(entries.mapIndexed { at, entry -> if (at == index) entry.replacingOnce(old, new) else entry }, adapters)

    fun external(): ShippedSettings = ShippedSettings(entries, ShippedAdapters.EXTERNAL)

    /** The build whose adapter for [UPGRADE_TEST_KEY] accepts every value and fails to bind any. */
    fun failingBind(): ShippedSettings = ShippedSettings(entries, ShippedAdapters.FAILING_BIND)

    fun entry(index: Int): String = entries[index]

    fun register(context: GenericApplicationContext) {
        val registry =
            when (adapters) {
                ShippedAdapters.EDITABLE -> bootstrapTestRegistry(ConfigurationTestSetting.UPGRADE)
                ShippedAdapters.EXTERNAL -> SettingsAdapterRegistry(emptyList())
                ShippedAdapters.FAILING_BIND -> SettingsAdapterRegistry(listOf(FailingBind))
            }
        context.registerBean("shippedAdapters", SettingsAdapterRegistry::class.java, Supplier { registry }, { it.isPrimary = true })
        context.registerBean(
            "shippedCatalog",
            SettingsCatalog::class.java,
            Supplier { SettingsCatalogLoader(registry).load(text.encodeToByteArray()) },
            { it.isPrimary = true },
        )
    }

    companion object {
        /** Four releases of [UPGRADE_TEST_KEY]. */
        val window = resource("window-history.yml")
        val valueFirst = resource("value-first-history.yml")

        /** [UPGRADE_TEST_KEY] outside the database, then brought under it with the seed 14. */
        val promoted = resource("promoted-window.yml")

        /** The entries the first release writer stored: the window, then a note that omits its dependencies. */
        val firstWriter = resource("first-writer-catalog.yml")

        /** The first [steps] releases of [window]. */
        fun history(steps: Int): ShippedSettings = window.first(steps)

        fun definitionOnly(version: Int): String = window.entry(1).replacingOnce("version: 2\n", "version: $version\n")

        /** A definition whose lower bound refuses a retained 7. */
        fun narrowed(version: Int): String =
            definitionOnly(version).replacingOnce("{min: 1,", "{min: 8,").replacingOnce("example: 7", "example: 12")

        /** [UPGRADE_NOTE_KEY], which the database owns, no page edits and a deployment may leave absent. */
        fun note(): String = firstWriter.entry(1)

        /** [note] as a key that a release brings under the database with the seed `hello`. */
        fun seededNote(): String = note().replacingOnce("    policy: BOTH\n", "    policy: BOTH\n    value: hello\n")

        fun text(name: String): String =
            requireNotNull(ShippedSettings::class.java.getResourceAsStream("/upgrade/$name")).use { it.readBytes().decodeToString() }

        private fun resource(name: String): ShippedSettings =
            ShippedSettings(text(name).substringAfter("settings:\n").trimEnd().split("\n\n"))
    }
}

internal fun String.replacingOnce(
    old: String,
    new: String,
): String {
    check(split(old).size == 2) { "`$old` does not occur exactly once" }
    return replace(old, new)
}

/** Which adapters a build registers for its catalog. */
internal enum class ShippedAdapters {
    /** The adapter of [UPGRADE_TEST_KEY], which the configuration page edits. */
    EDITABLE,

    /** None: the build leaves [UPGRADE_TEST_KEY] to the deployment. */
    EXTERNAL,

    /** An adapter of [UPGRADE_TEST_KEY] that accepts every value and throws when it binds one. */
    FAILING_BIND,
}

/** Accepts every value of [UPGRADE_TEST_KEY] and fails to bind it, with a message that no stream may show. */
private object FailingBind : SettingAdapter<Any> {
    override val settingId: String = UPGRADE_TEST_KEY

    override fun validate(candidate: JsonNode): List<String> = emptyList()

    override fun snapshot(candidate: JsonNode): Any = throw IllegalStateException(BIND_CANARY)

    override fun activate(snapshot: Any) = Unit

    override fun readBack(): Any? = null
}

/** Committed changes as other instances would hear of them. */
internal class RecordedSignals : ConfigurationChangeNotifier {
    val heads = CopyOnWriteArrayList<ConfigurationHead>()

    override fun committed(
        generation: java.util.UUID,
        revision: Long,
    ) {
        heads += ConfigurationHead(generation, revision)
    }
}

/** Runs at one edge of the startup transaction: [beforeCommit] inside it, [afterCommit] once it has committed. */
internal class StoreFault(
    val beforeCommit: () -> Unit = {},
    val afterCommit: () -> Unit = {},
)

/** An installation whose starts use the production startup wiring over the runtime login, without the rest of the application. */
internal class UpgradeInstallation(
    val database: ConfigurationBootDatabase,
) {
    val signals = RecordedSignals()

    /** Starts [shipped] and gives [read] the running instance. */
    fun <T> start(
        shipped: ShippedSettings,
        input: ConfigurationBootInputs = ConfigurationBootInputs(),
        fault: StoreFault? = null,
        read: (StartedConfiguration) -> T,
    ): T = open(shipped, input, fault).use { read(StartedConfiguration(it)) }

    fun open(
        shipped: ShippedSettings,
        input: ConfigurationBootInputs = ConfigurationBootInputs(),
        fault: StoreFault? = null,
    ): AnnotationConfigApplicationContext {
        val context = AnnotationConfigApplicationContext()
        val sources = context.environment.propertySources
        sources.addFirst(MapPropertySource("upgrade-test-properties", input.properties))
        input.install(context)
        ConfigurationPropertySources.attach(context.environment)
        val runtime = DriverManagerDataSource(database.database.jdbcUrl, MetadataLogins.RUNTIME, database.database.password)
        context.registerBean("dataSource", DataSource::class.java, Supplier { runtime })
        shipped.register(context)
        context.registerBean("signals", ConfigurationChangeNotifier::class.java, Supplier { signals }, { it.isPrimary = true })
        fault?.let { installFault(context, it) }
        context.register(ConfigurationStartupFactory::class.java, ConfigurationBootstrap::class.java, TransactionConfiguration::class.java)
        context.registerBean(
            ConfigurationFirstRead::class.java,
            Supplier {
                val snapshot = requireNotNull(context.getBean(ConfigurationSnapshotProvider::class.java).capture())
                ConfigurationFirstRead(snapshot.target.id, snapshot.bound(UPGRADE_TEST_KEY))
            },
        )
        try {
            context.refresh()
        } catch (refused: RuntimeException) {
            context.close()
            throw refused
        }
        return context
    }

    private fun installFault(
        context: GenericApplicationContext,
        fault: StoreFault,
    ) {
        context.registerBean(
            "faultyStore",
            ConfigurationStore::class.java,
            Supplier {
                val real = context.getBean("metadataConfigurationStore", ConfigurationStore::class.java)
                object : ConfigurationStore {
                    override fun <T> withLockedState(block: (LockedConfiguration) -> T): T =
                        real.withLockedState { locked -> block(locked).also { fault.beforeCommit() } }.also { fault.afterCommit() }
                }
            },
            { it.isPrimary = true },
        )
    }

    fun counts(): ConfigurationCounts =
        ConfigurationCounts(
            count("system_config_settings"),
            count("system_config_revisions"),
            count("system_config_audit"),
            signals.heads.size,
        )

    private fun count(table: String): Int =
        requireNotNull(database.migrator.queryForObject("SELECT count(*) FROM public.$table", Int::class.java))

    /** Every stored configuration row, the singleton with them. */
    fun stored(): List<String> =
        database.configurationDocuments() +
            database.migrator
                .queryForList("SELECT row_to_json(s)::text FROM public.system_config_state s", String::class.java)
                .map { checkNotNull(it) }

    /** The parsed [column] of the one [table] row that satisfies [where]. */
    fun json(
        table: String,
        column: String,
        where: String,
    ): JsonNode = JSON.readTree(database.migrator.queryForObject("SELECT $column FROM public.$table WHERE $where", String::class.java))

    fun copy(name: String): UpgradeInstallation = UpgradeInstallation(ConfigurationBootDatabase(clone(name, database.database)))

    /** Sets [key] to [value] in the saved values of the head revision alone, as a store edited by hand would hold it. */
    fun reviseHeadValue(
        key: String,
        value: Int,
    ) {
        val head = "public.system_config_state s WHERE r.generation = s.generation AND r.revision = s.head_revision"
        database.migrator.update(
            "UPDATE public.system_config_revisions r " +
                "SET values_json = jsonb_set(r.values_json, ARRAY[CAST(? AS text)], to_jsonb(CAST(? AS integer))) FROM $head",
            key,
            value,
        ) shouldBe 1
        database.migrator.queryForObject(
            "SELECT (r.values_json -> CAST(? AS text))::text FROM public.system_config_revisions r, $head",
            String::class.java,
            key,
        ) shouldBe value.toString()
    }

    companion object {
        val JSON = ObjectMapper()

        private val migrated: SharedE2e.SharedPostgresRef by lazy {
            ConfigurationBootDatabase("upgrade_migrated").also { it.migrateThrough("78") }.database
        }

        private val released: SharedE2e.SharedPostgresRef by lazy {
            ConfigurationBootDatabase("upgrade_pre_module").also { it.migrateThrough("77") }.database
        }

        /** A database of the last schema without a configuration table. */
        fun preModule(name: String): UpgradeInstallation = UpgradeInstallation(ConfigurationBootDatabase(clone(name, released)))

        /** A migrated database on which nothing has started. */
        fun create(name: String): UpgradeInstallation = UpgradeInstallation(ConfigurationBootDatabase(clone(name, migrated)))

        /** A database copy as a restore makes it: the same rows under another name. */
        private fun clone(
            name: String,
            source: SharedE2e.SharedPostgresRef,
        ): SharedE2e.SharedPostgresRef {
            val server = source.jdbcUrl.substringBeforeLast('/')
            val copy = "scratch_upgrade_$name"
            DriverManager.getConnection("$server/postgres", source.username, source.password).use { connection ->
                connection.createStatement().use {
                    it.execute("""DROP DATABASE IF EXISTS "$copy" WITH (FORCE)""")
                    it.execute(
                        """CREATE DATABASE "$copy" TEMPLATE "${source.jdbcUrl.substringAfterLast('/')}" OWNER "${source.username}"""",
                    )
                }
            }
            return source.copy(jdbcUrl = "$server/$copy")
        }
    }
}

internal data class ConfigurationCounts(
    val entries: Int,
    val revisions: Int,
    val audits: Int,
    val signals: Int,
) {
    fun plus(
        entries: Int = 0,
        revisions: Int = 0,
        audits: Int = 0,
        signals: Int = 0,
    ) = ConfigurationCounts(this.entries + entries, this.revisions + revisions, this.audits + audits, this.signals + signals)
}

/** What a running instance serves for [UPGRADE_TEST_KEY]. */
internal class StartedConfiguration(
    val context: AnnotationConfigApplicationContext,
) {
    val firstRead: ConfigurationFirstRead = context.getBean(ConfigurationFirstRead::class.java)
    val provider: ConfigurationSnapshotProvider = context.getBean(ConfigurationSnapshotProvider::class.java)
    val snapshot: ConfigurationSnapshot get() = requireNotNull(provider.capture())
    private val installed get() = requireNotNull(snapshot.target.catalog.find(UPGRADE_TEST_KEY))
    val version: Int get() = installed.latest.version
    val definition: SettingDefinition get() = installed.definition

    /** Version, target, all four properties of the baseline and the first read of the eager consumer. */
    fun shouldServe(
        version: Int,
        value: Int,
        baseline: List<Any?> = listOf(14, "packaged_default", null, false),
    ) {
        this.version shouldBe version
        snapshot.target.values
            .getValue(UPGRADE_TEST_KEY)
            ?.intValue() shouldBe value
        firstRead shouldBe ConfigurationFirstRead(snapshot.target.id, value)
        baseline() shouldBe baseline
    }

    fun baseline(): List<Any?> =
        with(snapshot.target.origins.getValue(UPGRADE_TEST_KEY)) { listOf(value?.intValue(), inputKind.wire, alias, initialAbsent) }
}
