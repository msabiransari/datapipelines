package co.datapipelines.pages.store

import co.datapipelines.pages.witness.CustodyFile
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/** Only the administrator connection supplies the cluster identifier and role OID. */
internal class ReaderCustody(
    enrollment: Path,
    server: WitnessLocation.Postgres,
    systemIdentifier: String,
    login: String,
) {
    private val file = enrollment.resolveSibling("${enrollment.fileName}.metadata-reader.json")
    private val identity =
        mapOf(
            "host" to server.host,
            "port" to server.port.toLong(),
            "database" to server.database,
            "schema" to server.schema,
            "system_identifier" to systemIdentifier,
            "login" to login,
        )

    init {
        require(systemIdentifier.toULongOrNull()?.toString() == systemIdentifier && systemIdentifier != "0")
        require(login.isNotBlank())
    }

    /** Caller holds the installation lock. A committed CREATE without a completed record needs operator reconciliation. */
    fun provision(
        observedRole: Long?,
        createAndVerify: () -> Long,
        verifyAndRotate: (Long) -> Unit,
    ) {
        val previous = if (Files.notExists(file, NOFOLLOW_LINKS)) null else read()
        if (observedRole != null) {
            val record = checkNotNull(previous)
            val creation = UUID.fromString(record["creation"] as String)
            check(record == identity + mapOf("creation" to creation.toString(), "role_oid" to observedRole))
            verifyAndRotate(observedRole)
            return
        }
        val intent =
            if (previous == null) {
                val pending = identity + mapOf("creation" to UUID.randomUUID().toString(), "role_oid" to null)
                CustodyFile.publish(file, WitnessCoordinates.encode(pending)) { check(Files.notExists(file, NOFOLLOW_LINKS)) }
                pending
            } else {
                val creation = UUID.fromString(previous["creation"] as String)
                check(previous == identity + mapOf("creation" to creation.toString(), "role_oid" to null))
                previous
            }
        val oid = createAndVerify()
        check(oid > 0)
        val completed = WitnessCoordinates.encode(intent + ("role_oid" to oid))
        CustodyFile.publish(file, completed) { check(read() == intent) }
    }

    private fun read(): Map<String, Any?> {
        require(file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(RECORD_LIMIT + 1) }
        require(bytes.size <= RECORD_LIMIT)
        return WitnessCoordinates.document(bytes)
    }

    private companion object {
        const val RECORD_LIMIT = 4096
    }
}
