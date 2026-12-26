package co.datapipelines.integration

import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** What this server's own status route says about the activity setting of [boot], or null once that boot is not listed. */
internal fun FleetServer.settingStatusOf(boot: String): String? =
    statusNow()["instances"]
        .singleOrNull { it["boot_id"].textValue() == boot }
        ?.get("settings")
        ?.get(ActivitySetting.KEY)
        ?.get("status")
        ?.textValue()

/** Follows the row of a crashed [boot] through its two deadlines, each judged on the clock of the database. */
internal fun FleetServer.shouldForget(
    site: FleetInstallation,
    boot: String,
) {
    val row = requireNotNull(site.report(boot))
    row["retired_at"].isNull shouldBe true
    val (expires, pruned) = row.time("expires_at") to row.time("prune_at")
    val seen = mutableSetOf<String?>()
    do {
        val before = site.now()
        val shown = settingStatusOf(boot)
        val after = site.now()
        val due =
            when {
                after < expires -> "applied"
                before >= expires && after < pruned -> "unknown"
                before >= pruned -> null
                else -> shown
            }
        withClue("at $before, with the deadlines $expires and $pruned") { shown shouldBe due }
        seen += shown
    } while (before < pruned)
    seen.containsAll(setOf("unknown", null)) shouldBe true
}

/** Ends [server] while its row is locked, so its last report and its retirement queue for it. The row is retired for good. */
internal fun FleetInstallation.shouldRetireOnce(
    server: FleetServer,
    boot: String,
) {
    whileLocked("system_config_instances", "WHERE boot_id = '$boot'") {
        FleetServer.awaitTrue("a report that waits for its row") { waitingSessions() > 0 }
        server.terminate()
    }
    server.awaitExit()
    val retired = requireNotNull(report(boot))
    retired["retired_at"].isNull shouldBe false
    val reported = retired["report_sequence"].longValue()
    requireNotNull(report(boot))["report_sequence"].longValue() shouldBe reported
}

/** Takes the row of a live [boot] away between two of its reports, as a cleanup does once the row is due. */
internal fun FleetInstallation.pruneWhileReporting(boot: String) =
    whileLocked("system_config_instances", "WHERE boot_id = '$boot'") { session ->
        FleetServer.awaitTrue("a report that waits for its row") { waitingSessions() > 0 }
        session.createStatement().use {
            it.executeUpdate("DELETE FROM public.system_config_instances WHERE boot_id = '$boot'") shouldBe 1
        }
    }

/** The runtime login can add to the history and never change or remove what is there. */
internal fun FleetInstallation.shouldKeepItsHistory() {
    val target = database.database
    val runtime = JdbcTemplate(DriverManagerDataSource(target.jdbcUrl, MetadataLogins.RUNTIME, target.password))
    val before = commandInstallation().durable()
    val columns = mapOf("revisions" to "actor", "settings" to "policy", "audit" to "actor", "commands" to "actor")
    for ((table, column) in columns) {
        withClue(table) {
            shouldThrow<DataAccessException> { runtime.update("UPDATE public.system_config_$table SET $column = $column") }
            shouldThrow<DataAccessException> { runtime.update("DELETE FROM public.system_config_$table") }
        }
    }
    commandInstallation().durable() shouldBe before
}

/** Holds rows of [table], or the whole table without a [filter], while [work] runs. What [work] did to them commits at its end. */
internal fun <T> FleetInstallation.whileLocked(
    table: String,
    filter: String? = null,
    work: (java.sql.Connection) -> T,
): T =
    checkNotNull(migrator.dataSource).connection.use { session ->
        session.autoCommit = false
        val lock = filter?.let { "SELECT 1 FROM public.$table $it FOR UPDATE" } ?: "LOCK TABLE public.$table IN ACCESS EXCLUSIVE MODE"
        session.createStatement().use { it.execute(lock) }
        work(session).also { session.commit() }
    }

/**
 * Holds the pipelines page that [begin] asks for at its chart, after it took its settings, while [work] runs, and returns it. The
 * page reads its recent list from the same table first, so a second lock queues behind that read and has the table next.
 */
internal fun <T> FleetInstallation.whileChartWaits(
    begin: () -> T,
    work: () -> Unit,
): T =
    checkNotNull(migrator.dataSource).connection.use { second ->
        second.autoCommit = false
        val (page, queued) =
            whileLocked("pipelines") {
                val page = begin()
                FleetServer.awaitTrue("the page at its recent list") { waitingSessions() == 1 }
                val queued = CompletableFuture.runAsync { second.createStatement().use { it.execute(PIPELINES_ALONE) } }
                FleetServer.awaitTrue("the second lock behind it") { waitingSessions() == 2 }
                page to queued
            }
        queued.get(QUEUE_SECONDS, TimeUnit.SECONDS)
        FleetServer.awaitTrue("the page at its chart") { waitingForAChart() }
        work()
        page.also { second.commit() }
    }

/** Only the administrator of the server may see what other logins wait with. */
private fun FleetInstallation.waitingForAChart(): Boolean {
    val target = database.database
    val waiting =
        JdbcTemplate(DriverManagerDataSource(target.jdbcUrl, target.username, target.password)).queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' " +
                "AND query LIKE 'WITH admitted%'",
            Int::class.java,
        )
    return waiting == 1
}

private const val PIPELINES_ALONE = "LOCK TABLE public.pipelines IN ACCESS EXCLUSIVE MODE"
private const val QUEUE_SECONDS = 60L
