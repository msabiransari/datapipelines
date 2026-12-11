package co.datapipelines.datasources

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The metadata-target rule at every place this module opens a connection (#1236, datasources.md §5.9), against the
 * real stored rows.
 *
 * The "metadata database" here is a listening socket that counts who knocks, so "no connection was opened" is an
 * observation and not an inference. Each refusal is paired with [unguarded]: the same row through the same path with
 * no policy, which must knock — otherwise a path that never connects would pass for a guarded one.
 */
class MetadataTargetGuardIntegrationTest {
    private val jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
    private val repository = DatasourceRepository(jdbc)
    private val encryptor = testEncryptor()
    private val knocks = AtomicInteger()
    private val metadata = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val policy = MetadataTargetPolicy.of(url("datapipelines"), setOf("dp_runtime", "dp_migrator"))
    private val opened = mutableListOf<DefaultDatasourceRegistry>()
    private lateinit var actor: UUID

    @BeforeEach
    fun setUp() {
        SharedPostgres.ownerJdbc.execute("TRUNCATE datasources, users CASCADE")
        actor =
            checkNotNull(
                jdbc.queryForObject(
                    "INSERT INTO users (email, display_name, provider, provider_subject) VALUES ('m@t', 'M', 'test', 'm') RETURNING id",
                    emptyMap<String, Any>(),
                    UUID::class.java,
                ),
            )
        // Accepts and hangs up: enough to be counted, and quick for the client to fail on.
        thread(isDaemon = true) {
            while (!metadata.isClosed) {
                runCatching { metadata.accept().use { knocks.incrementAndGet() } }
            }
        }
    }

    @AfterEach
    fun tearDown() {
        opened.forEach { it.shutdown() }
        metadata.close()
    }

    // ------------------------------------------------------------------ save

    @Test
    fun `create and update are refused at save and store nothing`() {
        val refusedCreate = shouldThrow<DatasourceValidationException> { guarded().save(conflicting("new"), actor) }
        refusedCreate.result.errors.map { it.code } shouldContain DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN
        repository.findByName("new").shouldBeNull()

        val elsewhere = allowed("existing").copy(jdbcUrl = NOWHERE)
        guarded().save(elsewhere, actor)
        shouldThrow<DatasourceValidationException> { guarded().save(conflicting("existing"), actor) }
            .result.errors
            .map { it.code } shouldContain DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN
        checkNotNull(repository.findByName("existing")).jdbcUrl shouldBe NOWHERE
        knocks.get() shouldBe 0
    }

    // ------------------------------------------------------------------ every connection

    @Test
    fun `a stored row is refused at every path that connects, and nothing connects`() {
        listOf(conflicting("by_target"), allowed("by_login").copy(username = "dp_runtime")).forEach { row ->
            store(row)
            PATHS.forEach { (path, connect) ->
                val refused = shouldThrow<MetadataTargetForbiddenException> { connect(guarded(), stored(row.name)) }
                withClue("${row.name} by $path") { refused.code shouldBe DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN }
            }
            repository.findByName(row.name).shouldNotBeNull().lastTest.shouldBeNull()
        }
        knocks.get() shouldBe 0
    }

    @Test
    fun `without the policy each of those paths does connect`() {
        store(conflicting("by_target"))
        PATHS.forEach { (path, connect) ->
            val before = knocks.get()
            runCatching { connect(unguarded(), stored("by_target")) }
            withClue(path) { (knocks.get() - before) shouldBeGreaterThan 0 }
        }
    }

    @Test
    fun `the bootstrap credential check leaves a refused row alone and connects to nothing`() {
        store(conflicting("by_target"))
        val before = credential("by_target")

        listOf(SECRET, "changed-in-the-file").forEach { fileCredential ->
            guarded().resyncBootstrapCredential("by_target", fileCredential) shouldBe CredentialResync.METADATA_TARGET_FORBIDDEN
        }

        credential("by_target") shouldBe before
        knocks.get() shouldBe 0
        unguarded().resyncBootstrapCredential("by_target", "changed-in-the-file")
        knocks.get() shouldBeGreaterThan 0
    }

    // ------------------------------------------------------------------ the inventory

    @Test
    fun `the inventory names each refused row with its reason, escaped, and opens none`() {
        store(conflicting("by_target"))
        store(allowed("by_login").copy(username = "dp_migrator"))
        store(allowed("fine"))
        SharedPostgres.ownerJdbc.execute("UPDATE datasources SET name = E'by\\ntarget' WHERE name = 'by_target'")

        guarded().metadataTargetConflicts() shouldContainExactlyInAnyOrder
            listOf(
                MetadataTargetConflict("by\\u000atarget", MetadataTargetReason.TARGET),
                MetadataTargetConflict("by_login", MetadataTargetReason.LOGIN),
            )
        knocks.get() shouldBe 0
    }

    // ------------------------------------------------------------------ the positive control

    @Test
    fun `a separate database on the same server under its own login saves, tests and queries`() {
        val server = SharedPostgres.postgres
        SharedPostgres.ownerJdbc.execute("DROP DATABASE IF EXISTS guard_business WITH (FORCE)")
        SharedPostgres.ownerJdbc.execute("CREATE DATABASE guard_business")
        val address = "jdbc:postgresql://${server.host}:${server.firstMappedPort}"
        val logins = setOf(MetadataLogins.RUNTIME, MetadataLogins.MIGRATOR)
        val registry = registry(MetadataTargetPolicy.of("$address/${server.databaseName}", logins))
        val business = allowed("business").copy(jdbcUrl = "$address/guard_business", username = server.username, secret = server.password)

        shouldThrow<DatasourceValidationException> { registry.save(business.copy(jdbcUrl = "$address/${server.databaseName}"), actor) }
        registry.save(business, actor)

        checkNotNull(registry.testConnection("business")).connected shouldBe true
        ConnectionLease.lease(registry, stored("business")) { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT current_database()").use { rows ->
                    rows.next()
                    rows.getString(1)
                }
            }
        } shouldBe "guard_business"
    }

    // ------------------------------------------------------------------ helpers

    private fun url(database: String) = "jdbc:postgresql://localhost:${metadata.localPort}/$database"

    private fun conflicting(name: String) = row(name, url("datapipelines"))

    private fun allowed(name: String) = row(name, url("business"))

    private fun row(
        name: String,
        jdbcUrl: String,
    ) = Fixtures
        .postgres(
            name = name,
            jdbcUrl = jdbcUrl,
            properties = DatasourceProperties(hikari = mapOf("connectionTimeout" to POOL_TIMEOUT_MS)),
        ).copy(username = "business", secret = SECRET)

    /** A row that predates the rule: saved as an ordinary one, then repointed in the table, where no save-time check looks. */
    private fun store(datasource: Datasource) {
        unguarded().save(datasource.copy(jdbcUrl = NOWHERE, username = "business"), actor)
        SharedPostgres.ownerJdbc.update(
            "UPDATE datasources SET jdbc_url = ?, username = ? WHERE name = ?",
            datasource.jdbcUrl,
            datasource.username,
            datasource.name,
        )
    }

    private fun stored(name: String): Datasource = checkNotNull(repository.findByName(name)).toDatasource()

    private fun guarded() = registry(policy)

    private fun unguarded() = registry(MetadataTargetPolicy.NONE)

    private fun registry(policy: MetadataTargetPolicy) =
        DefaultDatasourceRegistry(
            repository,
            encryptor,
            validator = DatasourceValidator(metadataTargets = policy),
            metadataTargets = policy,
        ).also { opened += it }

    private fun credential(name: String): String? =
        jdbc.queryForObject(
            "SELECT encode(credential_encrypted, 'hex') || updated_at FROM datasources WHERE name = :n",
            mapOf("n" to name),
            String::class.java,
        )

    private companion object {
        const val BACKLOG = 50
        const val SECRET = "stored-secret"

        /** Nothing listens here, so a save's own test pool build cannot be mistaken for a knock. */
        const val NOWHERE = "jdbc:postgresql://localhost:1/business"

        /** HikariCP's own minimum: a refused knock fails the lease in a quarter of a second. */
        const val POOL_TIMEOUT_MS = 250

        /** Every way this module opens a connection to a stored row. */
        val PATHS: List<Pair<String, (DefaultDatasourceRegistry, Datasource) -> Any?>> =
            listOf(
                "the connection test" to { registry, row -> registry.testConnection(row.name) },
                "the pool itself" to { registry, row -> registry.poolFor(row).leaseConnection().close() },
                "an ordinary lease" to { registry, row -> ConnectionLease.lease(registry, row) { it.isValid(1) } },
                "a read-only lease" to { registry, row ->
                    ReadOnlyStatementLease(registry).open(row, "SELECT 1", emptyList(), 1, 1).close()
                },
            )
    }
}
