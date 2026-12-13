package co.datapipelines.lake.append

import co.datapipelines.lake.maintenance.compaction.CompactionStatement
import co.datapipelines.lake.parquet.DuckDbParquetCopy
import co.datapipelines.lake.parquet.ReturnedCopyFile
import co.datapipelines.lake.parquet.ReturnedFileTarget
import co.datapipelines.lake.parquet.ReturnedParquetMetrics
import co.datapipelines.lake.profiles.LakeProfile
import co.datapipelines.pipeline.LakeAppendInput
import co.datapipelines.pipeline.LakeOrderKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.apache.iceberg.DataFile
import org.apache.iceberg.MetricsConfig
import org.apache.iceberg.NullOrder
import org.apache.iceberg.PartitionKey
import org.apache.iceberg.Schema
import org.apache.iceberg.SortDirection
import org.apache.iceberg.SortOrder
import org.apache.iceberg.Table
import org.apache.iceberg.data.GenericRecord
import org.apache.iceberg.data.InternalRecordWrapper
import org.apache.iceberg.data.Record
import org.apache.iceberg.types.Type
import org.apache.iceberg.types.Types
import java.time.OffsetDateTime
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.locks.ReentrantLock

/** Uncommitted immutable files. Publication owns the catalog transaction; no outcome ever deletes these files. */
data class WrittenAppend(
    val rows: Long,
    val files: List<DataFile>,
)

/**
 * The order an append is written in and the order its files are stamped with: ONE value, so a file is never stamped
 * with an order it was not written in (#968 D4; dp-lake design record §11a call 36 item 4, call 37). A table with sort
 * columns: its [SortOrder] and the scan [keys] of those columns ([AppendOrder.keys]). A legacy table (unsorted): no
 * keys and [SortOrder.unsorted], today's arrival-order append.
 */
class AppendOrder private constructor(
    val stamp: SortOrder,
    val keys: List<LakeOrderKey>,
) {
    companion object {
        /** The value [ParquetAppendWriter] reads both its scan order and its files' stamp from. */
        fun of(
            order: SortOrder,
            bindings: List<AppendColumnBinding>,
        ): AppendOrder =
            if (order.isUnsorted) {
                AppendOrder(SortOrder.unsorted(), emptyList())
            } else {
                AppendOrder(order, keys(order, bindings))
            }

        /**
         * #968 D2: the scan key of each sort field, in the sort order's order: the 1-based staged position from the
         * binding of its source field id, and for a string field [LakeOrderKey.binaryText], so the scan compares code
         * points (Iceberg's string order) whatever collation the staged column carries (round 2 correction C1). A
         * `FLOAT` or `DOUBLE` field sets [LakeOrderKey.signedZeroTieBreak] (#971), so the scan orders `-0.0` before
         * `+0.0` as Iceberg does; the pinned engine keeps the sign of zero in a sort (`FloatingSortKeyTripwireTest`). A
         * sort column the delivery does not supply (an optional column left out, its binding without a source position)
         * is skipped: all its values are null, so the order by the others is the table's order.
         *
         * An order the definition body cannot spell (descending, nulls last, a transform; #968 D6) fails with
         * [IllegalStateException] naming the field: the definition rule keeps such a table from existing, so reaching
         * here is a defect, not a delivery's refusal.
         */
        fun keys(
            order: SortOrder,
            bindings: List<AppendColumnBinding>,
        ): List<LakeOrderKey> {
            val byFieldId = bindings.associateBy { it.field.fieldId() }
            return order.fields().mapNotNull { sort ->
                val binding = byFieldId[sort.sourceId()]
                val name = binding?.field?.name() ?: "field id ${sort.sourceId()}"
                val ascending = sort.direction() == SortDirection.ASC && sort.nullOrder() == NullOrder.NULLS_FIRST
                val spellable = ascending && sort.transform<Any, Any>().isIdentity
                check(spellable) {
                    "The sort order of '$name' ($sort) is not ascending, nulls first, by the column's own value."
                }
                checkNotNull(binding) { "The sort column '$name' is not a top-level column of the table." }
                val type = binding.field.type().typeId()
                binding.sourceIndex?.let {
                    LakeOrderKey(
                        it,
                        binaryText = type == Type.TypeID.STRING,
                        signedZeroTieBreak = type == Type.TypeID.FLOAT || type == Type.TypeID.DOUBLE,
                    )
                }
            }
        }
    }
}

/** One partition's rows staged into the writer database: its ordinal, its key (null unpartitioned) and its row count. */
internal class StagedPartition(
    val ordinal: Int,
    val key: PartitionKey?,
) {
    var rows: Long = 0L
}

/** A partition's `COPY` returned a different row count than was staged for it (R5): nothing is published. */
class AppendRowCountMismatch(
    ordinal: Int,
    staged: Long,
    written: Long,
) : IllegalStateException("partition ordinal $ordinal wrote $written rows where $staged were staged")

/**
 * The staged table and the projections of one append (R5): `staged_append(p INTEGER, c<fieldId> <type>, …)` with
 * types from compaction's closed mapping ([CompactionStatement.duckDbType]), and the `c` columns projected under their
 * applied names in schema order. Every applied name is checked ([DuckDbParquetCopy.requireColumnName]) here, before
 * any text is rendered and before anything reaches JDBC; the partition filter is a checked nonnegative ordinal.
 */
internal class AppendStagedTable private constructor(
    val createSql: String,
    private val select: String,
) {
    /** The rows of [ordinal] (a partitioned table) or every row (null), in staged order: no `ORDER BY` (D3). */
    fun query(ordinal: Int?): String {
        if (ordinal == null) return "$select FROM $TABLE"
        require(ordinal >= 0) { "a partition ordinal is not negative" }
        return "$select FROM $TABLE WHERE p = $ordinal"
    }

    companion object {
        const val TABLE = "staged_append"

        fun of(schema: Schema): AppendStagedTable {
            val fields = schema.columns()
            require(fields.isNotEmpty()) { "a table schema has at least one column" }
            val names = fields.map { DuckDbParquetCopy.requireColumnName(it.name()) }
            val columns = fields.joinToString(", ") { "c${it.fieldId()} ${CompactionStatement.duckDbType(it.type())}" }
            val select = "SELECT " + fields.zip(names).joinToString(", ") { (field, name) -> "c${field.fieldId()} AS \"$name\"" }
            return AppendStagedTable("CREATE TABLE $TABLE (p INTEGER, $columns)", select)
        }
    }
}

/**
 * Writes a stable staged result into the table's Parquet data files through the shared DuckDB `COPY` (design record
 * 2026-12-11 R2, R3, R5; #1265), after checking every required value. Abort/delete is never called: files a failed
 * append left behind stay uncommitted for the remover after its grace (§6).
 *
 * 1. **Scan 1** ([AppendColumnCheck]) refuses ambiguous, unknown or missing columns, incompatible types, required
 *    nulls and #967's out-of-range truncate values before anything is staged; zero rows return without staging.
 * 2. **The plain-path rule** (TEMPORARY (duckdb/duckdb-httpfs#560, #1271)): [DuckDbParquetCopy.outputScope] is asked
 *    before the first stage, so a table location outside its plain pattern fails here, before any row is staged, the
 *    writer database is created or any object written.
 * 3. **Scan 2** reads the staged result in the table's sort order (#968: sorted by the staging engine), converts each
 *    row with [AppendValues], computes its [PartitionKey] (Iceberg's own partition functions stay the only oracle),
 *    gives each new key the next ordinal and refuses more than `maxOpenPartitions` keys before any upload, and feeds
 *    `(ordinal, values…)` into ONE staged table of the writer database ([AppendScratchSession.stage]).
 * 4. **One `COPY` per partition** (one for an unpartitioned table) of that partition's rows in staged order, into the
 *    fresh directory `<table>/data/<operation>-<ordinal>` at the profile's targets (#956 D9: the profile as read for this
 *    append; the shared builder applies D7's ceiling, no second sizing here), its `RETURN_STATS` turned into data files
 *    ([ReturnedParquetMetrics]) stamped with the partition's key and [AppendOrder.stamp]. Each partition's written
 *    count must equal its staged count, then the total the plan counted.
 *
 * The staged table is dropped in `finally` once staging was attempted.
 */
class ParquetAppendWriter {
    /**
     * [profile] is the table's profile as read for this append; [scratch] the delivery's writer database (opened and
     * closed by the caller). [checkActive] enforces the caller's fixed deadline, cancellation and lost-lease signal on
     * both scans and around every `COPY`; it stays the last parameter (a trailing lambda at every call).
     */
    @Suppress("LongParameterList")
    fun write(
        table: Table,
        input: LakeAppendInput,
        operationId: UUID,
        maxOpenPartitions: Int,
        profile: LakeProfile,
        scratch: AppendScratchSession,
        checkActive: () -> Unit,
    ): WrittenAppend {
        require(maxOpenPartitions > 0)
        val plan = AppendColumnCheck().check(input, table.schema(), table.spec(), checkActive)
        if (plan.rowCount == 0L) return WrittenAppend(0, emptyList())
        // TEMPORARY (duckdb/duckdb-httpfs#560, #1271): the shared builder's plain-path rule, before anything is staged.
        DuckDbParquetCopy.outputScope(table.location(), operationId)
        val order = AppendOrder.of(table.sortOrder(), plan.bindings)
        val staged = AppendStagedTable.of(plan.schema)
        // R5: the stage/copy/clear sequence is serialized per delivery session; targets take the session in turn.
        val targetLock = synchronized(targetLocks) { targetLocks.getOrPut(scratch) { ReentrantLock() } }
        targetLock.lockInterruptibly()
        try {
            return write(table, input, plan, order, staged, maxOpenPartitions, profile, scratch, operationId, checkActive)
        } finally {
            targetLock.unlock()
        }
    }

    @Suppress("LongParameterList")
    private fun write(
        table: Table,
        input: LakeAppendInput,
        plan: AppendColumnPlan,
        order: AppendOrder,
        staged: AppendStagedTable,
        maxOpenPartitions: Int,
        profile: LakeProfile,
        scratch: AppendScratchSession,
        operationId: UUID,
        checkActive: () -> Unit,
    ): WrittenAppend =
        clearingAfter(scratch) {
            val partitions = stage(table, input, plan, order, staged, maxOpenPartitions, scratch, checkActive)
            checkActive()
            val target = Target(table, plan.schema, order.stamp, operationId, profile)
            val files = partitions.flatMap { copy(it, staged, target, scratch, checkActive) }
            val written = files.sumOf { it.recordCount() }
            check(written == plan.rowCount) { "The append wrote $written rows where ${plan.rowCount} were staged." }
            checkActive()
            WrittenAppend(written, files)
        }

    @Suppress("LongParameterList")
    private fun stage(
        table: Table,
        input: LakeAppendInput,
        plan: AppendColumnPlan,
        order: AppendOrder,
        staged: AppendStagedTable,
        maxOpenPartitions: Int,
        scratch: AppendScratchSession,
        checkActive: () -> Unit,
    ): List<StagedPartition> {
        val partitioner = Partitioner(table, maxOpenPartitions)
        val record = GenericRecord.create(plan.schema)
        val converters = plan.schema.columns().map { feedValue(it.type()) }
        var count = 0L
        scratch.stage(staged.createSql) { sink ->
            input.scan(order.keys) { rows ->
                while (rows.next()) {
                    checkActive()
                    AppendValues.readRow(rows, plan.bindings, record)
                    val partition = partitioner.of(record)
                    sink(partition.ordinal, converters.mapIndexed { i, convert -> record.get(i)?.let(convert) })
                    partition.rows++
                    count++
                }
            }
        }
        check(count == plan.rowCount) { "The staged append result changed between its stable scans." }
        return partitioner.partitions
    }

    private fun copy(
        partition: StagedPartition,
        staged: AppendStagedTable,
        target: Target,
        scratch: AppendScratchSession,
        checkActive: () -> Unit,
    ): List<DataFile> {
        val spec = target.table.spec()
        val query = staged.query(if (spec.isUnpartitioned) null else partition.ordinal)
        val copy =
            DuckDbParquetCopy.of(
                query,
                target.schema,
                target.table.location(),
                target.profile,
                target.operationId,
                partition.ordinal.toLong(),
            )
        checkActive()
        var returned: List<ReturnedCopyFile> = emptyList()
        scratch.copy(copy.sql) { cursor -> returned = copy.returnedFiles(cursor) }
        checkActive()
        val written = returned.sumOf { it.recordCount }
        if (written != partition.rows) throw AppendRowCountMismatch(partition.ordinal, partition.rows, written)
        val metrics = MetricsConfig.forTable(target.table)
        val files = ReturnedFileTarget(target.schema, metrics, spec, partition.key, target.stamp, copy.directory)
        return returned.map { ReturnedParquetMetrics.dataFile(it, files) }
    }

    /** What every partition's `COPY` of one append shares. */
    private class Target(
        val table: Table,
        val schema: Schema,
        val stamp: SortOrder,
        val operationId: UUID,
        val profile: LakeProfile,
    )

    /** First-seen ordinals over Iceberg's [PartitionKey]; more than [maxOpenPartitions] keys is the domain refusal. */
    private class Partitioner(
        table: Table,
        private val maxOpenPartitions: Int,
    ) {
        private val partitioned = table.spec().isPartitioned
        private val key = PartitionKey(table.spec(), table.schema())
        private val internalRow = InternalRecordWrapper(table.schema().asStruct())
        private val byKey = HashMap<PartitionKey, StagedPartition>()
        val partitions = mutableListOf<StagedPartition>()

        fun of(row: Record): StagedPartition {
            if (!partitioned) return partitions.firstOrNull() ?: StagedPartition(0, null).also { partitions += it }
            key.partition(internalRow.wrap(row))
            byKey[key]?.let { return it }
            if (partitions.size >= maxOpenPartitions) {
                throw DatapipelinesException(
                    PipelineErrorCodes.Lake.APPEND_TOO_MANY_PARTITIONS,
                    "The append exceeds its open partition limit.",
                    mapOf("limit" to maxOpenPartitions),
                )
            }
            val copied = key.copy()
            return StagedPartition(partitions.size, copied).also {
                byKey[copied] = it
                partitions += it
            }
        }
    }

    private companion object {
        /**
         * The JDK value the writer database's column takes for an [AppendValues] value: the value itself, except a
         * zone-less timestamp, which [AppendValues] reads as a UTC [OffsetDateTime] and the `TIMESTAMP` column stores as
         * its local date-time.
         */
        fun feedValue(type: Type): (Any) -> Any =
            if (type is Types.TimestampType && !type.shouldAdjustToUTC()) {
                { (it as OffsetDateTime).toLocalDateTime() }
            } else {
                { it }
            }

        private val targetLocks = WeakHashMap<AppendScratchSession, ReentrantLock>()

        /**
         * Runs [body], then drops the staged table (R5: always, once staging was attempted). A failed drop after a
         * failure rides on that failure as suppressed; a failed drop after success fails the append.
         */
        @Suppress("TooGenericExceptionCaught") // rethrown unchanged with the cleanup failure attached
        inline fun <T> clearingAfter(
            scratch: AppendScratchSession,
            body: () -> T,
        ): T {
            val result =
                try {
                    body()
                } catch (primary: Throwable) {
                    try {
                        scratch.clear()
                    } catch (cleanup: Throwable) {
                        primary.addSuppressed(cleanup)
                    }
                    throw primary
                }
            scratch.clear()
            return result
        }
    }
}
