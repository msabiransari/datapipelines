package co.datapipelines.pages.store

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
        val catalog = requireNotNull(fields["required_ids"] as? List<*>).map { requireNotNull(it as? String) }
        require(catalog == catalog.distinct().sorted() && catalog.all(ID::matches))
        val active = versions(fields["active_pins"])
        val retained = versions(fields["rollback_pins"])
        val formats = (active + retained).groupBy({ it.family }, { it.format })
        val floors = formats.mapValues { it.value.max() }
        require(fields["schema_floors"] == floors && fields["writer_floors"] == floors)
        val compatible =
            fleet.catalogIds.containsAll(catalog) &&
                formats.all { (name, values) ->
                    values.all { it in fleet.schemas[name].orEmptyRange() && it in fleet.writers[name].orEmptyRange() }
                }
        if (!compatible) throw StoreRefusal(StoreFailure.INCOMPATIBLE)
        return body
    }

    private fun IntRange?.orEmptyRange(): IntRange = this ?: IntRange.EMPTY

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

    private fun versions(raw: Any?): List<Version> {
        val rows =
            requireNotNull(raw as? List<*>).map {
                val row = requireNotNull(it as? Map<*, *>)
                require(row.keys == VERSION)
                val workspace = row.text("workspace_id")
                require(UUID.fromString(workspace).toString() == workspace)
                val family = row.text("family")
                require(family == "shape" || family == "page")
                require(HASH.matches(row.text("body_hash")))
                requireNotNull(row["pins"] as? List<*>).forEach(::dependency)
                Version(workspace, family, row.text("name"), row.number("version"), row.text("body_hash"), row.number("schema_format"))
            }
        require(rows.zipWithNext().all { (left, right) -> ORDER.compare(left, right) < 0 })
        return rows
    }

    private fun dependency(raw: Any?) {
        val row = requireNotNull(raw as? Map<*, *>)
        require(row.keys == DEPENDENCY && row["released"] is Boolean)
        require(row.text("family") in setOf("shape", "pipeline"))
        row.text("name")
        row.number("version")
        require(HASH.matches(row.text("body_hash")))
    }

    private fun Map<*, *>.text(key: String): String = requireNotNull(this[key] as? String).also { require(it.isNotBlank()) }

    private fun Map<*, *>.number(key: String): Long = requireNotNull(this[key] as? Long).also { require(it in 1..Int.MAX_VALUE.toLong()) }

    private data class Version(
        val workspace: String,
        val family: String,
        val name: String,
        val version: Long,
        val digest: String,
        val format: Long,
    )

    private companion object {
        const val MAX_BODY = 1_048_576
        const val TRAILER = 66
        val LF = '\n'.code.toByte()
        val HASH = Regex("[a-f0-9]{64}")
        val ID = Regex("[a-z][a-z0-9-]*@[1-9][0-9]*")
        val ORDER = compareBy<Version>({ it.workspace }, { it.family }, { it.name }, { it.version }, { it.digest })
        val RESULT = setOf("required_ids", "schema_floors", "writer_floors", "active_pins", "rollback_pins")
        val VERSION = setOf("workspace_id", "family", "name", "version", "body_hash", "schema_format", "pins")
        val DEPENDENCY = setOf("family", "name", "version", "body_hash", "released")
    }
}
