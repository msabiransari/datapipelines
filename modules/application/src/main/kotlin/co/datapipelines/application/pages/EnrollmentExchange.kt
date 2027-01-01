package co.datapipelines.application.pages

import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.witness.WitnessCoordinates
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** The host closes stdin after one request. A second line cannot be confused with another enrollment attempt. */
internal object EnrollmentExchange {
    fun derive(
        input: InputStream,
        installation: UUID,
        read: () -> EnrollmentInventory,
    ): ByteArray {
        val request = readRequest(input)
        require(request["installation_id"] == installation.toString())
        val snapshot = read()
        val fields =
            request +
                mapOf(
                    "required_ids" to snapshot.catalog.sorted(),
                    "schema_floors" to snapshot.floors.mapValues { it.value.toLong() },
                    "writer_floors" to snapshot.floors.mapValues { it.value.toLong() },
                    "active_pins" to pins(snapshot.active),
                    "rollback_pins" to pins(snapshot.retained),
                )
        val bytes = WitnessCoordinates.encode(fields)
        require(bytes.size <= RESPONSE_LIMIT && bytes.none { it == LF.code.toByte() })
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return ByteArrayOutputStream().use { output ->
            output.write(bytes)
            output.write(LF.code)
            output.write(hash.toByteArray(Charsets.US_ASCII))
            output.write(LF.code)
            output.toByteArray()
        }
    }

    private fun readRequest(input: InputStream): Map<String, Any?> {
        val raw = input.readNBytes(REQUEST_LIMIT + 1)
        require(raw.size in 2..REQUEST_LIMIT && raw.last() == LF.code.toByte())
        require(raw.count { it == LF.code.toByte() } == 1 && '\r'.code.toByte() !in raw)
        val request = WitnessCoordinates.document(raw)
        require(request.keys == REQUEST_KEYS && request["format"] == 1L)
        listOf("installation_id", "attempt_id").forEach { name ->
            val id = requireNotNull(request[name] as? String)
            require(UUID.fromString(id).toString() == id)
        }
        val predecessor = request["predecessor_digest"]
        require(predecessor == null || (predecessor is String && DIGEST.matches(predecessor)))
        return request
    }

    private fun pins(records: Set<EnrollmentVersion>): List<Map<String, Any>> =
        records
            .sortedWith(compareBy({ it.workspace.toString() }, { it.family }, { it.name }, { it.version }, { it.digest }))
            .map {
                mapOf(
                    "workspace_id" to it.workspace.toString(),
                    "family" to it.family,
                    "name" to it.name,
                    "version" to it.version.toLong(),
                    "body_hash" to it.digest,
                    "schema_format" to it.format.toLong(),
                    "pins" to it.dependencies.map(::dependency),
                )
            }

    private fun dependency(pin: DesignPin): Map<String, Any> =
        mapOf(
            "family" to pin.family,
            "name" to pin.name,
            "version" to pin.version.toLong(),
            "released" to pin.released,
            "body_hash" to pin.digest,
        )

    private const val REQUEST_LIMIT = 1_024
    private const val RESPONSE_LIMIT = 1_048_576
    private const val LF = '\n'
    private val REQUEST_KEYS = setOf("format", "installation_id", "attempt_id", "predecessor_digest")
    private val DIGEST = Regex("[0-9a-f]{64}")
}
