package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.release.ReleaseFamily

/** A portable definition that is persisted and released today and whose transfer a later package owns (D1). */
internal data class DeferredPortableDeclaration(
    val resourceName: String,
    val familyKey: FamilyKey,
    /** The version table's key, with its schema unless that is `public`. */
    val versionTable: String,
    val owningPackage: String,
    val migrationPath: String,
    val releaseSourcePath: String,
    val metadataDocAnchor: String,
)

/** An authored, released version series that never leaves its deployment, with the reason. */
internal data class LocalOnlyTableDeclaration(
    val resourceName: String,
    val versionTable: String,
    val reason: String,
)

/** What one discovered release class serves: a family, or every family alike (then [reason] says how). */
internal data class ReleaseSourceClassification(
    val family: FamilyKey?,
    val reason: String = "",
)

/** The classifications a test may alter to prove that the reconciliation notices. */
internal data class CompletenessClassifications(
    val versionTables: Map<FamilyKey, String>,
    val releaseSources: Map<String, ReleaseSourceClassification>,
    val deferred: List<DeferredPortableDeclaration>,
    val localTables: List<LocalOnlyTableDeclaration>,
)

/**
 * Compares what the repository holds with what the assembled application registers, both ways (#1290 D2). Every problem
 * names the object and the source it came from.
 */
internal class PromotionCompletenessReconciler(
    private val sources: RepositorySources,
    private val registry: PromotableFamilyRegistry,
    private val graph: FamilyRegistry,
    private val classifications: CompletenessClassifications,
) {
    private val discovered = PromotionCompletenessScanner(sources).scan()
    private val deferredByTable = classifications.deferred.associateBy { it.versionTable }
    private val localByTable = classifications.localTables.associateBy { it.versionTable }
    private val familyByTable = classifications.versionTables.entries.associate { (family, table) -> table to family }

    fun problems(): List<String> =
        tableProblems() + documentedTableProblems() + activeFamilyProblems() + graphProblems() + releaseSourceProblems() +
            classifications.deferred.flatMap(::deferralProblems) + localTableProblems()

    private fun tableProblems(): List<String> =
        discovered.tables.values
            .filter { it.versionColumn != null }
            .mapNotNull { table ->
                val row = discovered.docRows[table.key]
                val series = "'${table.key}' (resource=${row?.resource ?: "unclassified"}, source=${table.path})"
                when {
                    row == null -> "version table $series has no docs/metadata-db.md §5A row"
                    row.isPromotable && row.followedTable != null -> sidecarProblem(table, row)
                    row.isPromotable -> authoredProblem(table.key, series)
                    table.hasReleaseState && table.key !in localByTable -> "authored version table $series has no LOCAL_ONLY declaration"
                    else -> null
                }
            }

    private fun sidecarProblem(
        table: SqlSchemaText.Table,
        row: MetadataDocRow,
    ): String? {
        val parent = row.followedTable
        val classified = parent in familyByTable || parent in deferredByTable || parent in localByTable
        return if (classified && parent in discovered.tables) {
            null
        } else {
            "'${table.key}' (${table.path}) follows '$parent', which is not a classified version table"
        }
    }

    private fun authoredProblem(
        table: String,
        series: String,
    ): String? {
        val family = familyByTable[table]
        val states = listOfNotNull(family, deferredByTable[table], localByTable[table])
        return when {
            states.isEmpty() -> "authored version table $series has no PORTABLE, LOCAL_ONLY or DEFERRED_PORTABLE declaration"

            states.size > 1 -> "authored version table $series is classified more than once: $states"

            family != null &&
                !registry.isPortable(
                    family,
                )
            -> "authored version table $series maps to '$family', which is not active PORTABLE"

            else -> null
        }
    }

    /** A promotable row that claims a `version` series of its own stands on a table the migrations really create. */
    private fun documentedTableProblems(): List<String> =
        discovered.docRows.values
            .filter { it.isPromotable && it.followedTable == null && it.table.endsWith("_versions") }
            .filter { discovered.tables[it.table]?.isVersionShaped != true }
            .map { "docs/metadata-db.md §5A classifies '${it.table}' as promotable, but no migration defines it as a version table" }

    private fun activeFamilyProblems(): List<String> =
        registry.portableKeys.mapNotNull { family ->
            val table = classifications.versionTables[family]
            when {
                table == null -> "active PORTABLE family '$family' names no version table"
                discovered.tables[table]?.isVersionShaped != true -> "active PORTABLE family '$family' expects '$table', in no migration"
                discovered.docRows[table]?.isPromotable != true -> "active PORTABLE family '$family': '$table' is not promotable in §5A"
                else -> null
            }
        }

    private fun graphProblems(): List<String> {
        val found = discovered.graph.beans.values
        val registered = graph.keys.map { it.wire }.toSet()
        val promotable = registry.keys.map { it.wire }.toSet()
        val repeated =
            found
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        return discovered.graph.unresolved +
            (discovered.graph.constructedKeys - registered).map { "graph registration '$it' is in no assembled FamilyRegistry" } +
            (discovered.graph.constructedKeys - promotable).map { "graph registration '$it' has no PromotableFamilyRegistry declaration" } +
            (registered - found.toSet()).map { "FamilyRegistry holds '$it', which no production bean registers" } +
            (promotable - found.toSet()).map { "PromotableFamilyRegistry holds '$it', which no production graph bean registers" } +
            repeated.map { "graph family '$it' is registered by more than one bean" }
    }

    private fun releaseSourceProblems(): List<String> {
        val deferredPaths = classifications.deferred.associateBy { it.releaseSourcePath }
        val unclassified =
            discovered.releaseSources.values.mapNotNull { source ->
                val known = classifications.releaseSources[source.name]
                when {
                    source.path in deferredPaths -> null
                    known == null -> "release lifecycle source '${source.name}' (${source.path}) is not declared"
                    known.family != null && registry[known.family] == null -> "'${source.name}' serves an unregistered '${known.family}'"
                    known.family == null && known.reason.isBlank() -> "'${source.name}' serves no family and gives no reason"
                    else -> null
                }
            }
        val stale =
            (classifications.releaseSources.keys - discovered.releaseSources.keys)
                .map { "release lifecycle classification '$it' matches no class in production sources" }
        return unclassified + stale + familiesWithoutLifecycle()
    }

    /** Only cascade families have a participant. Every portable family has a provider and service. */
    private fun familiesWithoutLifecycle(): List<String> =
        registry.portableKeys.filter { classifications.versionTables[it] != null }.flatMap { family ->
            val kinds =
                discovered.releaseSources.values
                    .filter { classifications.releaseSources[it.name]?.family == family }
                    .map { it.kind }
                    .toSet()
            val cascade = ReleaseFamily.fromWireOrNull(family.wire) != null
            val required = if (cascade) ReleaseSource.Kind.entries else ReleaseSource.Kind.entries - ReleaseSource.Kind.PARTICIPANT
            buildList {
                (required - kinds).forEach { add("active PORTABLE family '$family' has no release $it in production sources") }
                if (!cascade && ReleaseSource.Kind.PARTICIPANT in kinds) {
                    add("family '$family' is outside the release cascade and declares a release PARTICIPANT")
                }
            }
        }

    private fun deferralProblems(entry: DeferredPortableDeclaration): List<String> {
        val stale = "stale deferral: '${entry.resourceName}'"
        val release =
            discovered.releaseSources.values.filter {
                it.path == entry.releaseSourcePath && it.kind == ReleaseSource.Kind.SERVICE
            }
        val row = discovered.docRows[entry.versionTable]
        val documented =
            row != null && row.isPromotable && row.resource == entry.resourceName &&
                row.rawLine.startsWith(entry.metadataDocAnchor) && entry.owningPackage in row.notes
        return buildList {
            if (registry[entry.familyKey] != null) add("$stale (${entry.familyKey}) is registered in PromotableFamilyRegistry")
            if (graph[entry.familyKey] != null) add("$stale (${entry.familyKey}) is registered in FamilyRegistry")
            if (entry.versionTable !in SqlSchemaText.createdBy(sources.sql[entry.migrationPath].orEmpty())) {
                add("$stale: ${entry.migrationPath} has no CREATE TABLE ${entry.versionTable}")
            }
            if (discovered.tables[entry.versionTable]?.isVersionShaped != true) {
                add("$stale: '${entry.versionTable}' is no version table after every migration")
            }
            if (release.isEmpty()) add("$stale: ${entry.releaseSourcePath} declares no class with an authored release")
            if (!documented) {
                add(
                    "$stale: docs/metadata-db.md §5A has no promotable '${entry.versionTable}' row naming ${entry.owningPackage}",
                )
            }
        }
    }

    private fun localTableProblems(): List<String> =
        classifications.localTables.mapNotNull { entry ->
            val row = discovered.docRows[entry.versionTable]
            when {
                entry.reason.isBlank() -> "LOCAL_ONLY table '${entry.versionTable}' gives no reason"
                discovered.tables[entry.versionTable]?.isVersionShaped != true -> "stale LOCAL_ONLY table '${entry.versionTable}'"
                row?.classification != "environment-local" -> "LOCAL_ONLY table '${entry.versionTable}' is not environment-local in §5A"
                else -> null
            }
        }

    companion object {
        /**
         * The test module's families against the ones `ServiceLoader` really offers, one to one: [loaded] holds each service
         * with the class of the family it creates.
         */
        fun fixtureProblems(
            discoveredFamilies: Set<String>,
            loaded: List<Pair<PromotableExtensionTestSpi, String>>,
            registry: PromotableFamilyRegistry,
        ): List<String> {
            val created = loaded.map { it.second }
            val keys = loaded.map { it.first.declaration().key }
            return buildList {
                if (discoveredFamilies.isEmpty()) add("${RepositorySources.TEST_FAMILY_MODULE} declares no PromotableFamily")
                (discoveredFamilies - created.toSet()).forEach { add("test family '$it' has no PromotableExtensionTestSpi service") }
                (created.toSet() - discoveredFamilies).forEach { add("service family '$it' is no class of the test module") }
                (
                    created
                        .groupingBy { it }
                        .eachCount()
                        .filterValues { it > 1 }
                        .keys
                ).forEach { add("test family '$it' is offered twice") }
                keys.filterNot(registry::isPortable).forEach { add("test family key '$it' is not registered in the extended assembly") }
            }
        }
    }
}
