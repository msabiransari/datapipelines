package co.datapipelines.lake.parquet

import co.datapipelines.lake.profiles.LakeProfile
import org.apache.iceberg.Schema
import java.math.BigInteger
import java.sql.ResultSet
import java.util.UUID

/**
 * The one DuckDB `COPY … TO … (FORMAT parquet, RETURN_STATS true)` specification every managed-lake data file write
 * uses (design record 2026-12-11 R2, D2, D7; #1264 builds it for compaction, #1265 reuses it for appends).
 *
 * [of] wraps a query whose projection names the table's top-level columns by their applied names, in schema order:
 *
 * ```
 * COPY (<query>) TO '<table location>/data/<operation>-<task>' (FORMAT parquet, COMPRESSION zstd, COMPRESSION_LEVEL 3,
 *   ROW_GROUP_SIZE_BYTES '<effective>B', FILE_SIZE_BYTES '<target>B', FILENAME_PATTERN '<operation>-<task>-{i}',
 *   FIELD_IDS {'<name>': <id>, …}, RETURN_STATS true)
 * ```
 *
 * Every call writes to a FRESH directory named by its stem (never `OVERWRITE`): DuckDB refuses a populated directory,
 * so a retry of the same stem fails instead of overwriting, and files a failed group left stay for the remover. The
 * text holds only the catalog's table location (single quotes doubled), a UUID and a Long, the profile's two positive
 * byte counts and names checked by [requireColumnName] before anything is rendered; no row value or request text.
 *
 * [returnedFiles] reads the statement's live `RETURN_STATS` cursor by column name and refuses, before any publication,
 * a row whose path is not this call's directory and stem, a duplicate path, a missing or malformed count, a column
 * statistics key that is not one of the projected names, or a missing column.
 */
class DuckDbParquetCopy private constructor(
    /** The complete `COPY` statement: the query's own parameters (if any) stay its parameters. */
    val sql: String,
    /** `<table location>/data/<stem>`: the directory every returned file must be directly inside. */
    val directory: String,
    /** `<operation id>-<task id>`: every returned file is `<stem>-<index>.parquet`. */
    val stem: String,
    /** The projected column names, in schema order: exactly the keys `RETURN_STATS` must report. */
    val columns: List<String>,
    /** The row-group byte target actually emitted (D7). */
    val effectiveRowGroupBytes: Long,
) {
    private val fileName = Regex("^" + Regex.escape("$directory/$stem-") + "(0|[1-9][0-9]*)\\.parquet$")

    /** Decodes every row of the statement's `RETURN_STATS` [cursor], reading it to its end. */
    fun returnedFiles(cursor: ResultSet): List<ReturnedCopyFile> {
        val files = mutableListOf<ReturnedCopyFile>()
        val paths = HashSet<String>()
        while (cursor.next()) {
            val file = returnedFile(cursor)
            check(paths.add(file.path)) { "RETURN_STATS returned one path twice" }
            files += file
        }
        return files
    }

    private fun returnedFile(cursor: ResultSet): ReturnedCopyFile {
        val path = cursor.getString(FILENAME)
        check(path != null && fileName.matches(path)) { "RETURN_STATS returned a file outside the statement's directory and stem" }
        val statistics = cursor.getObject(COLUMN_STATISTICS)
        check(statistics is Map<*, *>) { "RETURN_STATS returned no column statistics" }
        return ReturnedCopyFile(
            path = path,
            recordCount = count(cursor.getObject(COUNT)),
            fileSizeInBytes = count(cursor.getObject(FILE_SIZE_BYTES)),
            columnStatistics = columnStatistics(statistics),
        )
    }

    private fun columnStatistics(raw: Map<*, *>): Map<String, Map<String, String?>> {
        val decoded =
            raw.entries.associate { (key, value) ->
                val name = unquote(key)
                check(value is Map<*, *>) { "RETURN_STATS returned a column without its statistics map" }
                name to value.entries.associate { (stat, text) -> stat.toString() to text?.toString() }
            }
        check(decoded.size == raw.size) { "RETURN_STATS named one column twice" }
        check(decoded.keys == columns.toSet()) { "RETURN_STATS named a column the statement did not project, or missed one" }
        return decoded
    }

    companion object {
        /**
         * D7: the row-group byte target never exceeds 8 MiB, whatever the profile stores (larger stored values remain
         * valid and produce smaller groups). DuckDB's native 122,880-row limit stays in force beside it.
         */
        const val ROW_GROUP_CAP_BYTES = 8_388_608L

        /** `RETURN_STATS`' columns, by name (DuckDB 2.0.1.0's result: `filename`, `count`, …). */
        private const val FILENAME = "filename"
        private const val COUNT = "count"
        private const val FILE_SIZE_BYTES = "file_size_bytes"
        private const val COLUMN_STATISTICS = "column_statistics"

        private val NAME = Regex("^[a-z0-9_]{1,63}$")
        private val OUTPUT_SCOPE = Regex("^s3://[A-Za-z0-9._/=-]+$")

        /**
         * TEMPORARY (duckdb/duckdb-httpfs#560, #1271). The run's secret matches this prefix. Require a plain S3 path
         * because DuckDB interprets patterns and URL syntax within the scope.
         */
        fun outputScope(
            tableLocation: String,
            operationId: UUID,
        ): String {
            val scope = "${tableLocation.trimEnd('/')}/data/$operationId-"
            require(OUTPUT_SCOPE.matches(scope)) { "the compaction output scope must be a plain S3 path" }
            return scope
        }

        /**
         * The one column-name check of every Parquet statement (Security: projection aliases and `FIELD_IDS`): an
         * applied name is `^[a-z0-9_]{1,63}$` or the statement is refused before any text is built. The refusal never
         * repeats the name.
         */
        fun requireColumnName(name: String): String {
            require(NAME.matches(name)) { "a column name is not a valid managed column name" }
            return name
        }

        /** D7: the smallest of the profile's row-group bytes, its file target and [ROW_GROUP_CAP_BYTES]. */
        fun effectiveRowGroupBytes(profile: LakeProfile): Long {
            require(profile.rowGroupBytes > 0 && profile.targetFileBytes > 0) { "a profile's byte targets are positive" }
            return minOf(profile.rowGroupBytes, profile.targetFileBytes, ROW_GROUP_CAP_BYTES)
        }

        /**
         * The statement writing [querySql]'s rows (its projection: [schema]'s top-level columns by name, in order) under
         * `<tableLocation>/data/<operationId>-<taskId>`, at [profile]'s targets.
         */
        @Suppress("LongParameterList")
        fun of(
            querySql: String,
            schema: Schema,
            tableLocation: String,
            profile: LakeProfile,
            operationId: UUID,
            taskId: Long,
        ): DuckDbParquetCopy {
            require(taskId >= 0) { "a task id is not negative" }
            val fields = schema.columns()
            require(fields.isNotEmpty()) { "a table schema has at least one column" }
            val names = fields.map { requireColumnName(it.name()) }
            val rowGroup = effectiveRowGroupBytes(profile)
            val stem = "$operationId-$taskId"
            val directory = outputScope(tableLocation, operationId) + taskId
            val fieldIds = fields.joinToString(", ", prefix = "{", postfix = "}") { "'${it.name()}': ${it.fieldId()}" }
            val quoted = directory.replace("'", "''")
            val sql =
                "COPY ($querySql) TO '$quoted' (FORMAT parquet, COMPRESSION zstd, COMPRESSION_LEVEL 3, " +
                    "ROW_GROUP_SIZE_BYTES '${rowGroup}B', FILE_SIZE_BYTES '${profile.targetFileBytes}B', " +
                    "FILENAME_PATTERN '$stem-{i}', FIELD_IDS $fieldIds, RETURN_STATS true)"
            return DuckDbParquetCopy(sql, directory, stem, names, rowGroup)
        }

        /** DuckDB spells a map key `"col"`; the bare name is what the statement projected. */
        private fun unquote(key: Any?): String {
            val bare = key?.toString().orEmpty().removeSurrounding("\"")
            check(NAME.matches(bare)) { "RETURN_STATS named a column that is not a managed column name" }
            return bare
        }

        /** An unsigned count as DuckDB returns it (`UBIGINT`, a `BigInteger` over JDBC): present, whole, within a Long. */
        private fun count(value: Any?): Long {
            val whole =
                when (value) {
                    is BigInteger -> value
                    is Long -> BigInteger.valueOf(value)
                    is Int -> BigInteger.valueOf(value.toLong())
                    else -> null
                }
            check(whole != null && whole.signum() >= 0 && whole.bitLength() < Long.SIZE_BITS) {
                "RETURN_STATS returned a missing or malformed count"
            }
            return whole.toLong()
        }
    }
}

/**
 * One row of `RETURN_STATS`, decoded but not yet interpreted: the file's path, its record count and size, and each
 * projected column's statistics as DuckDB spelled them (`num_values`, `null_count`, `nan_count`, `min`, `max`,
 * `min_is_exact`, `max_is_exact`, `column_size_bytes`). [ReturnedParquetMetrics] turns it into an Iceberg data file.
 */
data class ReturnedCopyFile(
    val path: String,
    val recordCount: Long,
    val fileSizeInBytes: Long,
    val columnStatistics: Map<String, Map<String, String?>>,
)
