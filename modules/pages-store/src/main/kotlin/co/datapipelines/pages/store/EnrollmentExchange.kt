package co.datapipelines.pages.store

import co.datapipelines.pages.InventoryRequirements
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.WitnessCoordinates
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** Bind a deployment reader's answer to one durable attempt and one predecessor. */
internal class EnrollmentExchange(
    installation: UUID,
    attempt: UUID,
    predecessor: String?,
) {
    private val identity =
        mapOf(
            "format" to 1L,
            "installation_id" to installation.toString(),
            "attempt_id" to attempt.toString(),
            "predecessor_digest" to predecessor,
        )

    init {
        require(predecessor == null || HASH.matches(predecessor))
    }

    fun request(): ByteArray = WitnessCoordinates.encode(identity) + LF

    fun verify(
        input: InputStream,
        fleet: PagesCapabilities,
    ): ByteArray {
        val body = frame(input)
        val fields = WitnessCoordinates.document(body)
        require(fields.keys == identity.keys + RESULT)
        require(identity.all { (key, value) -> fields[key] == value })
        if (!InventoryRequirements.supported(fields, fleet)) throw StoreRefusal(StoreFailure.INCOMPATIBLE)
        return body
    }

    private fun frame(input: InputStream): ByteArray {
        val raw = input.readNBytes(MAX_BODY + TRAILER + 1)
        val length = raw.size - TRAILER
        require(length in 2..MAX_BODY && raw[length] == LF && raw.last() == LF)
        val bytes = raw.copyOf(length)
        require(LF !in bytes && '\r'.code.toByte() !in bytes)
        val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        require(raw.copyOfRange(length + 1, raw.lastIndex).contentEquals(actual.toByteArray(Charsets.US_ASCII)))
        return bytes
    }

    private companion object {
        const val MAX_BODY = 1_048_576
        const val TRAILER = 66
        val LF = '\n'.code.toByte()
        val HASH = Regex("[a-f0-9]{64}")
        val RESULT = setOf("required_ids", "schema_floors", "writer_floors", "active_pins", "rollback_pins")
    }
}
