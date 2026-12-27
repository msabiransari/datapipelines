package co.datapipelines.pages.witness

import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.typesystem.body.StructuredBodyLimits
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import java.nio.file.Path

/** Credential-free coordinates are safe to carry across the registry boundary. */
sealed interface WitnessLocation {
    data class Directory(
        val path: Path,
    ) : WitnessLocation {
        init {
            require(path.isAbsolute && path.parent != null && path.normalize() == path)
        }
    }

    data class Postgres(
        val host: String,
        val port: Int,
        val database: String,
        val schema: String,
    ) : WitnessLocation {
        init {
            require(host.isNotBlank() && host.none { it.isWhitespace() || it in "/?#@%;" })
            require(port in 1..MAX_PORT)
            require(database.isNotBlank() && schema.isNotBlank())
            require(database.none(Char::isISOControl) && schema.none(Char::isISOControl))
        }
    }
}

/** A credential is not part of the physical target identity. Only a protected profile supplies one. */
data class WitnessTarget(
    val location: WitnessLocation,
    val credentialRef: String?,
) {
    init {
        require((location is WitnessLocation.Directory) == (credentialRef == null))
        require(credentialRef == null || SECRET_NAME.matches(credentialRef))
    }
}

private const val MAX_PORT = 65_535
private const val MAX_DEPTH = 16
private const val MAX_PROFILE_BYTES = 1_048_576L
private val SECRET_NAME = Regex("[a-zA-Z0-9_-]+")

/** Closed tagged coordinates used by both the custody file and operator settings. */
object WitnessCoordinates {
    // Fingerprint normalization turns 10 into 1E+1. The strict wire reader requires an integer token.
    private val wire = JsonMapper.builder().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build()

    fun encode(fields: Map<String, Any?>): ByteArray = wire.writeValueAsBytes(fields)

    /** Reuse the strict entity decoder so duplicate names never collapse onto a later value. */
    fun document(bytes: ByteArray): Map<String, Any?> {
        require(bytes.size.toLong() <= MAX_PROFILE_BYTES)
        val decoded = StructuredBodyDecoder(StructuredBodyLimits(MAX_PROFILE_BYTES, MAX_DEPTH)).decode(bytes)
        require(decoded is StructuredBodyDecoding.Decoded)
        val body = decoded.body
        return requireNotNull((body as? StructuredBody.ObjectRoot)?.members)
    }

    fun location(value: Map<*, *>): WitnessLocation =
        when (value["kind"]) {
            "directory" -> {
                require(value.keys == setOf("kind", "path"))
                val raw = value.text("path")
                val path = Path.of(raw)
                require(path.toString() == raw)
                WitnessLocation.Directory(path)
            }

            "postgres" -> {
                require(value.keys == setOf("kind", "host", "port", "database", "schema"))
                val port = requireNotNull(value["port"] as? Long)
                require(port in 1..MAX_PORT)
                WitnessLocation.Postgres(value.text("host"), Math.toIntExact(port), value.text("database"), value.text("schema"))
            }

            else -> {
                throw IllegalArgumentException("Invalid witness kind")
            }
        }

    fun protectedTarget(value: Map<*, *>): WitnessTarget {
        val credential = if (value["kind"] == "postgres") value.text("credential_ref") else null
        val coordinates = if (credential == null) value else value.filterKeys { it != "credential_ref" }
        return WitnessTarget(location(coordinates), credential)
    }

    fun fields(location: WitnessLocation): Map<String, Any> =
        when (location) {
            is WitnessLocation.Directory -> {
                mapOf("kind" to "directory", "path" to location.path.toString())
            }

            is WitnessLocation.Postgres -> {
                mapOf(
                    "kind" to "postgres",
                    "host" to location.host,
                    "port" to location.port.toLong(),
                    "database" to location.database,
                    "schema" to location.schema,
                )
            }
        }

    private fun Map<*, *>.text(name: String): String = requireNotNull(this[name] as? String).also { require(it.isNotBlank()) }
}
