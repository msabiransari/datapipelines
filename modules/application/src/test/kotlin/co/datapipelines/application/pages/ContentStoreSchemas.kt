package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID

internal data class ProvisionedStore(
    val tuple: BindingTuple,
    val reader: StoreLogin,
    val writer: StoreLogin,
)

/** Content stores installed from the shipped SQL for one test, each with its own schema and logins. */
internal class ContentStoreSchemas {
    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()

    fun provision(
        installation: UUID,
        tag: String,
    ): ProvisionedStore {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val migPass = "mig_$suffix"
        val rdrPass = "rdr_$suffix"
        val wtrPass = "wtr_$suffix"
        val workspaceId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        createdSchemas.add(schema)
        createdRoles.addAll(listOf(reader, writer, migrator))

        val admin = SharedPostgres.ownerJdbc
        val dbName = SharedPostgres.postgres.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD '$migPass'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD '$rdrPass'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD '$wtrPass'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")

        val rawSql = TestRepoFiles.read("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray(Charsets.UTF_8)))
        val rendered =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", checksum)
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, migrator, migPass).use { conn ->
            conn.createStatement().use { it.execute(rendered) }
        }

        val sysId =
            checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val server = WitnessLocation.Postgres(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort, dbName, schema)
        val tuple = BindingTuple(installation, workspaceId, bindingId, PhysicalTarget(server, sysId))
        return ProvisionedStore(tuple, StoreLogin(reader, rdrPass.toCharArray()), StoreLogin(writer, wtrPass.toCharArray()))
    }

    /** A further role of the test, dropped with the stores. */
    fun role(name: String) {
        createdRoles.add(name)
    }

    fun drop() {
        val admin = SharedPostgres.ownerJdbc
        createdSchemas.asReversed().forEach { schema ->
            runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$schema" CASCADE""") }
        }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
        createdSchemas.clear()
        createdRoles.clear()
    }
}
