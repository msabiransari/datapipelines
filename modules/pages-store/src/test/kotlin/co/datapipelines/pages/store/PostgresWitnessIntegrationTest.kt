package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.postgresql.ds.PGSimpleDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PostgresWitnessIntegrationTest {
    private val installation = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val runtime = "pages_runtime_test"
    private val operator = "pages_operator_test"
    private val owner = "pages_deployer_test"
    private val credentials = UUID.randomUUID().toString()
    private val schema = "pages_fixture"

    @Test
    fun `a restarted primary operator keeps the same closed reconstruction generation and denies a stale writer`() {
        PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on")
            .use { server ->
                server.start()
                val identity = provision(server)
                val control = open(server, identity, operator)
                val initial = control.provision(1L, byteArrayOf(1))
                val scope = ContinuityScope(initial.identity.installation, UUID.randomUUID())
                val authority = WorkspaceAuthority(open(server, identity, runtime))
                val prior = authority.join(authority.observe(scope)).deployment
                shouldThrow<IllegalStateException> {
                    WitnessReconstruction(control).rebuild(prior, 2L, operator) { error("interrupted") }
                }
                val peer = open(server, identity, runtime)
                val hold = WorkspaceAuthority(peer).observe(scope)
                hold.state shouldBe WorkspacePrefix.State.HELD
                hold.deployment.fence shouldBe 2L
                val stale = shouldThrow<SQLException> { peer.advance(prior, 1L, WitnessKind.RESERVE, byteArrayOf(1)) }
                stale.sqlState shouldBe "55000"
                val recovered = WitnessReconstruction(open(server, identity, operator)).rebuild(hold.deployment, 2L, operator)
                recovered.original shouldBe prior
                recovered.generation shouldBe hold.holdGeneration
                recovered.held shouldBe setOf(scope.workspaceId)
                WitnessReconstruction(control).rebuild(recovered.committed, 2L, operator) shouldBe recovered
                val observed = WorkspaceAuthority(open(server, identity, runtime)).observe(scope)
                observed.state shouldBe WorkspacePrefix.State.HELD
                observed.deployment shouldBe recovered.committed
            }
    }

    @Test
    fun `a pinned primary serializes peers and only the operator may retire a witness`() {
        PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on")
            .use { server ->
                server.start()
                val identity = provision(server)
                val control = open(server, identity, operator)
                val first = open(server, identity, runtime)
                val second = open(server, identity, runtime)
                val evidence = "fixture".toByteArray()
                shouldThrow<IllegalStateException> { control.read() }
                control.enrollmentHead() shouldBe null
                shouldThrow<SQLException> { first.provision(1, evidence) }.sqlState shouldBe "42501"
                val initial = control.provision(1, evidence)
                control.enrollmentHead()?.head shouldBe initial
                first.read().head shouldBe initial
                shouldThrow<SQLException> { second.provision(1, evidence) }.sqlState shouldBe "42501"
                shouldThrow<SQLException> { first.advance(initial, 2, WitnessKind.RETIRE, evidence) }.sqlState shouldBe "42501"
                val one = race(first, second)
                one.sequence shouldBe 1L
                second.read().head shouldBe one
                val done = second.advance(one, 1, WitnessKind.SETTLE, evidence)
                control.read().head shouldBe done
                val replayed = mutableListOf<String>()
                first.replay { replayed.add(it.head.digest) } shouldBe done
                replayed shouldBe listOf(done.digest, one.digest, initial.digest)
                shouldThrow<IllegalStateException> { open(server, "42", operator).read() }
                val stopped = control.advance(done, 2, WitnessKind.RETIRE, evidence)
                first.read().head shouldBe stopped
                shouldThrow<SQLException> { second.advance(stopped, 2, WitnessKind.RESERVE, evidence) }.sqlState shouldBe "55000"
                refused(server)
                first.read().head shouldBe stopped
                val prefix = mutableListOf<Long>()
                control.replay { prefix.add(it.head.sequence) } shouldBe stopped
                prefix shouldBe listOf(3L, 2L, 1L, 0L)
            }
    }

    /**
     * Original line 459, PostgreSQL backend: a shared restore holds a joined site-less workspace and a never-joined one
     * under one generation, the never-joined one with no participant entry, and neither can join or reserve while held.
     */
    @Test
    fun `a shared restore holds a never-joined workspace beside a joined site-less one`() {
        PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "fsync=on", "-c", "full_page_writes=on", "-c", "synchronous_commit=on")
            .use { server ->
                server.start()
                val identity = provision(server)
                open(server, identity, operator).provision(1L, byteArrayOf(1))
                val authority = WorkspaceAuthority(open(server, identity, runtime))
                val joined = ContinuityScope(installation.installation, UUID.randomUUID())
                val virgin = ContinuityScope(installation.installation, UUID.randomUUID())
                val prior = authority.join(authority.observe(joined)).deployment
                authority.observe(virgin).state shouldBe WorkspacePrefix.State.UNUSED
                val receipt = WitnessReconstruction(open(server, identity, operator)).rebuild(prior, 2L, operator)
                receipt.held shouldBe setOf(joined.workspaceId)
                for (scope in listOf(joined, virgin)) {
                    val held = WorkspaceAuthority(open(server, identity, runtime)).observe(scope)
                    held.state shouldBe WorkspacePrefix.State.HELD
                    held.holdGeneration shouldBe receipt.generation
                    held.deployment shouldBe receipt.committed
                }
                authority.observe(virgin).joined shouldBe false
                shouldThrow<IllegalStateException> { authority.join(authority.observe(virgin)) }
                open(server, identity, runtime).read().head shouldBe receipt.committed
            }
    }

    private fun race(
        left: PostgresWitness,
        right: PostgresWitness,
    ): co.datapipelines.pages.witness.WitnessHead {
        val ready = CyclicBarrier(2)
        val results =
            Executors.newFixedThreadPool(2).use { pool ->
                val futures =
                    listOf(left, right).mapIndexed { index, peer ->
                        pool.submit(
                            Callable {
                                val current = peer.read().head
                                ready.await(10, TimeUnit.SECONDS)
                                runCatching { peer.advance(current, 1, WitnessKind.RESERVE, "effect-$index".toByteArray()) }
                            },
                        )
                    }
                futures.map { it.get(20, TimeUnit.SECONDS) }
            }
        val lost = results.single { it.isFailure }.exceptionOrNull()
        (lost as SQLException).sqlState shouldBe "55000"
        return results.single { it.isSuccess }.getOrThrow()
    }

    private fun open(
        server: PostgreSQLContainer,
        systemId: String,
        login: String,
    ): PostgresWitness {
        val target = WitnessLocation.Postgres(server.host, server.firstMappedPort, server.databaseName, schema)
        val pin = PrimaryWitnessPin(installation, target, systemId, login, login == operator, setOf("123"))
        return PostgresWitness(login(server, login), pin)
    }

    private fun login(
        server: PostgreSQLContainer,
        name: String,
    ): PGSimpleDataSource =
        PGSimpleDataSource().apply {
            setURL(server.jdbcUrl)
            user = name
            password = if (name == server.username) server.password else credentials
        }

    private fun provision(server: PostgreSQLContainer): String =
        login(server, server.username).connection.use { db ->
            db.createStatement().use { sql ->
                sql.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
                listOf(runtime, operator, owner).forEach { role ->
                    sql.execute("CREATE ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '$credentials'")
                }
                sql.execute("GRANT CREATE ON DATABASE \"${server.databaseName}\" TO $owner")
                sql.execute("GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO $owner")
                install(server)
                sql.executeQuery("SELECT system_identifier FROM pg_control_system()").use { rows ->
                    check(rows.next())
                    rows.getString(1)
                }
            }
        }

    private fun install(server: PostgreSQLContainer) {
        val bootstrap = checkNotNull(javaClass.getResourceAsStream("/witness/v1/bootstrap.sql")).use { it.readBytes().decodeToString() }
        val bindings =
            mapOf(
                "witnessSchema" to schema,
                "witnessRuntime" to runtime,
                "witnessOperator" to operator,
                "installation" to installation.installation.toString(),
                "witness" to installation.witness.toString(),
            )
        val script = bindings.entries.fold(bootstrap) { sql, (key, value) -> sql.replace("\${$key}", value) }
        login(server, owner).connection.use { db -> db.createStatement().use { it.execute(script) } }
    }

    private fun refused(server: PostgreSQLContainer) {
        val denied =
            listOf(
                "UPDATE $schema.head SET digest = NULL",
                "DELETE FROM $schema.journal",
                "INSERT INTO $schema.journal DEFAULT VALUES",
                "TRUNCATE $schema.journal CASCADE",
                "CREATE TABLE $schema.unchecked (id int)",
                "SET ROLE $owner",
                "SET ROLE $operator",
                "SELECT $schema.normal_transition(NULL,NULL,NULL,0,6,'x')",
            )
        login(server, runtime).connection.use { db ->
            denied.forEach { command ->
                shouldThrow<SQLException> { db.createStatement().use { it.execute(command) } }.sqlState shouldBe "42501"
            }
        }
    }
}
