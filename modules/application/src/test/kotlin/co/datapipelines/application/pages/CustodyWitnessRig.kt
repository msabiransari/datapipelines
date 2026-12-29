package co.datapipelines.application.pages

import co.datapipelines.application.TestRepoFiles
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCustodyWriter
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

internal enum class CustodyBackend { DIRECTORY, POSTGRES }

/** The witness schema, its extension and the three separate logins of one PostgreSQL installation. */
internal class CustodyPostgres(
    val base: String,
    val extension: String,
    val owner: String,
    val runtime: String,
    val operator: String,
    private val password: String,
) {
    fun <T> connect(
        login: String,
        block: (Connection) -> T,
    ): T = DriverManager.getConnection(server.jdbcUrl, login, if (login == server.username) server.password else password).use(block)

    fun <T> asOwner(block: (Connection) -> T): T = connect(owner, block)

    fun execute(
        login: String,
        sql: String,
    ) = connect(login) { db -> db.createStatement().use { it.execute(sql) } }

    fun count(
        table: String,
        where: String = "true",
    ): Long = checkNotNull(admin.queryForObject("""SELECT count(*) FROM "$extension".$table WHERE $where""", Long::class.java))

    companion object {
        val server: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine")
                .withCommand("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on", "-c", "full_page_writes=on")
                .apply { start() }
        }
        val admin: JdbcTemplate by lazy {
            JdbcTemplate(DriverManagerDataSource(server.jdbcUrl, server.username, server.password))
        }
    }
}

/** One enrolled installation with custody-v1 installed on the chosen backend, opened separately as custodian and runtime. */
internal class CustodyWitnessRig(
    backend: CustodyBackend,
    work: Path,
) : AutoCloseable {
    val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    val custody: WorkspaceAuthority
    val runtime: WorkspaceAuthority
    val writer: WitnessCustodyWriter
    val port: WitnessReconciliationPort
    private val replay: ((WitnessEntry) -> Unit) -> WitnessHead
    private val postgres: CustodyPostgres?
    val pg: CustodyPostgres get() = checkNotNull(postgres) { "This installation has a directory witness" }

    init {
        if (backend == CustodyBackend.DIRECTORY) {
            val root = Files.createTempDirectory(work, "custody-")
            Files.createFile(root.resolve("writer.lock"))
            val base = DirectoryWitness(root, identity)
            val extension = DirectoryCustodyExtension(root, identity)
            extension.writeCutoverOnce(base.provision(1L, ENROLLMENT))
            custody = WorkspaceAuthority(base)
            runtime = custody
            writer = extension
            port = extension
            replay = base::replay
            postgres = null
        } else {
            val schema = bootstrap()
            val custodian = pin(schema, schema.operator, custodian = true)
            val serving = pin(schema, schema.runtime, custodian = false)
            val base = PostgresWitness(source(schema.operator), custodian)
            base.provision(1L, ENROLLMENT)
            install(schema)
            custody = WorkspaceAuthority(base)
            runtime = WorkspaceAuthority(PostgresWitness(source(schema.runtime), serving))
            writer = PostgresCustodyExtension(source(schema.operator), custodian)
            port = PostgresCustodyExtension(source(schema.runtime), serving)
            replay = base::replay
            postgres = schema
        }
    }

    fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    fun held(workspace: UUID): WorkspacePrefix = custody.close(custody.join(custody.observe(scope(workspace))))

    /** Records the custodian's report for the current hold of [workspace] at the selected head. */
    fun report(
        workspace: UUID,
        evidence: UUID = UUID.randomUUID(),
        manifest: String = "a".repeat(DIGEST_LENGTH),
    ): UUID {
        val held = custody.observe(scope(workspace))
        return writer.recordReport(
            RecordReportRequest(
                expectedHead = held.deployment,
                evidenceId = evidence,
                workspaceId = workspace,
                holdGeneration = checkNotNull(held.holdGeneration),
                holdPosition = checkNotNull(held.position),
                markers = checkNotNull(held.markers),
                participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
                manifestDigest = manifest,
            ),
        )
    }

    /** Raw committed RELEASE frames, counted from the journal itself and not from a folded workspace state. */
    fun releases(): Int {
        var count = 0
        replay { if (it.kind == WitnessKind.RELEASE) count++ }
        return count
    }

    fun head(): WitnessHead = replay { }

    override fun close() {
        val schema = postgres ?: return
        val admin = CustodyPostgres.admin
        admin.execute("""DROP SCHEMA IF EXISTS "${schema.extension}" CASCADE""")
        admin.execute("""DROP SCHEMA IF EXISTS "${schema.base}" CASCADE""")
        listOf(schema.runtime, schema.operator, schema.owner).forEach { role ->
            admin.execute("""DROP OWNED BY "$role" CASCADE""")
            admin.execute("""DROP ROLE "$role"""")
        }
    }

    private fun bootstrap(): CustodyPostgres {
        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(SUFFIX_LENGTH)
        val schema = CustodyPostgres("cr_$suffix", "cr_${suffix}_custody_v1", "cr_o_$suffix", "cr_r_$suffix", "cr_c_$suffix", PASSWORD)
        val admin = CustodyPostgres.admin
        listOf(schema.owner, schema.runtime, schema.operator).forEach { role ->
            admin.execute("""CREATE ROLE "$role" LOGIN PASSWORD '$PASSWORD'""")
        }
        admin.execute("""GRANT CREATE ON DATABASE "${CustodyPostgres.server.databaseName}" TO "${schema.owner}"""")
        schema.execute(
            schema.owner,
            TestRepoFiles
                .read("$RESOURCES/v1/bootstrap.sql")
                .replace("\${witnessSchema}", schema.base)
                .replace("\${witnessRuntime}", schema.runtime)
                .replace("\${witnessOperator}", schema.operator)
                .replace("\${installation}", identity.installation.toString())
                .replace("\${witness}", identity.witness.toString()),
        )
        return schema
    }

    private fun install(schema: CustodyPostgres) =
        schema.asOwner { db ->
            db.autoCommit = false
            db.createStatement().use {
                it.execute(TestRepoFiles.read("$RESOURCES/custody-v1/install.sql"))
                it.execute(TestRepoFiles.read("$RESOURCES/custody-v1/verify.sql"))
            }
            db.commit()
        }

    private fun source(login: String) = DriverManagerDataSource(CustodyPostgres.server.jdbcUrl, login, PASSWORD)

    private fun pin(
        schema: CustodyPostgres,
        login: String,
        custodian: Boolean,
    ): PrimaryWitnessPin {
        val server = CustodyPostgres.server
        val system =
            checkNotNull(
                CustodyPostgres.admin.queryForObject(
                    "SELECT system_identifier::text FROM pg_catalog.pg_control_system()",
                    String::class.java,
                ),
            )
        val location = WitnessLocation.Postgres(server.host, server.firstMappedPort, server.databaseName, schema.base)
        return PrimaryWitnessPin(identity, location, system, login, custodian, setOf(OTHER_SYSTEM))
    }

    private companion object {
        const val RESOURCES = "modules/pages-store/src/main/resources/witness"
        const val PASSWORD = "custody-rig"
        const val OTHER_SYSTEM = "9999999999999999999"
        const val DIGEST_LENGTH = 64
        const val SUFFIX_LENGTH = 12
        val ENROLLMENT = "enrolled".toByteArray()
    }
}
