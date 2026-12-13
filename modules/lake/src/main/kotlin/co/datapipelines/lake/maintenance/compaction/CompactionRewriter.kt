package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.parquet.DuckDbParquetCopy
import co.datapipelines.lake.parquet.ReturnedCopyFile
import co.datapipelines.lake.parquet.ReturnedFileTarget
import co.datapipelines.lake.parquet.ReturnedParquetMetrics
import co.datapipelines.lake.profiles.LakeProfile
import org.apache.iceberg.DataFile
import org.apache.iceberg.MetricsConfig
import java.util.UUID

/** One group's rewritten files, before its commit (D7, D9). */
data class RewrittenGroup(
    val outputs: List<DataFile>,
    val rows: Long,
    /** The scratch database's largest size sampled while the group's `COPY` ran (D9's temporary peak). */
    val scratchPeakBytes: Long,
)

/** The rows written differ from the inputs' record counts (D7): the group is abandoned, nothing commits, the run fails. */
class CompactionRowCountMismatch(
    expected: Long,
    written: Long,
) : IllegalStateException("a compaction group wrote $written rows where its inputs hold $expected")

/**
 * Writes one rewrite group (brief 969 D6, D7; design record 2026-12-11 R2–R4, #1264): ONE DuckDB `COPY` of D6's
 * statement over the group's files on the run's scratch session ([DuckDbParquetCopy]: zstd level 3, the profile's
 * targets with D7's 8 MiB row-group ceiling, the schema's field ids, a fresh `<table>/data/<run>-<group>` directory),
 * and the outputs' Iceberg data files built from the statement's `RETURN_STATS` ([ReturnedParquetMetrics]) with no S3
 * read. The outputs are written under the INPUTS' partition spec with the inputs' partition value, copied from an input
 * file and never computed from rows, and stamped with the statement's order. No lease is held: the outputs are files
 * written before any lease (record §8a class (b)); a group that does not reach its commit leaves them as orphans the
 * remover takes after the grace. Nothing is deleted here.
 *
 * [between] runs before and after the `COPY`: the part's deadline and interrupt checks. A throw from it, the session,
 * the returned-row decoding or the count check abandons the group. A group whose inputs hold no rows runs no `COPY`.
 */
class CompactionRewriter(
    private val between: () -> Unit,
) {
    @Suppress("LongParameterList")
    fun write(
        pinned: PinnedTable,
        inputs: List<DataFile>,
        statement: CompactionStatement,
        session: CompactionScratchSession,
        profile: LakeProfile,
        runId: UUID,
        groupOrdinal: Long,
    ): RewrittenGroup {
        require(inputs.isNotEmpty()) { "a rewrite group has at least one input" }
        val first = inputs.first()
        require(inputs.all { it.specId() == first.specId() }) { "a rewrite group is one partition spec" }
        between()
        val expected = inputs.sumOf { it.recordCount() }
        if (expected == 0L) return RewrittenGroup(emptyList(), 0L, session.diskBytes()).also { between() }
        val table = pinned.table
        val copy = DuckDbParquetCopy.of(statement.sql, statement.schema, table.location(), profile, runId, groupOrdinal)
        val locations = inputs.map { it.location() }
        checkOutputScope(copy, locations, DuckDbParquetCopy.outputScope(table.location(), runId))
        var returned: List<ReturnedCopyFile> = emptyList()
        val peak = session.copy(copy.sql, locations) { cursor -> returned = copy.returnedFiles(cursor) }
        between()
        val target =
            ReturnedFileTarget(
                schema = statement.schema,
                metricsConfig = MetricsConfig.forTable(table),
                spec = table.specs().getValue(first.specId()),
                partition = first.partition(),
                stamp = statement.stamp,
                directory = copy.directory,
            )
        val outputs = returned.map { ReturnedParquetMetrics.dataFile(it, target) }
        val written = outputs.sumOf { it.recordCount() }
        if (written != expected) throw CompactionRowCountMismatch(expected, written)
        return RewrittenGroup(outputs, written, peak)
    }

    /** TEMPORARY (duckdb/duckdb-httpfs#560, #1271). Keep writes inside the scope and all input reads literal. */
    private fun checkOutputScope(
        copy: DuckDbParquetCopy,
        inputs: List<String>,
        scope: String,
    ) {
        check(copy.directory.startsWith(scope)) { "the compaction output directory is outside the run's output scope" }
        check(inputs.none { it.startsWith(scope) }) { "a compaction input is inside the run's output scope" }
    }
}
