package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.MetadataConfigurationCommandStore
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID

/**
 * Kept apart from [CommandFixture]. The lane check's inventory follows a helper by its bare name, so a helper below that led to
 * the database would mark every test of the module that uses the same name.
 */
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

internal fun reset(key: String = DAYS): ByteArray = proposal(mapOf("key" to key, "action" to "reset"))

internal fun restore(revision: Long): ByteArray = proposal(mapOf("key" to DAYS, "action" to "restore", "from_revision" to revision))

internal fun proposal(vararg changes: Map<String, Any?>): ByteArray = CommandDocuments.JSON.writeValueAsBytes(mapOf("changes" to changes))

internal fun ConfigurationHead.tag(): List<String> = listOf(ConfigurationTag.format(this))

internal fun golden(name: String): JsonNode =
    checkNotNull(CommandDocuments::class.java.getResourceAsStream("/configuration/commands/$name.json")).use(CommandDocuments.JSON::readTree)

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

/** One installation in the module's database, and the builds that work on it. Creating it clears the configuration tables. */
internal class CommandFixture {
    private val owner = SharedPostgres.ownerJdbc
    var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    var generation: UUID = FIRST

    init {
        val tables = listOf("state", "revisions", "settings", "commands", "audit").joinToString { "public.system_config_$it" }
        owner.execute("TRUNCATE $tables CASCADE")
        owner.execute("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)")
    }

    fun build(
        text: String = releases(1),
        rules: List<ConfigurationRule> = emptyList(),
        readerVersion: Int = ConfigurationEngine.READER_CONTRACT_VERSION,
        transactions: (PlatformTransactionManager) -> PlatformTransactionManager = { it },
    ): Build = Build(text, rules, readerVersion, transactions)

    /** One process with its own catalog, provider and signals. */
    inner class Build(
        text: String,
        rules: List<ConfigurationRule>,
        readerVersion: Int,
        transactions: (PlatformTransactionManager) -> PlatformTransactionManager,
    ) {
        private val dataSource = SharedPostgres.dataSource()
        private val manager = DataSourceTransactionManager(dataSource)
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
                store = MetadataConfigurationStore(dataSource, manager),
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
        val store: ConfigurationCommandStore = MetadataConfigurationCommandStore(dataSource, transactions(manager))
        val server = service(InteractiveConfigurationAccess { live(it) })
        val host = service(HostConfigurationAccess)

        fun service(access: ConfigurationAccess?): ConfigurationCommands =
            ConfigurationCommands(engine, store, access) { storageFailures += it }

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

    fun head(): ConfigurationHead =
        owner
            .query("SELECT generation, head_revision FROM public.system_config_state") { row, _ ->
                ConfigurationHead(row.getObject(1, UUID::class.java), row.getLong(2))
            }.single()

    /** Every configuration row but the failure events. */
    fun durable(): List<String> =
        listOf("state", "settings", "revisions", "commands")
            .flatMap { table ->
                owner.queryForList("SELECT row_to_json(t)::text FROM public.system_config_$table t ORDER BY 1", String::class.java)
            } +
            owner.queryForList(
                "SELECT row_to_json(t)::text FROM public.system_config_audit t WHERE outcome = 'success' ORDER BY 1",
                String::class.java,
            )

    /** Action, actor, reason, target revision and changes of each failure event, oldest first. */
    fun failures(): List<List<String?>> =
        owner.query(
            """
            SELECT action, actor, reason_code, revision::text, changes_json::text, correlation_id::text
            FROM public.system_config_audit WHERE outcome = 'failure' ORDER BY recorded_at, event_id
            """.trimIndent(),
        ) { row, _ -> (1..FAILURE_FIELDS).map(row::getString) }

    fun counts(): List<Int> =
        listOf("revisions", "commands", "audit WHERE outcome = 'success'").map {
            checkNotNull(owner.queryForObject("SELECT count(*) FROM public.system_config_$it", Int::class.java))
        }

    /** Runs [block] and requires that it leaves every durable row as it was. */
    fun <T> unchanged(block: () -> T): T {
        val before = durable()
        return block().also { withClue("a refused command changed the store") { durable() shouldBe before } }
    }

    fun revise(
        column: String,
        expression: String,
        revision: Long = head().revision,
    ) {
        owner.update("UPDATE public.system_config_revisions SET $column = $expression WHERE revision = ?", revision) shouldBe 1
    }

    /** Makes every insert of an [outcome] event fail while [block] runs, [deferred] until the commit. */
    fun <T> failingAudit(
        outcome: String,
        deferred: Boolean = false,
        block: () -> T,
    ): T {
        val function = "public.fail_configuration_audit()"
        owner.execute(
            "CREATE FUNCTION $function RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '$CANARY'; END $$",
        )
        val timing = if (deferred) "CONSTRAINT TRIGGER" else "TRIGGER"
        val constraint = if (deferred) "DEFERRABLE INITIALLY DEFERRED" else ""
        owner.execute(
            "CREATE $timing fail_configuration_audit AFTER INSERT ON public.system_config_audit $constraint " +
                "FOR EACH ROW WHEN (NEW.outcome = '$outcome') EXECUTE FUNCTION $function",
        )
        return try {
            block()
        } finally {
            owner.execute("DROP FUNCTION $function CASCADE")
        }
    }

    companion object {
        private const val FAILURE_FIELDS = 6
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
