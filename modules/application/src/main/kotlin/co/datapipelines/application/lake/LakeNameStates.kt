package co.datapipelines.application.lake

import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.datasources.SqlTableReferenceExtractor
import co.datapipelines.datasources.WrittenTableReference
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.typesystem.Dialect
import java.util.UUID

/**
 * What one table position decides on this deployment (#791 §A, #792 §B) — THE rule both the per-step check
 * ([LakePromotionCheck.refuseUnavailable], over an index row) and the lake question ([LakeNameStates], over a written
 * name it resolved itself) apply, so the two can never drift: a position with a [resolved] identity is what
 * [registered] answers for it (`available`, `absent`, or a word a later [LakeTableState] adds); an UNRESOLVED position
 * written with neither catalog nor schema is [LakePositionVerdict.UNRESOLVED]; any other unresolved position (it writes a
 * catalog or a schema the resolver could not use) is [LakePositionVerdict.NOT_CHECKED], admitted.
 */
fun lakePositionVerdict(
    resolved: LakeTableIdentity?,
    writtenCatalog: String?,
    writtenSchema: String?,
    registered: (LakeTableIdentity) -> LakeTableState,
): LakePositionVerdict =
    when {
        resolved != null -> registered(resolved).let { LakePositionVerdict(it.wire, refused = !it.available) }
        writtenCatalog == null && writtenSchema == null -> LakePositionVerdict.UNRESOLVED
        else -> LakePositionVerdict.NOT_CHECKED
    }

/** [lakePositionVerdict]'s answer: the state word a refusal or an answer carries, and whether it refuses. */
data class LakePositionVerdict(
    val wire: String,
    val refused: Boolean,
) {
    companion object {
        /** A bare name the registry for its datasource cannot resolve (no namespace, or several): refused (#791). */
        val UNRESOLVED = LakePositionVerdict(LakePromotionCheck.STATE_UNRESOLVED, refused = true)

        /** A position the check cannot judge and admits — the runtime gate stays the defence (#791 "kind (a)"). */
        val NOT_CHECKED = LakePositionVerdict(STATE_NOT_CHECKED, refused = false)

        /** #792 — the word of a position this deployment does not judge. */
        const val STATE_NOT_CHECKED = "not_checked"
    }
}

/**
 * #792 §B — the RECEIVER's answer to "which of these written lake table names can you serve for this workspace?",
 * position by position, with the SAME decision its per-step check makes for that position of a landed version
 * ([lakePositionVerdict]).
 *
 * Per DISTINCT datasource name of a request, once: the workspace-scoped lookup first — a name the workspace does not see
 * is `absent` with no identity and NOTHING else is read for it (no registry, no default catalog), so the answer about
 * another workspace's datasource is the answer about a name that does not exist; a datasource that is not LAKE is
 * `not_checked`. For a LAKE datasource its registry is read ONCE ([LakeTableCatalog.registeredTables]) and both
 * questions — what the written name resolves to, and whether that identity is registered — are answered from that one
 * read ([LakeTableState.inRegistry]), so a row can never resolve against one snapshot and be judged against another.
 * Its default catalog is asked at most once, and only when a row of it writes a catalog (the scan service's rule); the
 * engine's facts at most once per request, and only when a row of a LAKE datasource exists. A position the resolver
 * calls not-a-table (a system schema or view) is `not_checked`: the scan writes no index row for it.
 *
 * Its collaborators are the scan's own beans ([LakeReferenceScanService]). It opens no connection and runs no query of
 * its own; the asked strings are compared with registry rows and never placed in SQL, a path or a log line.
 */
class LakeNameStates(
    private val datasources: DatasourceRegistry,
    private val registry: LakeTableCatalog,
    private val defaultCatalogs: LakeDefaultCatalogs,
    private val extractor: SqlTableReferenceExtractor,
) {
    /** One asked position: the datasource NAME and the table as written. */
    data class Asked(
        val datasource: String,
        val catalog: String?,
        val schema: String?,
        val table: String,
    )

    /** One answer: the asked row, its state word, and the identity this deployment looked for (null when none). */
    data class Answered(
        val asked: Asked,
        val state: String,
        val identity: LakeTableIdentity?,
    )

    /** The answers to [asked] for the workspace [workspaceId], one per row, in the order asked. */
    fun states(
        workspaceId: UUID,
        asked: List<Asked>,
    ): List<Answered> {
        if (asked.isEmpty()) return emptyList()
        val lakes = asked.map { it.datasource }.distinct().associateWith { lakeOf(it, workspaceId) }
        val engine by lazy { extractor.engineFacts() }
        val catalogs = HashMap<String, String?>()
        return asked.map { row ->
            when (val lake = lakes.getValue(row.datasource)) {
                Lake.NotVisible -> Answered(row, LakeTableState.ABSENT.wire, null)
                Lake.NotLake -> Answered(row, LakePositionVerdict.STATE_NOT_CHECKED, null)
                is Lake.Registered -> answer(row, lake.tables, engine, defaultCatalog(catalogs, row, workspaceId))
            }
        }
    }

    private fun answer(
        row: Asked,
        registered: List<LakeTableIdentity>,
        engine: SqlTableReferenceExtractor.EngineFacts,
        defaultCatalog: String?,
    ): Answered {
        val written = WrittenTableReference(row.catalog, row.schema, row.table, statementIndex = 0, timeTravel = false, cte = false)
        val identity =
            when (val resolution = LakeTableReferenceResolver.resolve(written, registered, engine, defaultCatalog)) {
                LakeTableReferenceResolver.Resolution.NotATable -> return Answered(row, LakePositionVerdict.STATE_NOT_CHECKED, null)
                LakeTableReferenceResolver.Resolution.Unresolved -> null
                is LakeTableReferenceResolver.Resolution.Resolved -> resolution.identity
            }
        val verdict = lakePositionVerdict(identity, row.catalog, row.schema) { LakeTableState.inRegistry(registered, it) }
        return Answered(row, verdict.wire, identity)
    }

    /** The datasource's default catalog, asked once and only for a row that writes a catalog; null for any other row. */
    private fun defaultCatalog(
        cache: MutableMap<String, String?>,
        row: Asked,
        workspaceId: UUID,
    ): String? {
        if (row.catalog == null) return null
        // Not getOrPut: an unknown catalog is cached as null, and getOrPut would ask again for it.
        if (!cache.containsKey(row.datasource)) cache[row.datasource] = defaultCatalogs.defaultCatalogOf(row.datasource, workspaceId)
        return cache[row.datasource]
    }

    private fun lakeOf(
        name: String,
        workspaceId: UUID,
    ): Lake =
        when (datasources.dialectOf(name, workspaceId)) {
            null -> Lake.NotVisible
            Dialect.LAKE -> Lake.Registered(registry.registeredTables(name).map { LakeTableIdentity(it.namespace, it.name) })
            else -> Lake.NotLake
        }

    /** What one datasource name is for the asking workspace. */
    private sealed interface Lake {
        data object NotVisible : Lake

        data object NotLake : Lake

        data class Registered(
            val tables: List<LakeTableIdentity>,
        ) : Lake
    }
}
