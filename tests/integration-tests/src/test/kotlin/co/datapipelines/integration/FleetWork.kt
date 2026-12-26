package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/** The pipelines and schedules of one scheduling server, made over its own HTTP surface. */
internal class FleetWork(
    private val server: FleetServer,
    private val site: FleetInstallation,
) {
    private val schedules = mutableMapOf<String, String>()
    private val business = SharedE2e.postgres

    /** Only a superuser sees what another login runs. */
    private val administrator =
        JdbcTemplate(DriverManagerDataSource(business.jdbcUrl, business.username, business.password))

    fun prepare() {
        server.post(
            "/api/v1/datasources",
            json(
                "name" to SOURCE,
                "display_name" to "Fleet business",
                "dialect" to "POSTGRES",
                "jdbc_url" to MetadataLogins.businessDatabase(business),
                "username" to business.username,
                "password" to business.password,
            ),
        )
        schedule(FAST, "SELECT 'fast' AS v")
        schedule(LATE, "SELECT 'late' AS v")
        schedule(FleetControls.MANAGED_RUN, "SELECT 'managed' AS v")
        schedule(SLOW, "SELECT 'slept' AS v FROM (SELECT pg_sleep($SLEEP_SECONDS)) s")
    }

    private fun schedule(
        name: String,
        sql: String,
    ) {
        val template =
            server.post(
                "/api/v1/templates",
                json(
                    "id" to "fleet/$name.sql",
                    "dialect" to "POSTGRES",
                    "display_name" to name,
                    "description" to "A read of known duration",
                    "imports" to emptyList<Any>(),
                    "body" to sql,
                ),
            )
        server.post("/api/v1/templates/release", json("name" to "fleet/$name.sql"), template["body_hash"].textValue())
        val node =
            mapOf(
                "id" to "read",
                "description" to "One read of known duration",
                "type" to "DQL",
                "source" to SOURCE,
                "template" to mapOf("id" to "fleet/$name.sql", "version" to 1),
                "output" to mapOf("target" to "caller"),
                "depends_on" to emptyList<String>(),
            )
        val pipeline = server.post("/api/v1/pipelines", json("name" to "fleet/$name", "nodes" to listOf(node)))
        server.post("/api/v1/pipelines/${pipeline["id"].textValue()}/release", "{}", pipeline["body_hash"].textValue())
        val yearly =
            json(
                "name" to "fleet/${name}_yearly",
                "payload" to mapOf("pipeline" to "fleet/$name", "version" to 1),
                "cron" to "0 3 1 1 *",
                "timezone" to "UTC",
            )
        schedules[name] = server.post("/api/v1/schedules", yearly)["id"].textValue()
    }

    /** Records one run of [name] at this server, or at [another] of the same installation, and returns its address. */
    fun request(
        name: String,
        another: FleetServer = server,
    ): String {
        val schedule = "/api/v1/schedules/${schedules.getValue(name)}"
        return "$schedule/runs/${another.post("$schedule/run", "{}")["id"].textValue()}"
    }

    /**
     * Records one run of [name] through the schedule service of the server, not its route, and returns the address [request]
     * returns. A latched server refuses the route at its door (#1365 L6); the row is written all the same, where another peer's
     * delivery would write it, so the scheduler of that server still decides about the run.
     */
    fun recordThroughConsole(name: String): String {
        val schedule = schedules.getValue(name)
        val workspace =
            site.migrator.queryForMap("SELECT workspace_id FROM public.schedules WHERE id = ?::uuid", schedule)["workspace_id"]
        val run = server.ask("record-run $workspace $schedule")["id"].textValue()
        return "/api/v1/schedules/$schedule/runs/$run"
    }

    fun run(address: String): JsonNode = server.read(address)

    fun state(address: String): String = run(address)["state"].textValue()

    /** The state of the run at [address], read from the shared tables: a latched server refuses its own run route (#1365 L6). */
    fun storedState(address: String): String =
        requireNotNull(
            site.migrator.queryForObject(
                "SELECT state FROM public.schedule_runs WHERE id = ?::uuid",
                String::class.java,
                address.substringAfterLast('/'),
            ),
        )

    /** The status of the execution of the run at [address], its id read from the shared tables as [execution] reads it over the route. */
    fun storedExecution(address: String): String =
        requireNotNull(
            site.migrator.queryForObject(
                "SELECT status FROM public.pipeline_executions WHERE execution_id = ?::uuid",
                String::class.java,
                storedExecutionId(address)?.toString(),
            ),
        )

    /** The execution a run was given at its claim; [admissionOf] reads it from the same row. */
    private fun storedExecutionId(address: String): UUID? =
        site.migrator
            .queryForMap(
                "SELECT execution_id FROM public.schedule_runs WHERE id = ?::uuid",
                address.substringAfterLast('/'),
            )["execution_id"] as UUID?

    fun awaitRun(
        address: String,
        state: String,
    ) = FleetServer.awaitTrue("$address to be $state", seconds = 90) { state(address) == state }

    /** Waits until the statement of [SLOW] sleeps in the database. */
    fun awaitSleeping() =
        FleetServer.awaitTrue("the slow statement") {
            administrator
                .queryForList(
                    "SELECT pid FROM pg_catalog.pg_stat_activity " +
                        "WHERE query LIKE '%pg_sleep($SLEEP_SECONDS)%' AND query NOT LIKE '%pg_stat_activity%' AND state = 'active'",
                    Int::class.java,
                ).isNotEmpty()
        }

    fun execution(address: String): String =
        requireNotNull(
            site.migrator.queryForObject(
                "SELECT status FROM public.pipeline_executions WHERE execution_id = ?::uuid",
                String::class.java,
                run(address)["execution_id"].textValue(),
            ),
        )

    /** True once the scheduler has handed the run at [address] to its worker and the worker has put it back for later. */
    fun putBack(address: String): Boolean =
        site.count(
            "SELECT count(*) FROM public.scheduled_tasks WHERE task_name = 'schedule-run' AND NOT picked " +
                "AND execution_time > clock_timestamp() AND task_instance = '${address.substringAfterLast('/')}'",
        ) == 1

    /** True once the run at [address] has been due for longer than a scheduler takes to find it, and nobody has picked it up. */
    fun overdue(address: String): Boolean =
        site.count(
            "SELECT count(*) FROM public.scheduled_tasks WHERE task_name = 'schedule-run' AND NOT picked " +
                "AND execution_time < clock_timestamp() - make_interval(secs => $CLAIM_SECONDS) " +
                "AND task_instance = '${address.substringAfterLast('/')}'",
        ) == 1

    /** The attempts of a run that waited for capacity, and whether it was ever claimed. */
    fun admissionOf(address: String): Map<String, Any?> =
        site.migrator.queryForMap(
            "SELECT state, attempts, execution_id, claimed_at FROM public.schedule_runs WHERE id = ?::uuid",
            address.substringAfterLast('/'),
        )

    fun executions(): Int = site.count("SELECT count(*) FROM public.pipeline_executions")

    private fun json(vararg fields: Pair<String, Any>): String = ObjectMapper().writeValueAsString(mapOf(*fields))

    companion object {
        const val FAST = "fast"
        const val SLOW = "slow"

        /** Like [FAST]. A schedule has one run at a time, and one that is refused stays its run. */
        const val LATE = "late"
        private const val SOURCE = "pg-fleet"

        /** Longer than the case, and told apart from the sleeps of the other suites on this server. */
        private const val SLEEP_SECONDS = 173

        /** Several rounds of the polling interval in [SCHEDULING]. */
        private const val CLAIM_SECONDS = 5

        val SCHEDULING =
            mapOf(
                "datapipelines.scheduler.enabled" to "true",
                "datapipelines.scheduler.tick-interval-seconds" to "1",
                "datapipelines.scheduler.polling-interval-seconds" to "1",
                "datapipelines.scheduler.shutdown-wait-seconds" to "2",
            )
    }
}
