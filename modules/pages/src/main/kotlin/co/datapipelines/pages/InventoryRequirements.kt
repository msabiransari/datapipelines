package co.datapipelines.pages

import java.util.UUID

/** The same closed inventory checks guard the deployment exchange, the committed seed and peer admission. */
object InventoryRequirements {
    fun supported(
        fields: Map<String, Any?>,
        fleet: PagesCapabilities,
    ): Boolean {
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
        return compatible
    }

    private fun IntRange?.orEmptyRange(): IntRange = this ?: IntRange.EMPTY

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

    private val HASH = Regex("[a-f0-9]{64}")
    private val ID = Regex("[a-z][a-z0-9-]*@[1-9][0-9]*")
    private val ORDER = compareBy<Version>({ it.workspace }, { it.family }, { it.name }, { it.version }, { it.digest })
    private val VERSION = setOf("workspace_id", "family", "name", "version", "body_hash", "schema_format", "pins")
    private val DEPENDENCY = setOf("family", "name", "version", "body_hash", "released")
}
