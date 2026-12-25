package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.MetadataConfigurationCommandStore
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID

/** The configuration tables of this module's database, with the real stores over them. Creating it clears the tables. */
internal class CommandTables : CommandRows {
    private val owner = SharedPostgres.ownerJdbc
    private val dataSource = SharedPostgres.dataSource()

    init {
        val tables = listOf("state", "revisions", "settings", "commands", "audit").joinToString { "public.system_config_$it" }
        owner.execute("TRUNCATE $tables CASCADE")
        owner.execute("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)")
    }

    override fun startupStore(): ConfigurationStore = MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource))

    override fun commandStore(): ConfigurationCommandStore = commandStore { it }

    fun commandStore(transactions: (PlatformTransactionManager) -> PlatformTransactionManager): ConfigurationCommandStore =
        MetadataConfigurationCommandStore(dataSource, transactions(DataSourceTransactionManager(dataSource)))

    override fun head(): ConfigurationHead =
        owner
            .query("SELECT generation, head_revision FROM public.system_config_state") { row, _ ->
                ConfigurationHead(row.getObject(1, UUID::class.java), row.getLong(2))
            }.single()

    override fun durable(): List<String> =
        listOf("state", "settings", "revisions", "commands")
            .flatMap { table ->
                owner
                    .queryForList("SELECT row_to_json(t)::text FROM public.system_config_$table t ORDER BY 1", String::class.java)
                    .map { checkNotNull(it) { "a configuration row renders as JSON text" } }
            } +
            owner
                .queryForList(
                    "SELECT row_to_json(t)::text FROM public.system_config_audit t WHERE outcome = 'success' ORDER BY 1",
                    String::class.java,
                ).map { checkNotNull(it) { "a successful audit row renders as JSON text" } }

    override fun failures(): List<List<String?>> =
        owner.query(
            """
            SELECT action, actor, reason_code, revision::text, changes_json::text, correlation_id::text
            FROM public.system_config_audit WHERE outcome = 'failure' ORDER BY recorded_at, event_id
            """.trimIndent(),
        ) { row, _ -> (1..FAILURE_FIELDS).map(row::getString) }

    override fun counts(): List<Int> =
        listOf("revisions", "commands", "audit WHERE outcome = 'success'").map {
            checkNotNull(owner.queryForObject("SELECT count(*) FROM public.system_config_$it", Int::class.java))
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

    fun loseRelease(
        key: String,
        version: Int,
    ) {
        owner.update("DELETE FROM public.system_config_settings WHERE key = ? AND version = ?", key, version) shouldBe 1
    }

    /** The one command document. */
    fun command(): String = checkNotNull(owner.queryForObject("SELECT command_json FROM public.system_config_commands", String::class.java))

    private companion object {
        const val FAILURE_FIELDS = 6
    }
}
