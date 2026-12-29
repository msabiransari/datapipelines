package co.datapipelines.pages.witness

import java.time.Instant
import java.util.UUID

/** What a registry written before selections existed still proves. Only a confirmed conversion turns it into a record. */
class LegacyRegistry internal constructor(
    val generation: Long,
    val installation: UUID,
    val phase: EnrollmentPhase,
    val witness: WitnessLocation,
    val reservations: Set<BindingTuple>,
)

/** The custody registry is read before opening a target. No credential may appear in the header. */
object RegistryCodec {
    fun decode(input: ByteArray): EnrollmentRecord {
        val root = WitnessCoordinates.document(input)
        require(root.keys == KEYS && root["format"] == FORMAT)
        val bindings = mutableMapOf<BindingTuple, SettlementPackage>()
        root.array("reservations").forEach {
            val reservation = decodeBinding(it)
            require(bindings.put(reservation.first, reservation.second) == null)
        }
        return EnrollmentRecord(
            root.number("generation"),
            root.uuid("installation_id"),
            EnrollmentPhase.entries.singleOrNull { it.name.lowercase() == root["state"] } ?: throw IllegalArgumentException(
                "Invalid state",
            ),
            requireNotNull(root["mixed_routing"] as? Boolean),
            WitnessCoordinates.location(root.objectAt("witness_target")),
            bindings,
            root.array("retirements").map(::retirement),
        )
    }

    /** Custody alone reads V1. A detached current binding needs the same independent proof as an attached one. */
    internal fun upgrade(
        input: ByteArray,
        evidence: Map<BindingTuple, SettlementPackage>,
    ): EnrollmentRecord {
        val root = WitnessCoordinates.document(input)
        require(root.keys == KEYS && root["format"] == 1L)
        val installation = root.uuid("installation_id")
        val outstanding = evidence.toMutableMap()
        val converted =
            root.array("reservations").map { fields ->
                require(fields.keys == BASE)
                val tuple = decodeBinding(fields).first
                val selection =
                    if (tuple.installationId == installation && root["state"] != "retired") {
                        checkNotNull(outstanding.remove(tuple)).also { check(it != SettlementPackage.HISTORICAL_UNKNOWN) }
                    } else {
                        SettlementPackage.HISTORICAL_UNKNOWN
                    }
                encodeBinding(tuple, selection)
            }
        check(outstanding.isEmpty())
        val next =
            root +
                mapOf(
                    "format" to FORMAT,
                    "generation" to Math.incrementExact(root.number("generation")),
                    "reservations" to converted,
                )
        return decode(WitnessCoordinates.encode(next))
    }

    fun encode(record: EnrollmentRecord): ByteArray = WitnessCoordinates.encode(fields(record))

    /** The closed format-2 object itself, for a custody document that embeds a complete successor. */
    fun fields(record: EnrollmentRecord): Map<String, Any?> =
        mapOf(
            "format" to FORMAT,
            "generation" to record.generation,
            "installation_id" to record.installation.toString(),
            "state" to record.phase.name.lowercase(),
            "mixed_routing" to record.mixedRouting,
            "witness_target" to WitnessCoordinates.fields(record.witness),
            "reservations" to
                record.bindings.entries
                    .sortedBy { it.key.bindingId }
                    .map { encodeBinding(it.key, it.value) },
            "retirements" to record.history.map(::retirementFields),
        )

    /** The four-field identity object, without a selection. */
    fun tupleFields(tuple: BindingTuple): Map<String, Any?> = encodeBinding(tuple, SettlementPackage.HISTORICAL_UNKNOWN)

    fun tuple(fields: Map<*, *>): BindingTuple {
        require(fields.keys == BASE)
        return decodeBinding(fields).first
    }

    /** Identities of a format-1 registry, or null for any other format. It carries no selection a caller could act on. */
    internal fun legacy(input: ByteArray): LegacyRegistry? {
        val root = WitnessCoordinates.document(input)
        if (root["format"] != 1L) return null
        require(root.keys == KEYS)
        val reservations =
            root.array("reservations").map {
                require(it.keys == BASE)
                decodeBinding(it).first
            }
        require(reservations.distinctBy { it.bindingId }.size == reservations.size)
        return LegacyRegistry(
            root.number("generation"),
            root.uuid("installation_id"),
            requireNotNull(EnrollmentPhase.entries.singleOrNull { it.name.lowercase() == root["state"] }),
            WitnessCoordinates.location(root.objectAt("witness_target")),
            reservations.toSet(),
        )
    }

    private fun decodeBinding(fields: Map<*, *>): Pair<BindingTuple, SettlementPackage> {
        require(fields.keys == BASE || fields.keys == BASE + "settlement_version")
        val data = fields.objectAt("target")
        require(data.keys == LOCATION + "system_identifier")
        val port = data.number("port")
        require(port in 1..MAX_PORT)
        val address = WitnessLocation.Postgres(data.text("host"), port.toInt(), data.text("database"), data.text("schema"))
        val target = PhysicalTarget(address, data.text("system_identifier"))
        val tuple = BindingTuple(fields.uuid("installation_id"), fields.uuid("workspace_id"), fields.uuid("binding_id"), target)
        return tuple to selection(fields)
    }

    private fun selection(fields: Map<*, *>): SettlementPackage =
        when {
            "settlement_version" !in fields -> SettlementPackage.HISTORICAL_UNKNOWN
            fields["settlement_version"] == null -> SettlementPackage.ORDINARY
            fields["settlement_version"] == 1L -> SettlementPackage.V1
            else -> throw IllegalArgumentException("Invalid settlement version")
        }

    private fun encodeBinding(
        tuple: BindingTuple,
        selection: SettlementPackage,
    ): Map<String, Any?> {
        val fields =
            mutableMapOf<String, Any?>(
                "installation_id" to tuple.installationId.toString(),
                "workspace_id" to tuple.workspaceId.toString(),
                "binding_id" to tuple.bindingId.toString(),
                "target" to
                    WitnessCoordinates.fields(tuple.target.server).minus("kind").plus("system_identifier" to tuple.target.systemIdentifier),
            )
        if (selection != SettlementPackage.HISTORICAL_UNKNOWN) {
            fields["settlement_version"] = if (selection == SettlementPackage.V1) 1L else null
        }
        return fields
    }

    private fun retirement(fields: Map<*, *>): Retirement {
        require(fields.keys == RETIREMENT)
        val time = fields.text("time")
        require(time.endsWith("Z"))
        return Retirement(
            fields.uuid("installation_id"),
            WitnessCoordinates.location(fields.objectAt("witness_target")),
            fields.text("operator"),
            fields.text("reason"),
            Instant.parse(time),
            fields.text("isolation_evidence"),
            fields.uuid("receipt_id"),
        )
    }

    private fun retirementFields(receipt: Retirement): Map<String, Any> =
        mapOf(
            "installation_id" to receipt.installation.toString(),
            "witness_target" to WitnessCoordinates.fields(receipt.target),
            "operator" to receipt.operator,
            "reason" to receipt.reason,
            "time" to receipt.time.toString(),
            "isolation_evidence" to receipt.isolationEvidence,
            "receipt_id" to receipt.receipt.toString(),
        )

    private fun Map<*, *>.uuid(key: String): UUID = UUID.fromString(text(key)).also { require(it.toString() == this[key]) }

    private fun Map<*, *>.number(key: String): Long = requireNotNull(this[key] as? Long)

    private fun Map<*, *>.text(key: String): String = requireNotNull(this[key] as? String).also { require(it.isNotBlank()) }

    private fun Map<*, *>.objectAt(key: String): Map<*, *> = requireNotNull(this[key] as? Map<*, *>)

    private fun Map<*, *>.array(key: String): List<Map<*, *>> =
        requireNotNull(this[key] as? List<*>).map { requireNotNull(it as? Map<*, *>) }

    private const val FORMAT = 2L
    private const val MAX_PORT = 65_535
    private val KEYS =
        setOf("format", "generation", "installation_id", "state", "mixed_routing", "witness_target", "reservations", "retirements")
    private val LOCATION = setOf("host", "port", "database", "schema")
    private val BASE = setOf("installation_id", "workspace_id", "binding_id", "target")
    private val RETIREMENT = setOf("installation_id", "witness_target", "operator", "reason", "time", "isolation_evidence", "receipt_id")
}
