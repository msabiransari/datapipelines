package co.datapipelines.application.pages

import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.DesignFormat
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignVersion
import co.datapipelines.pages.EnrollmentReaderAccess
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PortableDesign
import co.datapipelines.typesystem.body.StructuredBodyLimits
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/** A scoped exact release. Two workspaces can use the same scoped name and version at different digests. */
data class EnrollmentVersion(
    val workspace: UUID,
    val family: String,
    val name: String,
    val version: Int,
    val digest: String,
    val format: Int,
    val dependencies: List<DesignPin>,
)

/** Keep the lower supported endpoint until intersection checks finish, even when the highest format agrees. */
class EnrollmentInventory internal constructor(
    val catalog: Set<String>,
    val formats: Map<String, IntRange>,
    val active: Set<EnrollmentVersion>,
    val retained: Set<EnrollmentVersion>,
) {
    /** Persist only the highest required version. Unused protocols create no floor. */
    val floors: Map<String, Int> = formats.mapValues { it.value.last }

    /** All historical and overlay inputs must still be readable and writable after fleet admission. */
    fun requireCoveredBy(fleet: PagesCapabilities) {
        check(fleet.catalogIds.containsAll(catalog))
        formats.forEach { (name, versions) ->
            requireNotNull(fleet.schemas[name]).let { check(versions.first in it && versions.last in it) }
            requireNotNull(fleet.writers[name]).let { check(versions.first in it && versions.last in it) }
        }
    }
}

/** Bootstrap-only entry. Does not start a context, own a connection pool or initialize operational storage. */
object EnrollmentScanner {
    fun read(
        metadata: DataSource,
        expectedLogin: String,
    ): EnrollmentInventory =
        metadata.connection.use { db ->
            check(db.autoCommit)
            db.isReadOnly = true
            db.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            db.autoCommit = false
            try {
                db.createStatement().use { it.execute("SET LOCAL search_path TO pg_catalog, public, pg_temp") }
                EnrollmentReaderAccess.verify(db, expectedLogin)
                derive(db)
            } finally {
                db.rollback()
            }
        }

    private fun derive(db: Connection): EnrollmentInventory {
        val view = SingleConnectionDataSource(db, true)
        val staged = PromotionStagedVersionRepository(NamedParameterJdbcTemplate(view))
        val requirements = RequiredInventory()
        DesignKind.entries.forEach { kind ->
            DesignInventory.visitEnrollmentVersions(db, kind, requirements::remember)
            val family = FamilyKey(kind.name.lowercase())
            staged.listAllForFamily(family).forEach { row ->
                val body = row.portableBytes
                val design = PortableDesign.decode(kind, body, row.formatVersion, body.size, StructuredBodyLimits.MAX_DEPTH)
                require(design.version == row.version && design.name == row.logicalName && design.digest == row.bodyHash)
                requirements.remember(row.workspaceId, design)
            }
        }
        return requirements.freeze()
    }
}

private class RequiredInventory {
    private val catalog = sortedSetOf<String>()
    private val formats = sortedMapOf<String, IntRange>()
    private val selected = mutableSetOf<EnrollmentVersion>()
    private val rollback = mutableSetOf<EnrollmentVersion>()

    fun remember(version: DesignVersion) {
        val address = version.head.address
        val family = inspect(address.kind, version.schemaFormat, version.canonical)
        val pin =
            EnrollmentVersion(
                address.workspaceId,
                family,
                version.head.name,
                version.version,
                version.digest,
                version.schemaFormat,
                version.pins,
            )
        if (version.head.currentVersion == version.version) selected.add(pin) else rollback.add(pin)
    }

    fun remember(
        workspace: UUID,
        staged: PortableDesign,
    ) {
        val family = inspect(staged.kind, staged.schemaFormat, staged.definition)
        rollback.add(EnrollmentVersion(workspace, family, staged.name, staged.version, staged.digest, staged.schemaFormat, staged.pins))
    }

    private fun inspect(
        kind: DesignKind,
        format: Int,
        definition: ByteArray,
    ): String {
        val family = kind.name.lowercase()
        require(format in DesignFormat.formats.getValue(family))
        catalog.addAll(DesignFormat.retained(kind, format, definition))
        formats.merge(family, format..format) { before, now -> minOf(before.first, now.first)..maxOf(before.last, now.last) }
        return family
    }

    fun freeze(): EnrollmentInventory =
        EnrollmentInventory(
            java.util.Collections.unmodifiableSortedSet(catalog),
            java.util.Collections.unmodifiableSortedMap(formats),
            java.util.Set.copyOf(selected),
            java.util.Set.copyOf(rollback),
        )
}
