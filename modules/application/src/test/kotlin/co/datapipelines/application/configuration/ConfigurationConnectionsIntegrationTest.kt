package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.BoundedConfigurationStore
import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.application.configurationstore.ConfigurationProcess
import co.datapipelines.application.configurationstore.ConfigurationTimings
import co.datapipelines.application.configurationstore.ConfigurationWorkBudget
import co.datapipelines.application.configurationstore.MetadataConfigurationObservations
import co.datapipelines.application.configurationstore.MetadataConfigurationStatus
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.postgresql.core.PGStream
import org.postgresql.ds.PGSimpleDataSource
import org.postgresql.jdbc.PgConnection
import org.springframework.dao.CannotAcquireLockException
import org.springframework.dao.DataAccessException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.CannotCreateTransactionException
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.sql.DataSource

/** The connections of the refresh beside a metadata pool that lets its own callers wait longer than one refresh may take. */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class ConfigurationConnectionsIntegrationTest {
    private val fixture = CommandFixture(CommandTables())
    private val build = fixture.build().start()
    private val head = fixture.head()
    private val metadata = metadataPool()
    private val loginTimeout = DriverManager.getLoginTimeout()
    private val connections = ConfigurationConnections.over(metadata)
    private val store = BoundedConfigurationStore(connections.dataSource, connections.transactions)
    private val observations =
        MetadataConfigurationObservations(
            connections.dataSource,
            connections.transactions,
            ConfigurationProcess("instance-a", "1.0.0"),
            ConfigurationTimings(Duration.ofSeconds(30), Duration.ofSeconds(600)),
        )
    private val status = MetadataConfigurationStatus(connections.dataSource, connections.transactions)
    private val boot = ConfigurationBoot(FIRST, UUID.fromString("00000000-0000-4000-9000-000000000001"))
    private val good = mapOf(DAYS to SettingReading(SettingReading.Result.READ, num(14)))

    @AfterEach
    fun close() {
        connections.close()
        metadata.close()
    }

    @Test
    fun `without a free connection the read, the report, the cleanup and the status each end within the budget`() {
        observations.register(boot, emptyMap()) shouldBe ObservationOutcome.RECORDED
        observations.report(boot, 2, head) { good } shouldBe ObservationOutcome.RECORDED
        SharedPostgres.ownerJdbc.update(EXPIRED_COPY, UUID.fromString("00000000-0000-4000-9000-000000000009"))
        val before = rows()
        val works =
            mapOf<String, () -> Any?>(
                "read" to { store.withLockedState { it.readState()?.head?.id } },
                "report" to { observations.report(boot, 3, head) { good } },
                "prune" to { observations.prune(FIRST) },
                "status" to { status.read().instances.size },
            )

        val held = everyConnection()
        val ends = works.mapValues { (_, work) -> CompletableFuture.supplyAsync { timed(work) } }.mapValues { it.value.join() }
        for ((name, end) in ends) {
            println("event=configuration.checkout_exhausted work=$name millis=${end.millis}")
            withClue("$name: $end") {
                end.failure shouldBe CannotCreateTransactionException::class
                end.millis shouldBeLessThan LIMIT_MILLIS
            }
        }
        held.forEach(Connection::close)

        withClue("a work that gave up holds no place in the queue and writes nothing later") {
            pool()?.hikariPoolMXBean?.threadsAwaitingConnection shouldBe 0
            everyConnection().forEach(Connection::close)
            rows() shouldBe before
        }
        works.getValue("read")() shouldBe head
        works.getValue("report")() shouldBe ObservationOutcome.RECORDED
        works.getValue("prune")() shouldBe 1
        works.getValue("status")() shouldBe 1
        rows().single().let { it["report_sequence"] to it["health"] } shouldBe (3L to "applied")
    }

    @Test
    fun `the time spent waiting for a connection is taken from the wait for the lock`() {
        val held = everyConnection()
        metadata.connection.use { blocker ->
            blocker.autoCommit = false
            blocker.createStatement().use { it.execute("SELECT 1 FROM public.system_config_state FOR UPDATE") }
            val read = CompletableFuture.supplyAsync { timed { store.withLockedState { it.readState() } } }
            Thread.sleep(WAITED_MILLIS)
            held.forEach(Connection::close)
            val end = read.join()
            withClue(end) {
                // The lock and the statement have the same limit, and either may be the one PostgreSQL reports.
                listOf(CannotAcquireLockException::class, QueryTimeoutException::class) shouldContain end.failure
                end.millis shouldBeGreaterThan WAITED_MILLIS + 1_000
                end.millis shouldBeLessThan LIMIT_MILLIS
            }
            blocker.rollback()
        }
        store.withLockedState { it.readState()?.head?.id } shouldBe head
    }

    @Test
    fun `they are apart from the metadata pool, under its login, and leave its waits alone`() {
        val held = List(METADATA_SIZE) { metadata.connection }
        val took = timed { store.withLockedState { it.readState() } }
        took.failure shouldBe null
        took.millis shouldBeLessThan 1_000L
        held.forEach(Connection::close)

        val name = "SELECT current_user"
        JdbcTemplate(connections.dataSource).queryForObject(name, String::class.java) shouldBe
            JdbcTemplate(metadata).queryForObject(name, String::class.java)
        shouldThrow<DataAccessException> {
            JdbcTemplate(connections.dataSource).execute("DELETE FROM public.system_config_revisions")
        }
        connections.dataSource.connection.use { it.networkTimeout } shouldBe
            ConfigurationWorkBudget.BUDGET.plus(ConfigurationWorkBudget.SOCKET_GRACE).toMillis()
        metadata.connectionTimeout shouldBe METADATA_WAIT_MILLIS
        withClue("the login timeout of the JVM belongs to the other pools") { DriverManager.getLoginTimeout() shouldBe loginTimeout }

        connections.close()
        shouldThrow<CannotCreateTransactionException> { store.withLockedState { it.readState() } }
        metadata.connection.use { it.isValid(1) } shouldBe true
    }

    @Test
    fun `a source without a pool gets the same bounds`() {
        ConfigurationConnections.over(SharedPostgres.dataSource()).use { plain ->
            val held = List(ConfigurationConnections.SIZE) { plain.dataSource.connection }
            val end = timed { BoundedConfigurationStore(plain.dataSource, plain.transactions).withLockedState { it.readState() } }
            end.failure shouldBe CannotCreateTransactionException::class
            end.millis shouldBeLessThan LIMIT_MILLIS
            held.forEach(Connection::close)
        }
    }

    @ParameterizedTest
    @EnumSource(Given::class)
    fun `each pool opens its connections with its own read limit, and the metadata pool keeps what it was given`(given: Given) {
        val plain = SharedPostgres.dataSource()
        given.primary(plain).use { primary ->
            assertPoolOpens(given.name, primary, plain)
        }
    }

    @Test
    fun `a direct pgjdbc datasource keeps its settings beside its refresh pool`() {
        val plain = SharedPostgres.dataSource()
        val primary = pgSource(plain)
        assertPoolOpens("DIRECT", primary, plain)
        primary.socketTimeout shouldBe OPERATOR_SECONDS
    }

    private fun assertPoolOpens(
        form: String,
        primary: DataSource,
        plain: DriverManagerDataSource,
    ) {
        val unstarted = settings(primary)
        ConfigurationConnections.over(primary).use { refresh ->
            refresh.dataSource.connection.use { firstRefresh ->
                withClue("$form refresh opening keeps the unstarted primary settings") { (settings(primary) == unstarted) shouldBe true }
                primary.connection.use { firstPrimary ->
                    // The primary's own Hikari startup sets its datasource login timeout.
                    val started = settings(primary)
                    val ordinary = opened(firstPrimary, plain)
                    val reconciliation = opened(firstRefresh, plain)
                    assertOpen(form, "primary", ordinary, OPERATOR_LIMIT_MILLIS)
                    assertOpen(form, "refresh", reconciliation, REFRESH_LIMIT_MILLIS)
                    assertNextOpens(form, primary, refresh.dataSource, plain, ordinary.pid to reconciliation.pid)
                    withClue("$form later refresh opening keeps the started primary settings") {
                        (settings(primary) == started) shouldBe true
                    }
                }
            }
        }
    }

    private fun assertNextOpens(
        form: String,
        primary: DataSource,
        refresh: DataSource,
        plain: DriverManagerDataSource,
        heldPids: Pair<Int, Int>,
    ) {
        refresh.connection.use { nextRefresh ->
            primary.connection.use { nextPrimary ->
                val ordinary = opened(nextPrimary, plain)
                val reconciliation = opened(nextRefresh, plain)
                (ordinary.pid != heldPids.first && reconciliation.pid != heldPids.second) shouldBe true
                assertOpen(form, "primary-next", ordinary, OPERATOR_LIMIT_MILLIS)
                assertOpen(form, "refresh-next", reconciliation, REFRESH_LIMIT_MILLIS)
            }
        }
    }

    private fun assertOpen(
        form: String,
        pool: String,
        connection: Opened,
        expected: Int,
    ) {
        println(
            "event=configuration.connection_settings form=$form pool=$pool open=${connection.initialMillis}" +
                " checkout=${connection.millis} settings_match=${connection.settingsMatch}",
        )
        assertSoftly {
            withClue("$form $pool physical pgjdbc open timeout") { connection.initialMillis shouldBe expected }
            withClue("$form $pool first checkout timeout") { connection.millis shouldBe expected }
            withClue("$form $pool effective option, login and database") { connection.settingsMatch shouldBe true }
        }
    }

    @Test
    fun `a metadata pool whose connections it cannot bound is refused`() {
        HikariDataSource().apply { dataSourceJNDI = "java:comp/env/jdbc/metadata" }.use { primary ->
            shouldThrow<IllegalStateException> { ConfigurationConnections.over(primary) }
        }
    }

    /** Ways the metadata pool can supply the operator's timeout and credentials. */
    enum class Given {
        PROPERTY,
        URL_OVER_ANOTHER_PROPERTY,
        URL_ALONE,
        CLASS_NAME,
        DATA_SOURCE,
        DATA_SOURCE_POOL_LOGIN,
        ;

        /** A pool that has not started, so that every connection read below is its first. */
        fun primary(plain: DriverManagerDataSource): HikariDataSource {
            val url = observedUrl(plain)
            val inUrl = "$url&socketTimeout=$OPERATOR_SECONDS&ApplicationName=dp+metadata%20%2B%20pool"
            return HikariDataSource().apply {
                when (this@Given) {
                    PROPERTY -> {
                        byUrl(url, plain).also { named(it) }.addDataSourceProperty(SOCKET, "$OPERATOR_SECONDS")
                    }

                    URL_OVER_ANOTHER_PROPERTY -> {
                        byUrl(inUrl, plain).addDataSourceProperty(SOCKET, "30")
                    }

                    URL_ALONE -> {
                        byUrl(inUrl, plain)
                    }

                    CLASS_NAME -> {
                        dataSourceClassName = PGSimpleDataSource::class.java.name
                        mapOf("url" to inUrl, "user" to plain.username, "password" to plain.password)
                            .forEach { (key, value) -> addDataSourceProperty(key, value) }
                    }

                    DATA_SOURCE -> {
                        dataSource = pgSource(plain)
                    }

                    DATA_SOURCE_POOL_LOGIN -> {
                        dataSource =
                            pgSource(plain).apply {
                                user = "unused-datasource-default"
                                password = null
                            }
                        username = plain.username
                        password = plain.password
                    }
                }
                connectionTimeout = METADATA_WAIT_MILLIS
            }
        }

        private fun HikariDataSource.byUrl(
            url: String,
            plain: DriverManagerDataSource,
        ): HikariDataSource =
            apply {
                jdbcUrl = url
                username = plain.username
                password = plain.password
            }

        private fun named(pool: HikariDataSource) = pool.addDataSourceProperty("ApplicationName", NAME)
    }

    /** Compare settings by value and assert only the resulting boolean. */
    private data class Settings(
        val url: String?,
        val properties: Map<Any, Any>?,
        val waitMillis: Long?,
        val suppliedUrl: String?,
        val suppliedUser: String?,
        val suppliedPassword: String?,
    )

    private fun settings(primary: DataSource): Settings {
        val pool = primary as? HikariDataSource
        val supplied = (pool?.dataSource ?: primary) as? PGSimpleDataSource
        return Settings(
            pool?.jdbcUrl,
            pool?.dataSourceProperties?.toMap(),
            pool?.connectionTimeout,
            supplied?.getUrl(),
            supplied?.user,
            supplied?.password,
        )
    }

    /** A connection as it was opened: its read limit, read before anything else, then an option and the login it was given. */
    private data class Opened(
        val pid: Int,
        val initialMillis: Int?,
        val millis: Int,
        val settingsMatch: Boolean,
    )

    private fun opened(
        connection: Connection,
        plain: DriverManagerDataSource,
    ): Opened {
        val millis = connection.networkTimeout
        val pgConnection = connection.unwrap(PgConnection::class.java)
        val stream = ReflectionTestUtils.getField(pgConnection.queryExecutor, "pgStream") as PGStream
        val socket = stream.socket as OpeningSocket
        return connection.createStatement().use { statement ->
            val sql = "SELECT current_setting('application_name'), current_user, current_database()"
            statement.executeQuery(sql).use { row ->
                row.next()
                val settingsMatch =
                    row.getString(1) == NAME && row.getString(2) == plain.username &&
                        row.getString(3) == SharedPostgres.postgres.databaseName
                Opened(pgConnection.getBackendPID(), socket.firstReadTimeout, millis, settingsMatch)
            }
        }
    }

    /**
     * Record the socket limit when pgjdbc first reads the server during startup. The physical connection's own stream
     * identifies the socket even when a Hikari background thread opened it or Docker translated the client port.
     */
    private class OpeningSocket : Socket() {
        var firstReadTimeout: Int? = null
            private set

        override fun getInputStream(): InputStream =
            object : FilterInputStream(super.getInputStream()) {
                override fun read(): Int {
                    record()
                    return super.read()
                }

                override fun read(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    record()
                    return super.read(bytes, offset, length)
                }
            }

        private fun record() {
            if (firstReadTimeout == null) firstReadTimeout = soTimeout
        }
    }

    /** pgjdbc instantiates this factory from the fixture URL. */
    class OpeningSocketFactory : SocketFactory() {
        override fun createSocket(): Socket = OpeningSocket()

        override fun createSocket(
            host: String,
            port: Int,
        ): Socket = error("Expected pgjdbc to connect an unconnected socket")

        override fun createSocket(
            host: InetAddress,
            port: Int,
        ): Socket = error("Expected pgjdbc to connect an unconnected socket")

        override fun createSocket(
            host: String,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = error("Expected pgjdbc to connect an unconnected socket")

        override fun createSocket(
            host: InetAddress,
            port: Int,
            localHost: InetAddress,
            localPort: Int,
        ): Socket = error("Expected pgjdbc to connect an unconnected socket")
    }

    private data class End(
        val millis: Long,
        val failure: Any?,
    )

    private fun timed(work: () -> Any?): End {
        val from = System.nanoTime()
        val failure = runCatching(work).exceptionOrNull()
        return End(Duration.ofNanos(System.nanoTime() - from).toMillis(), failure?.let { it::class })
    }

    /** Every connection of the pool that the works use. */
    private fun everyConnection(): List<Connection> = List(checkNotNull(pool()).maximumPoolSize) { connections.dataSource.connection }

    private fun pool(): HikariDataSource? = connections.dataSource.unwrap(HikariDataSource::class.java)

    private fun rows(): List<Map<String, Any?>> =
        SharedPostgres.ownerJdbc.queryForList("SELECT * FROM public.system_config_instances ORDER BY boot_id").map { row ->
            row.mapValues { (_, value) -> if (value is Number || value == null) value else value.toString() }
        }

    private companion object {
        const val METADATA_SIZE = 2
        const val METADATA_WAIT_MILLIS = 12_000L
        const val WAITED_MILLIS = 2_000L
        const val OPERATOR_SECONDS = 47
        const val OPERATOR_LIMIT_MILLIS = OPERATOR_SECONDS * 1_000
        const val SOCKET = "socketTimeout"
        const val NAME = "dp metadata + pool"
        const val REFRESH_LIMIT_MILLIS = 10_000

        /** The budget and what a loaded machine needs to notice that it is spent. */
        const val LIMIT_MILLIS = 5_500L

        fun observedUrl(plain: DriverManagerDataSource): String {
            val url = checkNotNull(plain.url)
            return url + (if ('?' in url) "&" else "?") + "socketFactory=${OpeningSocketFactory::class.java.name}" +
                "&sslmode=disable&gssEncMode=disable"
        }

        fun pgSource(plain: DriverManagerDataSource): PGSimpleDataSource =
            PGSimpleDataSource().apply {
                setUrl(observedUrl(plain))
                user = plain.username
                password = plain.password
                socketTimeout = OPERATOR_SECONDS
                applicationName = NAME
            }

        /** A registration long past its pruning time. */
        val EXPIRED_COPY =
            """
            INSERT INTO public.system_config_instances
                (generation, boot_id, instance_id, build_id, report_sequence, observations_json, health, reason_code,
                 observed_at, expires_at, prune_at)
            SELECT generation, ?, instance_id, build_id, 1, '{}'::jsonb, 'unknown', 'no_sample',
                   observed_at - interval '2 days', observed_at - interval '1 day', observed_at - interval '1 hour'
            FROM public.system_config_instances
            """.trimIndent()

        /** The metadata pool as the application configures it: the restricted login and a wait longer than the budget. */
        fun metadataPool(): HikariDataSource {
            val plain = SharedPostgres.dataSource()
            return HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = plain.url
                    username = plain.username
                    password = plain.password
                    maximumPoolSize = METADATA_SIZE
                    connectionTimeout = METADATA_WAIT_MILLIS
                },
            )
        }
    }
}
