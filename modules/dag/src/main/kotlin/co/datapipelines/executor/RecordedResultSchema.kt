package co.datapipelines.executor

import co.datapipelines.typesystem.ColumnSchema
import org.slf4j.LoggerFactory

/**
 * The `pipeline_executions.result_schema_json` record (#328), shared by its two writers:
 * [ExecutionRepository] and [ExecutionResultReferenceRepository].
 */
internal object RecordedResultSchema {
    private val log = LoggerFactory.getLogger(ExecutionRepository::class.java)

    /**
     * #328 — the D2 record for [schema], or null past the bounds. The bounds are the ONE
     * spelling every writer shares: this serialization, the promotion receiver's validation
     * (`PipelineImportService`, web) and the docs all read them from here. Past a bound the
     * record is NULL and the caller is told why — never an exception, never a truncated array
     * (a partial schema would read as the truth).
     */
    fun jsonOrNull(schema: List<ColumnSchema>): String? {
        if (schema.size > MAX_RECORDED_SCHEMA_COLUMNS) {
            log.warn(
                "Result schema of {} columns exceeds the record bound ({}); recording nothing.",
                schema.size,
                MAX_RECORDED_SCHEMA_COLUMNS,
            )
            return null
        }
        if (schema.any { it.name.length > MAX_RECORDED_COLUMN_NAME_LENGTH }) {
            log.warn(
                "Result schema has a column name longer than {} characters; recording nothing.",
                MAX_RECORDED_COLUMN_NAME_LENGTH,
            )
            return null
        }
        // The importer and the reader refuse a blank name (pipeline-contract §3.3.1), so a
        // whitespace-only one (`SELECT 1 AS " "`) would store a record no read could parse.
        if (schema.any { it.name.isBlank() }) {
            log.warn("Result schema has a blank column name; recording nothing.")
            return null
        }
        return ExecutorJson.write(schema)
    }
}
