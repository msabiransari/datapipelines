package co.datapipelines.pages.store

import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Path
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

/** Decode profiles without consulting any credential provider. Keep all operator values out of diagnostics. */
internal class StoreProfile private constructor(
    private val fields: Map<String, Any?>,
) {
    val installation: UUID = UUID.fromString(fields.string("installation_id"))
    val enrollment: Path = mount(fields.string("enrollment_file"))
    val operator = fields.reference("operator_secret_ref")
    val witness = WitnessCoordinates.protectedTarget(fields.obj("witness_target"))
    val metadata = MetadataEndpoint(fields.obj("metadata_target"))
    val targets = fields.entries("targets").mapValues { (_, target) -> StoreEndpoint(requireNotNull(target as? Map<*, *>)) }

    init {
        require(installation.toString() == fields["installation_id"])
        fields.closed(REQUIRED, OPTIONAL)
        if ("archive_target" in fields) {
            checkArchive(fields.obj("archive_target"))
        }
        fields.optionalReference("backup_signer_ref")
        if ("backup_key_id" in fields) fields.string("backup_key_id")
        fields.entries("backup_verification_keys").forEach { (_, encoded) -> verifyKey(encoded) }
        val primary = witness.location
        if (primary is WitnessLocation.Directory) require(!enrollment.startsWith(primary.path))
    }

    fun encode(): ByteArray = WitnessCoordinates.encode(fields)

    private fun checkArchive(target: Map<*, *>) {
        when (target["kind"]) {
            "directory" -> {
                val location = WitnessCoordinates.location(target) as WitnessLocation.Directory
                require(!enrollment.startsWith(location.path))
                val main = witness.location
                if (main is WitnessLocation.Directory) {
                    require(!main.path.startsWith(location.path) && !location.path.startsWith(main.path))
                }
            }

            "object" -> {
                target.closed(setOf("kind", "endpoint", "bucket", "prefix", "credential_ref"))
                val endpoint = java.net.URI(target.string("endpoint"))
                require(endpoint.scheme == "https" && endpoint.host != null && endpoint.userInfo == null)
                require(endpoint.rawQuery == null && endpoint.rawFragment == null)
                target.string("bucket")
                target.string("prefix")
                target.reference("credential_ref")
            }

            else -> {
                throw IllegalArgumentException("Invalid archive target")
            }
        }
    }

    private fun verifyKey(encoded: Any?) {
        val bytes = Base64.getDecoder().decode(requireNotNull(encoded as? String))
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(bytes))
        require(bytes.contentEquals(key.encoded) && Base64.getEncoder().encodeToString(bytes) == encoded)
    }

    companion object {
        private val REQUIRED =
            setOf("installation_id", "enrollment_file", "operator_secret_ref", "witness_target", "metadata_target")
        private val OPTIONAL =
            setOf("targets", "archive_target", "backup_signer_ref", "backup_key_id", "backup_verification_keys")

        fun decode(input: ByteArray): StoreProfile = StoreProfile(WitnessCoordinates.document(input))
    }
}

/** The enrollment reader has no fallback to the operator's metadata login. */
internal class MetadataEndpoint(
    raw: Map<*, *>,
) {
    val database = raw.server()
    val operator = raw.reference("credential_ref")
    val reader = raw.optionalReference("reader_credential_ref")
    val replication = raw.optionalReference("replication_secret_ref")

    init {
        raw.closed(SERVER + "credential_ref", setOf("reader_credential_ref", "replication_secret_ref"))
        require(reader != operator)
    }
}

/** A missing settlement choice is distinct from provisioning the v1 package. */
internal class StoreEndpoint(
    raw: Map<*, *>,
) {
    val database = raw.server()
    val reader = raw.string("reader_role")
    val writer = raw.string("writer_role")
    val readerRef = raw.optionalReference("reader_secret_ref")
    val writerRef = raw.optionalReference("writer_secret_ref")
    val replication = raw.optionalReference("replication_secret_ref")
    val settlement = raw["settlement_version"]
    val selection: SettlementPackage get() = if (settlement == 1L) SettlementPackage.V1 else SettlementPackage.ORDINARY

    init {
        raw.closed(SERVER + setOf("reader_role", "writer_role"), STORE_OPTIONAL)
        require(reader != writer)
        require(readerRef == null || readerRef != writerRef)
        require("settlement_version" !in raw || settlement == 1L)
    }
}

private const val MAX_PORT = 65_535
private val SERVER = setOf("host", "port", "database", "schema")
private val STORE_OPTIONAL = setOf("reader_secret_ref", "writer_secret_ref", "replication_secret_ref", "settlement_version")
private val SECRET = Regex("[A-Za-z0-9_-]+")

private fun Map<*, *>.server(): WitnessLocation.Postgres =
    WitnessLocation.Postgres(
        string("host"),
        requireNotNull(this["port"] as? Long).also { require(it in 1..MAX_PORT) }.toInt(),
        string("database"),
        string("schema"),
    )

private fun Map<*, *>.obj(key: String): Map<*, *> = requireNotNull(this[key] as? Map<*, *>)

private fun Map<*, *>.entries(key: String): Map<String, Any?> =
    if (key in this) {
        obj(key).entries.associate { (name, value) -> requireNotNull(name as? String).also { require(it.isNotBlank()) } to value }
    } else {
        emptyMap()
    }

private fun Map<*, *>.string(key: String): String = requireNotNull(this[key] as? String).also { require(it.isNotBlank()) }

private fun Map<*, *>.reference(key: String): String = string(key).also { require(SECRET.matches(it)) }

private fun Map<*, *>.optionalReference(key: String): String? = if (key in this) reference(key) else null

private fun Map<*, *>.closed(
    required: Set<String>,
    optional: Set<String> = emptySet(),
) {
    require(keys.containsAll(required) && keys.all { it in required || it in optional })
}

private fun mount(raw: String): Path = Path.of(raw).also { require(it.isAbsolute && it == it.normalize() && it.toString() == raw) }
