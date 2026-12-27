package co.datapipelines.pages

import java.sql.Connection

/** Stock admission has no authority to initialize or repair any participant. */
object OperationalInventory {
    internal const val SCHEMA = 1

    /** Read all relations in one snapshot. A missing relation or denied read propagates to startup. */
    fun requireEmpty(db: Connection) {
        check(!requiresEnrollment(populated(db))) { "Pages operational rows require enrolled admission." }
    }

    internal fun requiresEnrollment(populated: Set<String>): Boolean = populated.isNotEmpty()

    internal fun populated(db: Connection): Set<String> =
        db.createStatement().use { statement ->
            statement.executeQuery(probe).use { rows ->
                check(rows.next())
                tables.filterTo(mutableSetOf()) { rows.getBoolean(it) }
            }
        }

    internal val tables =
        listOf(
            "site_content_stores",
            "sites",
            "site_origins",
            "site_routes",
            "site_editor_shapes",
            "site_static_sizes",
            "site_assets",
            "site_release_assets",
            "site_exposure_grants",
            "site_continuity",
            "site_operations",
        )

    // Identifiers come exclusively from the fixed migration inventory.
    private val probe = tables.joinToString(prefix = "SELECT ") { "EXISTS (SELECT 1 FROM public.$it) AS $it" }
}
