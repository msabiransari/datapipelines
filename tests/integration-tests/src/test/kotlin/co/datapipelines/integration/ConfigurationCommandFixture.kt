package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationAccess
import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationAdmissionDecision
import co.datapipelines.application.configuration.ConfigurationAnswer
import co.datapipelines.application.configuration.ConfigurationCaller
import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationCommands
import co.datapipelines.application.configuration.ConfigurationCoordinator
import co.datapipelines.application.configuration.ConfigurationEngine
import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationRefusal
import co.datapipelines.application.configuration.ConfigurationRequest
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.application.configuration.HostCommand
import co.datapipelines.application.configuration.InteractiveConfigurationAccess
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configurationstore.BoundedConfigurationStore
import co.datapipelines.integration.CommandActors.ADMIN
import co.datapipelines.integration.CommandActors.BACKUP
import co.datapipelines.integration.CommandActors.HOST
import co.datapipelines.integration.CommandActors.OPERATOR
import co.datapipelines.integration.CommandActors.REASON
import co.datapipelines.web.configuration.ConfigurationCommandFactory
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.beans.factory.getBean
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import java.io.InputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/** The callers and the texts of the commands the tests run. */
internal object CommandActors {
    const val OPERATOR = "Operator One"
    const val REASON = "Restore the approved window"
    const val BACKUP = "backup-2026-01-01"
    val ADMIN = ConfigurationCaller.Session(commandId("0a1"))
    val OTHER_ADMIN = ConfigurationCaller.Session(commandId("0a2"))
    val HOST = ConfigurationCaller.Host(OPERATOR)
}

internal fun commandId(suffix: String): UUID = UUID.fromString("00000000-0000-4000-8000-000000000$suffix")

/** Proposal documents. Each change is a whole JSON object. */
internal object Proposals {
    fun of(vararg change: String): String = """{"changes":[${change.joinToString(",")}]}"""

    fun set(
        value: Any,
        key: String = UPGRADE_TEST_KEY,
    ): String = of(change(value, key))

    fun change(
        value: Any,
        key: String = UPGRADE_TEST_KEY,
    ): String = """{"key":"$key","action":"set","value":$value}"""

    val RESET: String = of("""{"key":"$UPGRADE_TEST_KEY","action":"reset"}""")

    fun restore(revision: Long): String = of("""{"key":"$UPGRADE_TEST_KEY","action":"restore","from_revision":$revision}""")
}

/**
 * Kept apart from the installations. The lane check's inventory follows a helper by its bare name, so a helper below that led to
 * a database would mark every test of the module that uses the same name.
 */
internal object CommandDocuments {
    val JSON = ObjectMapper()
}

internal fun parsedJson(text: String): JsonNode = CommandDocuments.JSON.readTree(text)

internal fun ConfigurationAnswer.payload(): JsonNode {
    check(this is ConfigurationAnswer.Given) { "refused: ${refusal().reason}" }
    return parsedJson(CommandDocuments.JSON.writeValueAsString(payload))
}

internal fun ConfigurationAnswer.refusal(): ConfigurationRefusal {
    check(this is ConfigurationAnswer.Refused) { "expected a refusal" }
    return refusal
}

/** [expected] is `code/reason`, with `/key` after it when the refusal names a setting. */
internal infix fun ConfigurationAnswer.shouldRefuse(expected: String) =
    with(refusal()) { listOfNotNull(code.wire, reason.wire, key).joinToString("/") shouldBe expected }

/** The flags of `config-reset`, and with a [backup] those of `config-rotate-generation`. */
internal fun commandFlags(
    base: ConfigurationHead,
    operation: UUID,
    operator: String = OPERATOR,
    reason: String = REASON,
    backup: String? = null,
): Array<String> =
    arrayOf(
        "--operator",
        operator,
        "--reason",
        reason,
        "--expected-generation",
        base.generation.toString(),
        "--expected-revision",
        base.revision.toString(),
        "--operation-id",
        operation.toString(),
    ) + backup?.let { arrayOf("--backup-ref", it) }.orEmpty()

internal fun rotationArgs(
    base: ConfigurationHead,
    operation: UUID,
    operator: String = OPERATOR,
    reason: String = REASON,
    backup: String = BACKUP,
): Array<String> = arrayOf("config-rotate-generation") + commandFlags(base, operation, operator, reason, backup)

/** Exit 1 with nothing on stdout and [reason] on stderr. */
internal fun DpAdminCli.Result.shouldRefuse(reason: String): DpAdminCli.Result =
    also {
        withClue("stderr: $stderr") {
            (exitCode to stdout) shouldBe (1 to "")
            stderr shouldContain "reason=$reason "
        }
    }

/** Exit 0 with one JSON object on one line of stdout. */
internal fun DpAdminCli.Result.payload(): JsonNode {
    withClue("stderr: $stderr") { exitCode shouldBe 0 }
    stdout.lines().size shouldBe 2
    return parsedJson(stdout)
}

/**
 * One process of a build with the command service over the runtime login, each with connections of its own. As in a server, a
 * commit publishes nothing itself: the notice of it lets this process's coordinator read the head again, before the test's own
 * notifier hears of it. What a server may do while it is not admitted belongs to the fleet tests, so this one always is.
 */
internal class CommandBuild(
    database: ConfigurationBootDatabase,
    shipped: ShippedSettings,
    provider: ConfigurationSnapshotProvider,
    notifier: ConfigurationChangeNotifier,
    fault: StoreFault,
    newGeneration: () -> UUID,
) {
    var live: (UUID) -> Boolean = { true }
    val storageFailures = CopyOnWriteArrayList<RuntimeException>()
    private val factory: ConfigurationCommandFactory
    private val follower: (ConfigurationSnapshotProvider) -> ConfigurationCoordinator

    init {
        val dataSource = DriverManagerDataSource(database.database.jdbcUrl, MetadataLogins.RUNTIME, database.database.password)
        val transactions = FaultyTransactions(DataSourceTransactionManager(dataSource), fault)
        factory =
            GenericApplicationContext().use { context ->
                shipped.register(context)
                context.refresh()
                val catalog = context.getBean<SettingsCatalog>()
                val adapters = context.getBean<SettingsAdapterRegistry>()
                follower = {
                    val store = BoundedConfigurationStore(dataSource, DataSourceTransactionManager(dataSource))
                    following(store, it, catalog, adapters)
                }
                ConfigurationCommandFactory(dataSource, transactions, catalog, adapters, { storageFailures += it }, newGeneration)
            }
    }

    val host: ConfigurationCommands = factory.host()
    val server: ConfigurationCommands = service(InteractiveConfigurationAccess { live(it) }, provider, notifier)

    fun service(
        access: ConfigurationAccess?,
        provider: ConfigurationSnapshotProvider = ConfigurationSnapshotProvider(),
        notifier: ConfigurationChangeNotifier = ConfigurationChangeNotifier.NONE,
    ): ConfigurationCommands {
        val coordinator = follower(provider)
        val following =
            ConfigurationChangeNotifier { generation, revision ->
                coordinator.reconcile()
                notifier.committed(generation, revision)
            }
        return factory.server(access, provider, following, Admitted)
    }

    private fun following(
        store: BoundedConfigurationStore,
        provider: ConfigurationSnapshotProvider,
        catalog: SettingsCatalog,
        adapters: SettingsAdapterRegistry,
    ): ConfigurationCoordinator {
        val engine =
            ConfigurationEngine(
                catalog,
                adapters,
                store,
                provider,
                { error("A running process asked for deployment input") },
                UUID::randomUUID,
                Instant::now,
                ConfigurationChangeNotifier.NONE,
                publishes = false,
            )
        return ConfigurationCoordinator(engine, provider, adapters)
    }

    private object Admitted : ConfigurationAdmissionDecision {
        override val admission = ConfigurationAdmission.Normal

        override fun capture() = error("a command captures nothing")

        override fun reference() = error("a command shows nothing")
    }

    fun save(
        base: ConfigurationHead,
        proposal: String,
        operation: UUID = UUID.randomUUID(),
        caller: ConfigurationCaller = ADMIN,
    ): ConfigurationAnswer =
        server.save(request(caller), listOf(ConfigurationTag.format(base)), operation.toString(), proposal.toByteArray())

    fun preview(
        base: ConfigurationHead,
        proposal: String,
    ): ConfigurationAnswer = server.preview(request(), listOf(ConfigurationTag.format(base)), proposal.toByteArray())

    fun repair(
        base: ConfigurationHead,
        proposal: String,
        operation: UUID = UUID.randomUUID(),
    ): ConfigurationAnswer = host.reset(request(HOST), HostCommand(base, operation, REASON), proposal.toByteArray())

    fun values(): JsonNode = server.values(request()).payload()

    fun history(): JsonNode = server.history(request()).payload()

    fun detail(revision: Long): JsonNode = server.historyDetail(request(), revision).payload()

    companion object {
        fun request(caller: ConfigurationCaller = ADMIN) = ConfigurationRequest(caller, UUID.randomUUID())
    }
}

/** Runs the fault around the first commit only. */
private class FaultyTransactions(
    private val delegate: PlatformTransactionManager,
    private val fault: StoreFault,
) : PlatformTransactionManager by delegate {
    private val armed = AtomicBoolean(true)

    override fun commit(status: TransactionStatus) {
        if (!armed.getAndSet(false)) return delegate.commit(status)
        fault.beforeCommit()
        delegate.commit(status)
        fault.afterCommit()
    }
}

/** An installation, the processes that change it and an independent connection that counts what they left. */
internal class CommandInstallation(
    val installation: UpgradeInstallation,
) {
    val database: ConfigurationBootDatabase = installation.database
    val migrator = database.migrator

    fun head(): ConfigurationHead = requireNotNull(database.head()) { "the installation has no head" }

    fun build(
        shipped: ShippedSettings,
        provider: ConfigurationSnapshotProvider = ConfigurationSnapshotProvider(),
        notifier: ConfigurationChangeNotifier = ConfigurationChangeNotifier.NONE,
        fault: StoreFault = StoreFault(),
        newGeneration: () -> UUID = UUID::randomUUID,
    ) = CommandBuild(database, shipped, provider, notifier, fault, newGeneration)

    /** `dp-admin` of the build that ships [shipped], in process. */
    fun cli(
        shipped: ShippedSettings,
        vararg args: String,
        stdin: InputStream = InputStream.nullInputStream(),
        properties: Map<String, Any> = emptyMap(),
    ): DpAdminCli.Result =
        DpAdminCli.run(
            arrayOf(*args),
            database.database,
            mapOf("spring.datasource.hikari.connection-timeout" to "2000") + properties,
            extraInitializers = listOf(ApplicationContextInitializer<GenericApplicationContext> { shipped.register(it) }),
            stdin = stdin,
        )

    fun reset(
        shipped: ShippedSettings,
        base: ConfigurationHead,
        proposal: String,
        operation: UUID = UUID.randomUUID(),
        operator: String = OPERATOR,
        reason: String = REASON,
        properties: Map<String, Any> = emptyMap(),
    ): DpAdminCli.Result =
        cli(
            shipped,
            "config-reset",
            *commandFlags(base, operation, operator, reason),
            stdin = proposal.byteInputStream(),
            properties = properties,
        )

    /** Revisions, receipts and success events. */
    fun effects(): List<Int> =
        listOf("revisions", "commands", "audit WHERE outcome = 'success'").map {
            requireNotNull(migrator.queryForObject("SELECT count(*) FROM public.system_config_$it", Int::class.java))
        }

    /** Every configuration row but the failure events, as text. */
    fun durable(): List<String> =
        listOf("state", "settings", "revisions", "commands", "audit").flatMap { table ->
            migrator
                .queryForList("SELECT to_jsonb(t)::text FROM public.system_config_$table t ORDER BY 1", String::class.java)
                .map { checkNotNull(it) }
                .filterNot { table == "audit" && parsedJson(it)["outcome"].textValue() == "failure" }
        }

    /** The reason of each failure event, oldest first. */
    fun failures(): List<String> =
        migrator
            .queryForList(
                "SELECT reason_code FROM public.system_config_audit WHERE outcome = 'failure' ORDER BY recorded_at, event_id",
                String::class.java,
            ).map { checkNotNull(it) }

    /** The database's own clock, read on a connection of its own. */
    fun databaseClock(): Instant = checkNotNull(migrator.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java)).toInstant()

    /**
     * Requires the one failure event that carries [correlation], and nothing in it beyond [action], the safe [actor], the closed
     * [reason], an empty change list, [target] or none, and a time the database set between [before] and [after]. [durable]
     * leaves failure events out, so the event of a refusal is read here, from this connection.
     */
    fun failureEvent(
        correlation: UUID,
        before: Instant,
        after: Instant,
        action: String,
        actor: String,
        reason: String,
        target: ConfigurationHead?,
    ) {
        val events =
            migrator.queryForList(
                "SELECT to_jsonb(t)::text FROM public.system_config_audit t WHERE correlation_id = ?",
                String::class.java,
                correlation,
            )
        withClue(events) { events.size shouldBe 1 }
        val event = parsedJson(checkNotNull(events.single()))
        withClue(event) {
            listOf(
                event["outcome"],
                event["action"],
                event["actor"],
                event["reason_code"],
                event["correlation_id"],
            ).map { it.textValue() } shouldBe
                listOf("failure", action, actor, reason, correlation.toString())
            (event["changes_json"].isArray && event["changes_json"].isEmpty) shouldBe true
            val generation = event["generation"].takeUnless(JsonNode::isNull)?.textValue()
            (generation to event["revision"].takeUnless(JsonNode::isNull)?.longValue()) shouldBe
                (target?.generation?.toString() to target?.revision)
            (OffsetDateTime.parse(event["recorded_at"].textValue()).toInstant() in before..after) shouldBe true
        }
    }

    /** Requires one revision, one receipt and one success event for each of [count] accepted commands. */
    fun <T> accepts(
        count: Int = 1,
        block: () -> T,
    ): T {
        val before = effects()
        return block().also { withClue("effects") { effects() shouldBe before.map { it + count } } }
    }

    /** Requires that nothing but failure events is left behind. */
    fun <T> changesNothing(block: () -> T): T {
        val before = durable()
        return block().also { withClue("a refused command or a replay changed the store") { durable() shouldBe before } }
    }

    /** The `table.column` of every configuration column whose text holds [text]. */
    fun columnsHolding(text: String): Set<String> =
        listOf("state", "settings", "revisions", "commands", "audit")
            .flatMap { table ->
                migrator
                    .queryForList(
                        "SELECT DISTINCT '$table.' || field.key FROM public.system_config_$table t, jsonb_each_text(to_jsonb(t)) field " +
                            "WHERE position(? in field.value) > 0",
                        String::class.java,
                        text,
                    ).map { checkNotNull(it) }
            }.toSet()

    /** Edits [column] of the head revision by hand. [expression] is SQL over the row. */
    fun damage(
        column: String,
        expression: String,
    ) {
        migrator.update(
            "UPDATE public.system_config_revisions SET $column = $expression WHERE (generation, revision) = " +
                "(SELECT generation, head_revision FROM public.system_config_state)",
        ) shouldBe 1
    }

    /** Refuses every insert of an [outcome] event while [block] runs. */
    fun <T> failingAudit(
        outcome: String,
        block: () -> T,
    ): T {
        migrator.execute(
            "CREATE FUNCTION public.refuse_audit() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''refused audit''; END'",
        )
        migrator.execute(
            "CREATE TRIGGER refuse_audit BEFORE INSERT ON public.system_config_audit FOR EACH ROW " +
                "WHEN (NEW.outcome = '$outcome') EXECUTE FUNCTION public.refuse_audit()",
        )
        return try {
            block()
        } finally {
            migrator.execute("DROP FUNCTION public.refuse_audit() CASCADE")
        }
    }

    fun copy(name: String) = CommandInstallation(installation.copy(name))

    companion object {
        /** An installation that [shipped] has started. */
        fun started(
            name: String,
            shipped: ShippedSettings = ShippedSettings.history(1),
        ): CommandInstallation =
            CommandInstallation(UpgradeInstallation.create("commands_$name")).also { it.installation.start(shipped) {} }
    }
}

/** The whole application with this catalog, and one eager reader of [UPGRADE_TEST_KEY]. */
internal fun ShippedSettings.wholeApplication() =
    ApplicationContextInitializer<GenericApplicationContext> { context ->
        register(context)
        context.registerBean(
            ConfigurationFirstRead::class.java,
            Supplier {
                val snapshot = requireNotNull(context.getBean(ConfigurationSnapshotProvider::class.java).capture())
                ConfigurationFirstRead(snapshot.target.id, snapshot.bound(UPGRADE_TEST_KEY))
            },
        )
    }

/** The files rows 8 to 10 share, for an installation whose IDs and times are its own. */
internal class CommandGoldens(
    /** The text that stands for each actual generation. */
    private val generations: Map<UUID, UUID>,
) {
    fun read(name: String): JsonNode =
        requireNotNull(CommandGoldens::class.java.getResourceAsStream("/commands/$name.json")).use(CommandDocuments.JSON::readTree)

    /** [payload] with the documented generations, and with a time as each documented time where it has one. */
    fun shouldMatch(
        name: String,
        payload: JsonNode,
    ) {
        val renamed = generations.entries.fold(payload.toString()) { text, (actual, documented) -> text.replace("$actual", "$documented") }
        val given = untimed(parsedJson(renamed))
        withClue("$name.json is not $given") { given shouldBe untimed(read(name)) }
    }

    private fun untimed(node: JsonNode): JsonNode {
        node.findParents(SAVED_AT).forEach { row ->
            Instant.parse(row[SAVED_AT].textValue())
            (row as ObjectNode).put(SAVED_AT, "a time")
        }
        return node
    }

    private companion object {
        const val SAVED_AT = "saved_at"
    }
}
