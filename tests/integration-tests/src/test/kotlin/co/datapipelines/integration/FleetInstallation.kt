package co.datapipelines.integration

import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.nio.file.Files
import java.time.OffsetDateTime
import java.util.UUID

/** One page of the lifecycle home and the counts a fleet reads from it. */
internal enum class FleetFamily(
    val path: String,
    val objects: String,
    val versions: String,
    val reference: String,
    private val body: String,
) {
    PIPELINES("pipelines", "pipelines", "pipeline_versions", "pipeline_id", """{"nodes":[]}"""),
    TEMPLATES("templates", "templates", "template_versions", "template_id", "SELECT 1"),
    DASHBOARDS(
        "dashboards",
        "dashboards",
        "dashboard_versions",
        "dashboard_id",
        """{"display_name":"Fleet","visualizations":[],"layout":{}}""",
    ),
    VISUALIZATIONS(
        "visualizations",
        "visualizations",
        "visualization_versions",
        "visualization_id",
        """{"display_name":"Fleet","renderer":{"kind":"table","version":"1"},"inputs":{},"config":{},"bindings":{}}""",
    ),
    PARAMETER_SETS(
        "parameter-sets",
        "parameter_sets",
        "parameter_set_versions",
        "parameter_set_id",
        """{"display_name":"Fleet","parameters":[]}""",
    ),
    ;

    /** One object in [workspace] with a single draft whose last write was [age] days ago. */
    fun seedDraft(
        jdbc: JdbcTemplate,
        workspace: UUID,
        age: Int,
    ) {
        val id = UUID.randomUUID()
        val owned = if (this == PIPELINES) "owner_id" else "created_by"
        jdbc.update(
            "INSERT INTO public.$objects (id, workspace_id, name, display_name, $owned) VALUES (?, ?, ?, 'Fleet', ?)",
            id,
            workspace,
            "fleet/draft_$age",
            FleetControls.ADMIN,
        )
        val (columns, values) = if (this == TEMPLATES) TEMPLATE_BODY else "body_json" to "?::jsonb"
        jdbc.update(
            "INSERT INTO public.$versions ($reference, version, $columns, body_hash, status, created_by, created_at, updated_at) " +
                "VALUES (?, 1, $values, ?, 'DRAFT', ?, NOW() - make_interval(days => ?), NOW() - make_interval(days => ?))",
            id,
            body,
            "fleet-$id",
            FleetControls.ADMIN,
            age + 1,
            age,
        )
    }

    private companion object {
        val TEMPLATE_BODY =
            "engine, dialect, is_library, imports_json, body" to "'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, ?"
    }
}

/** A database that the servers of one case share, with drafts of 2, 10 and 20 days in every family. */
internal class FleetInstallation(
    val database: ConfigurationBootDatabase,
) {
    val migrator: JdbcTemplate = database.migrator

    /** One at a time: a copy sets up the logins, which all databases of the server share. */
    fun copy(name: String) = synchronized(COPIES) { FleetInstallation(UpgradeInstallation(database).copy("fleet_$name").database) }

    fun head() = requireNotNull(database.head()) { "the installation has no head" }

    fun execute(statement: String) = migrator.execute(statement)

    /** The clock that every deadline of a report is measured on. */
    fun now(): OffsetDateTime = requireNotNull(migrator.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java))

    /** The row of [boot] while it exists. */
    fun report(boot: String): JsonNode? = reports()[boot]

    fun count(query: String): Int = requireNotNull(migrator.queryForObject(query, Int::class.java))

    /** The stored rows of the servers, by boot. */
    fun reports(): Map<String, JsonNode> = database.reports().map(::parsedJson).associateBy { it["boot_id"].textValue() }

    /** Records the sign-in that [FleetServer.session] names, once this database has the tables of V81 (#1239). */
    fun recordSession() {
        val installed = "SELECT to_regclass('public.oauth_system_ceremonies') IS NOT NULL"
        if (migrator.queryForObject(installed, Boolean::class.java) != true) return
        migrator.update(
            "INSERT INTO public.oauth_system_ceremonies (id, member_id, origin, login_method, factor_epoch, created_at, expires_at) " +
                "VALUES (?, ?, 'https://e2e.example', 'pwd', 1, NOW(), NOW() + INTERVAL '8 hours') ON CONFLICT (id) DO NOTHING",
            SIGN_IN,
            FleetControls.ADMIN,
        )
    }

    companion object {
        const val WORKSPACE = "fleet"
        const val EMAIL = "fleet-admin@e2e.test"
        val AGES = listOf(2, 10, 20)

        /** The one sign-in of [FleetServer.session]. Every copy of a database carries it. */
        val SIGN_IN: UUID = UUID.fromString("00000000-0000-4000-8000-0000000013c0")
        private val COPIES = Any()
        private val HOME = UUID.fromString("00000000-0000-4000-8000-0000000013a0")
        private val FOREIGN = UUID.fromString("00000000-0000-4000-8000-0000000013b0")

        /** The migrated schema and the drafts, before any server has started on it. */
        val pristine: FleetInstallation by lazy {
            val database = ConfigurationBootDatabase("fleet_pristine").also { it.migrateThrough("81") }
            FleetInstallation(database).also { seed(it, loginDirectory = true) }
        }

        /** The schema of the last release before managed configuration, with the same drafts. No server has started on it. */
        val preModule: FleetInstallation by lazy {
            val database = ConfigurationBootDatabase("fleet_pre_module").also { it.migrateThrough("77") }
            FleetInstallation(database).also { seed(it, loginDirectory = false) }
        }

        /** [pristine] after the first start of the editable build and its clean end: revision 1 with a window of 14. */
        val initialized: FleetInstallation by lazy {
            pristine.copy("initialized").also { site ->
                val directory = Files.createTempDirectory("fleet-initialized")
                Fleet(directory).use { it.start(site) }
                directory.toFile().deleteRecursively()
            }
        }

        /** [initialized] after an operator saved a window of 9 as revision 2. */
        val revised: FleetInstallation by lazy {
            initialized.copy("revised").also { it.database.saveWindow(REVISED_WINDOW, ActivitySetting.KEY) }
        }
        const val REVISED_WINDOW = 9

        /** Whether the schema holds the login directory (V78) is [loginDirectory], which the fixture that migrated it says. */
        private fun seed(
            installation: FleetInstallation,
            loginDirectory: Boolean,
        ) {
            val target = installation.database.database
            val jdbc = JdbcTemplate(DriverManagerDataSource(target.jdbcUrl, target.username, target.password))
            listOf(HOME to WORKSPACE, FOREIGN to "fleet-foreign").forEach { (id, name) ->
                jdbc.update("INSERT INTO public.workspaces (id, name, display_name) VALUES (?, ?, ?)", id, name, name)
            }
            if (loginDirectory) {
                SharedE2e.insertHumanUser(
                    jdbc = jdbc,
                    id = FleetControls.ADMIN,
                    email = EMAIL,
                    displayName = "Fleet Admin",
                    provider = "test",
                    providerSubject = "fleet-admin",
                    isAdmin = true,
                )
            } else {
                jdbc.update(
                    "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES (?, ?, 'Fleet Admin', 'test', 'fleet-admin', TRUE, TRUE)",
                    FleetControls.ADMIN,
                    EMAIL,
                )
            }
            jdbc.update(
                "INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'workspace_admin')",
                HOME,
                FleetControls.ADMIN,
            )
            installation.recordSession()
            E2eSession.seedAuthenticator(target.jdbcUrl, target.username, target.password, FleetControls.ADMIN.toString())
            FleetFamily.entries.forEach { family ->
                AGES.forEach { family.seedDraft(jdbc, HOME, it) }
                // Another workspace's fresh draft, which no count of this one may include.
                family.seedDraft(jdbc, FOREIGN, 1)
            }
        }
    }
}
