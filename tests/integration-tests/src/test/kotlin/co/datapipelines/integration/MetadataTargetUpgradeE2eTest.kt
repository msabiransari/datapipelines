package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import javax.sql.DataSource
import kotlin.io.path.writeText

/**
 * The metadata privilege split over an installation that PREDATES it, end to end (#1236, datasources.md §5.9): a
 * database at V69 owned by the login the application ran as, with two datasources in it that the new rule refuses —
 * provisioned, upgraded and started three times, with the product's own REST, page and MCP surfaces asked for each.
 *
 * The two old rows hold a credential nobody can decrypt, so anything that tried to USE one would say so instead.
 * `MetadataTargetGuardIntegrationTest` (modules/datasources) is what counts connections; this is the installation.
 */
@ExtendWith(OutputCaptureExtension::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MetadataTargetUpgradeE2eTest {
    private val mapper = ObjectMapper()
    private val oidc = OidcDiscoveryStub()
    private val files: Path = Files.createTempDirectory("metadata-target-upgrade")

    private lateinit var metadata: SharedE2e.SharedPostgresRef
    private lateinit var business: SharedE2e.SharedPostgresRef
    private lateinit var app: ConfigurableApplicationContext
    private lateinit var bootLog: String

    @BeforeAll
    fun upgrade(output: CapturedOutput) {
        business = SharedE2e.scratchDatabase("metadata_target_business")
        sql(
            business,
            "DO ${'$'}${'$'} BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$READER') " +
                "THEN CREATE ROLE $READER; END IF; END ${'$'}${'$'}",
            "ALTER ROLE $READER LOGIN PASSWORD '$READER_PASSWORD'",
            "CREATE TABLE orders (id INT PRIMARY KEY)",
            "INSERT INTO orders VALUES (41), (42)",
            "GRANT SELECT ON orders TO $READER",
        )
        metadata = SharedE2e.scratchDatabase("metadata_target_upgrade")
        migrateBeforeTheSplit()
        seedInstallation()
        MetadataLogins.provision(metadata.jdbcUrl, metadata.username, metadata.password)
        app = boot(manifest(BUSINESS to READER_PASSWORD, MOVED_MATCHING to READER_PASSWORD, MOVED_CHANGED to READER_PASSWORD))
        bootLog = output.all
        // This scratch database is not one E2eSession.jwt knows, and V71 only exists after boot: seed the admin's MFA factor here (#1237).
        E2eSession.seedAuthenticator(metadata.jdbcUrl, metadata.username, metadata.password, ADMIN)
        // Bootstrap registers a datasource for the installation; a workspace sees it once it is granted.
        sql(
            metadata,
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES ('$BUSINESS', '$WORKSPACE', '$ADMIN')",
        )
    }

    @AfterAll
    fun stop() {
        app.close()
        oidc.close()
    }

    // ------------------------------------------------------------------ the upgrade itself

    @Test
    @Order(1)
    fun `the upgraded application runs as the runtime login, over the data it had`() {
        app.getBean(DataSource::class.java).connection.use { connection ->
            connection.createStatement().executeQuery("SELECT current_user, session_user").use { rows ->
                rows.next()
                listOf(rows.getString(1), rows.getString(2)) shouldContainExactly listOf(MetadataLogins.RUNTIME, MetadataLogins.RUNTIME)
            }
        }
        scalar("SELECT max(version::int)::text FROM flyway_schema_history WHERE success") shouldBe "75"
        scalar("SELECT display_name FROM users WHERE id = '$ADMIN'") shouldBe "Admin before the split"
        admin().get("/api/v1/datasources/$OLD_TARGET").statusCode() shouldBe 200
    }

    @Test
    @Order(1)
    fun `start-up names each datasource it will refuse, once, and says nothing else about it`() {
        inventoryIn(bootLog) shouldContainExactlyInAnyOrder listOf("name=$OLD_TARGET reason=target", "name=$OLD_LOGIN reason=login")
        bootLog shouldContain "event=datasource.metadata_target_conflicts total=2"
        bootLog shouldNotContain "event=datasource.metadata_target_conflicts total=2 logged="
        saysNothingSecret(bootLog)
    }

    @Test
    @Order(1)
    fun `the refused rows are as they were, bootstrap entries of the same name included`() {
        listOf(OLD_TARGET, OLD_LOGIN).forEach { name ->
            withClue(name) { credentialOf(name) shouldBe UNREADABLE_CREDENTIAL }
        }
    }

    // ------------------------------------------------------------------ every surface

    @Test
    @Order(2)
    fun `REST, the page and MCP refuse to test an old row with one code, and record no test`() {
        listOf(OLD_TARGET to "target", OLD_LOGIN to "login").forEach { (name, reason) ->
            val rest = admin().post("/api/v1/datasources/$name/test")
            withClue(rest.asString()) {
                rest.statusCode() shouldBe 400
                rest.jsonPath().getString("error.code") shouldBe CODE
                rest.jsonPath().getString("error.details.reason") shouldBe reason
            }
            val page = admin().header("HX-Request", "true").post("/partials/datasources/$name/test")
            withClue(page.asString()) {
                page.statusCode() shouldBe 200
                page.asString() shouldContain CODE
            }
            mcp("datasources_test", mapOf("name" to name)) shouldContain CODE
            scalar("SELECT (last_test_at IS NULL)::text FROM datasources WHERE name = '$name'") shouldBe "true"
        }
    }

    @Test
    @Order(2)
    fun `reading through an old row is refused with that code, not as a database that is down`() {
        listOf(OLD_TARGET, OLD_LOGIN).forEach { name ->
            listOf(
                mcp("sql_probe", mapOf("name" to name, "sql" to "SELECT email FROM users")),
                mcp("datasources_get_tables", mapOf("name" to name)),
                runOver(name),
            ).forEach { answer ->
                answer shouldContain CODE
                answer shouldNotContain "datasource_unreachable"
                answer shouldNotContain ADMIN_EMAIL
            }
        }
    }

    @Test
    @Order(2)
    fun `a registration that reaches the metadata database is refused, and so is an edit that would`() {
        val register = admin().body(registration("planted", metadata.jdbcUrl, READER)).post("/api/v1/datasources")
        withClue(register.asString()) {
            register.statusCode() shouldBe 400
            register.asString() shouldContain CODE
        }
        val asRuntime = admin().body(registration("planted", business.jdbcUrl, MetadataLogins.RUNTIME)).post("/api/v1/datasources")
        withClue(asRuntime.asString()) { asRuntime.asString() shouldContain CODE }
        scalar("SELECT count(*)::text FROM datasources WHERE name = 'planted'") shouldBe "0"

        val before = scalar("SELECT md5(d::text) FROM datasources d WHERE name = '$BUSINESS'")
        val edit = admin().body(registration(BUSINESS, metadata.jdbcUrl, READER)).put("/api/v1/datasources/$BUSINESS")
        withClue(edit.asString()) {
            edit.statusCode() shouldBe 400
            edit.asString() shouldContain CODE
        }
        scalar("SELECT md5(d::text) FROM datasources d WHERE name = '$BUSINESS'") shouldBe before
    }

    @Test
    @Order(2)
    fun `another database on the same server, under its own login, answers`() {
        val tested = admin().post("/api/v1/datasources/$BUSINESS/test")
        withClue(tested.asString()) { tested.jsonPath().getBoolean("data.connected") shouldBe true }
        mcp("sql_probe", mapOf("name" to BUSINESS, "sql" to "SELECT id, current_user AS who FROM orders ORDER BY id")).let {
            it shouldContain "42"
            it shouldContain READER
        }
        runOver(BUSINESS) shouldContain "data_ready"
    }

    // ------------------------------------------------------------------ the next start-ups

    @Test
    @Order(3)
    fun `bootstrap leaves a refused row alone, whether or not its file still holds the same credential`(output: CapturedOutput) {
        // Two rows with a real, readable credential, moved onto the metadata database behind the application's back.
        sql(metadata, "UPDATE datasources SET jdbc_url = '${metadata.jdbcUrl}' WHERE name IN ('$MOVED_MATCHING', '$MOVED_CHANGED')")
        val credentials = listOf(MOVED_MATCHING, MOVED_CHANGED).associateWith(::credentialOf)

        app.close()
        val before = output.all.length
        app = boot(manifest(BUSINESS to READER_PASSWORD, MOVED_MATCHING to READER_PASSWORD, MOVED_CHANGED to CHANGED_PASSWORD))
        val log = output.all.drop(before)

        given().port(port()).get("/health").statusCode() shouldBe 200
        listOf(MOVED_MATCHING, MOVED_CHANGED).associateWith(::credentialOf) shouldBe credentials
        inventoryIn(log) shouldContainExactlyInAnyOrder
            listOf(
                "name=$OLD_TARGET reason=target",
                "name=$OLD_LOGIN reason=login",
                "name=$MOVED_MATCHING reason=target",
                "name=$MOVED_CHANGED reason=target",
            )
        saysNothingSecret(log)
        admin().post("/api/v1/datasources/$BUSINESS/test").jsonPath().getBoolean("data.connected") shouldBe true
    }

    @Test
    @Order(4)
    fun `a new bootstrap entry that breaks the rule stops start-up, and nothing is saved`(output: CapturedOutput) {
        app.close()
        val planted = manifest(BUSINESS to READER_PASSWORD) + entry("planted-entry", metadata.jdbcUrl, READER, READER_PASSWORD)

        val failure = shouldThrow<Exception> { boot(planted).close() }

        generateSequence<Throwable>(failure) { it.cause }.mapNotNull(::codeOf).toList() shouldContain CODE
        scalar("SELECT count(*)::text FROM datasources WHERE name = 'planted-entry'") shouldBe "0"
        listOf(READER_PASSWORD, CHANGED_PASSWORD).forEach { output.all shouldNotContain it }
    }

    // ------------------------------------------------------------------ the installation

    /** Flyway to the last migration before the split, as the one login that did everything then. */
    private fun migrateBeforeTheSplit() {
        val configuration = Class.forName("org.flywaydb.core.Flyway").getMethod("configure").invoke(null)
        val type = configuration.javaClass
        type
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(configuration, metadata.jdbcUrl, metadata.username, metadata.password)
        type.getMethod("locations", Array<String>::class.java).invoke(configuration, arrayOf("classpath:db/migration"))
        type.getMethod("target", String::class.java).invoke(configuration, "69")
        val flyway = type.getMethod("load").invoke(configuration)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }

    private fun seedInstallation() {
        sql(
            metadata,
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                "('$ADMIN', '$ADMIN_EMAIL', 'Admin before the split', 'test', 'mtu-admin', TRUE, TRUE)",
            "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) VALUES " +
                "('$KEY_USER', '${KEY.id.lowercase()}@keys.invalid', 'key', 'key', '${KEY.id}', TRUE, FALSE, 'service')",
            "INSERT INTO workspace_members (workspace_id, user_id, role) VALUES ('$WORKSPACE', '$ADMIN', 'workspace_admin')",
            "INSERT INTO api_keys (id, user_id, created_by, name, key_hash, workspace_id, kind, role) VALUES " +
                "('${KEY.id}', '$KEY_USER', '$ADMIN', 'key', '${KEY.hash}', '$WORKSPACE', 'mcp', 'workspace_admin')",
            oldDatasource(OLD_TARGET, metadata.jdbcUrl, metadata.username),
            oldDatasource(OLD_LOGIN, business.jdbcUrl, MetadataLogins.RUNTIME),
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES " +
                "('$OLD_TARGET', '$WORKSPACE', '$ADMIN'), ('$OLD_LOGIN', '$WORKSPACE', '$ADMIN')",
        )
    }

    private fun oldDatasource(
        name: String,
        jdbcUrl: String,
        login: String,
    ) = "INSERT INTO datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted, created_by) VALUES " +
        "('$name', '$name', 'POSTGRES', '$jdbcUrl', '$login', decode('$UNREADABLE_CREDENTIAL', 'hex'), '$ADMIN')"

    /** The bootstrap file: the business database under [entries]' names, and both old rows with a credential of the file's own. */
    private fun manifest(vararg entries: Pair<String, String>): String =
        "datasources:\n" +
            entries.joinToString("") { (name, password) -> entry(name, business.jdbcUrl, READER, password) } +
            listOf(OLD_TARGET, OLD_LOGIN).joinToString("") { entry(it, business.jdbcUrl, READER, CHANGED_PASSWORD) }

    private fun entry(
        name: String,
        jdbcUrl: String,
        username: String,
        password: String,
    ) = """
        |  - name: $name
        |    dialect: POSTGRES
        |    jdbc_url: $jdbcUrl
        |    username: $username
        |    password: $password
        |    readonly: true
        |    global: true
        |
        """.trimMargin()

    private fun boot(manifest: String): ConfigurableApplicationContext {
        val file = files.resolve("datasources.yml").also { it.writeText(manifest) }
        val settings =
            mapOf(
                "server.port" to "0",
                "management.server.port" to "0",
                "spring.datasource.url" to metadata.jdbcUrl,
                "spring.datasource.username" to MetadataLogins.RUNTIME,
                "spring.datasource.password" to metadata.password,
                "spring.flyway.user" to MetadataLogins.MIGRATOR,
                "spring.flyway.password" to metadata.password,
                "datapipelines.redis.password" to "",
                "datapipelines.redis.host" to SharedE2e.redisHost,
                "datapipelines.redis.port" to SharedE2e.redisPort.toString(),
                "datapipelines.jwt.secret" to JWT_SECRET,
                "datapipelines.db.encryption-key" to ENCRYPTION_KEY,
                "datapipelines.auth.oidc.providers[0].name" to "google",
                "datapipelines.auth.oidc.providers[0].client-id" to "test-client-id",
                "datapipelines.auth.oidc.providers[0].client-secret" to "test-client-secret",
                "datapipelines.auth.oidc.providers[0].issuer-uri" to oidc.issuer,
                "datapipelines.auth.base-url" to "http://localhost:8080",
                "datapipelines.auth.bootstrap-admin-email" to ADMIN_EMAIL,
                "datapipelines.bootstrap.datasources-file" to file.toString(),
            )
        return SpringApplicationBuilder(DatapipelinesApplication::class.java)
            .web(WebApplicationType.SERVLET)
            .run(*settings.map { (key, value) -> "--$key=$value" }.toTypedArray())
    }

    // ------------------------------------------------------------------ asking it

    private fun port(): Int = app.environment.getRequiredProperty("local.server.port").toInt()

    private fun admin(): RequestSpecification =
        given().port(port()).contentType(ContentType.JSON).asSession(E2eSession.jwt(JWT_SECRET, ADMIN, ADMIN_EMAIL))

    private fun registration(
        name: String,
        jdbcUrl: String,
        username: String,
    ) = """{"name": "$name", "display_name": "$name", "dialect": "POSTGRES", "jdbc_url": "$jdbcUrl",
           "username": "$username", "password": "$READER_PASSWORD"}"""

    /** One tool call's whole answer, an error included. */
    private fun mcp(
        tool: String,
        arguments: Map<String, Any?>,
    ): String {
        val params = mapOf("name" to tool, "arguments" to arguments)
        val call = mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call", "params" to params)
        return given()
            .port(port())
            .contentType(ContentType.JSON)
            .accept("application/json, text/event-stream")
            .header("DP-API-Key", KEY.plaintext)
            .body(mapper.writeValueAsString(call))
            .post("/mcp")
            .asString()
    }

    /** Runs a one-node pipeline that reads [datasource], and returns every event of the run. */
    private fun runOver(datasource: String): String {
        val name = "test/run_over_" + datasource.replace('-', '_')
        val template =
            """{"id": "$name", "dialect": "POSTGRES", "display_name": "t", "description": "t", "imports": [],
               "body": "SELECT 1 AS n"}"""
        val created = admin().body(template).post("/api/v1/templates")
        withClue(created.asString()) { created.statusCode() shouldBe 201 }
        val node =
            """{"id": "read", "description": "d", "type": "DQL", "source": "$datasource", "template": {"id": "$name", "version": 1},
                "output": {"target": "caller"}, "depends_on": []}"""
        val pipeline =
            admin()
                .body(
                    """{"schema_version": 1, "name": "$name", "display_name": "p", "description": "p", "parameters": {},
                       "nodes": [$node]}""",
                ).post("/api/v1/pipelines")
        withClue(pipeline.asString()) { pipeline.statusCode() shouldBe 201 }
        return admin()
            .accept("text/event-stream")
            .body("""{"parameters": {}}""")
            .post("/api/v1/pipelines/${pipeline.jsonPath().getString("data.id")}/execute")
            .asString()
    }

    /** The product code [failure] carries, read by name: its type is not on this module's compile classpath. */
    private fun codeOf(failure: Throwable): Any? =
        failure.javaClass.methods
            .firstOrNull { it.name == "getCode" && it.parameterCount == 0 }
            ?.invoke(failure)

    /** What the start-up inventory said, as `name=… reason=…`. */
    private fun inventoryIn(log: String): List<String> =
        Regex("event=datasource\\.metadata_target_conflict (name=\\S+ reason=\\S+) code=$CODE")
            .findAll(log)
            .map { it.groupValues[1] }
            .toList()

    private fun saysNothingSecret(log: String) {
        // Not vacuous: this is a whole start-up, not an empty capture.
        log shouldContain "event=datasource.bootstrap_complete"
        listOf(READER_PASSWORD, CHANGED_PASSWORD, KEY.plaintext).forEach { log shouldNotContain it }
    }

    private fun credentialOf(name: String): String =
        scalar("SELECT encode(credential_encrypted, 'hex') FROM datasources WHERE name = '$name'")

    private fun scalar(query: String): String =
        DriverManager.getConnection(metadata.jdbcUrl, metadata.username, metadata.password).use { connection ->
            connection.createStatement().executeQuery(query).use { rows ->
                check(rows.next()) { query }
                rows.getString(1)
            }
        }

    private fun sql(
        database: SharedE2e.SharedPostgresRef,
        vararg statements: String,
    ) = DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { connection ->
        connection.createStatement().use { statement -> statements.forEach(statement::execute) }
    }

    private companion object {
        const val CODE = "datasource.validation.metadata_target_forbidden"

        const val OLD_TARGET = "old-metadata"
        const val OLD_LOGIN = "old-login"
        const val BUSINESS = "business"
        const val MOVED_MATCHING = "moved-matching"
        const val MOVED_CHANGED = "moved-changed"

        const val READER = "metadata_target_reader"
        const val READER_PASSWORD = "reader-pw-5c1f"
        const val CHANGED_PASSWORD = "changed-pw-77ae"
        const val UNREADABLE_CREDENTIAL = "78"

        const val WORKSPACE = "defa0000-0000-0000-0000-000000000001"
        const val ADMIN = "ad000000-0000-0000-0000-000000001236"
        const val KEY_USER = "ad000000-0000-0000-0000-000000001237"
        const val ADMIN_EMAIL = "metadata-target-admin@e2e.test"

        val KEY = E2eAuth.generateKey("metadata-target")
        val JWT_SECRET = E2eSession.newSecret()
        val ENCRYPTION_KEY = E2eSession.newSecret()
    }
}
