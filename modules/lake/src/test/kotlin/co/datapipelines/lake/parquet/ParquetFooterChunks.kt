package co.datapipelines.lake.parquet

import org.apache.parquet.format.Encoding
import org.apache.parquet.format.FileMetaData
import org.apache.parquet.format.Type

/**
 * Design record 2026-12-11 A3's footer rule, chunk by chunk: DuckDB writes a bloom filter on an eligible
 * dictionary-encoded column chunk; a plain (high-cardinality) chunk may have none; BOOLEAN and the fixed-length
 * `DECIMAL(38,6)` chunks never have one. Shared by the metrics, rewrite and evolution suites.
 *
 * Named without the `Test` suffix so `verifyTestsExecuted` counts only real test classes.
 */
internal object ParquetFooterChunks {
    /** One column chunk of one row group: its path, physical type, encodings, and whether it has a bloom filter. */
    data class Chunk(
        val rowGroup: Int,
        val column: String,
        val physical: Type,
        val encodings: List<Encoding>,
        val bloom: Boolean,
        val fieldId: Int?,
        val codec: String,
    ) {
        val dictionary: Boolean get() = encodings.any { it == Encoding.RLE_DICTIONARY || it == Encoding.PLAIN_DICTIONARY }

        override fun toString() =
            "rg$rowGroup:$column:$physical:${encodings.joinToString("+")}:" + (if (bloom) "bloom" else "none") + ":id=$fieldId:$codec"
    }

    fun chunks(footer: FileMetaData): List<Chunk> {
        val ids = footer.schema.filter { it.isSetField_id }.associate { it.name to it.field_id }
        return footer.row_groups.flatMapIndexed { index, group ->
            group.columns.map { column ->
                val meta = column.meta_data
                val name = meta.path_in_schema.joinToString(".")
                Chunk(index, name, meta.type, meta.encodings, meta.isSetBloom_filter_offset, ids[name], meta.codec.name)
            }
        }
    }

    /** A3's violations: an eligible dictionary chunk without a filter, or a filter on BOOLEAN / fixed-length chunks. */
    fun violations(chunks: List<Chunk>): List<String> =
        chunks.mapNotNull { chunk ->
            val ineligible = chunk.physical == Type.BOOLEAN || chunk.physical == Type.FIXED_LEN_BYTE_ARRAY
            when {
                ineligible && chunk.bloom -> "filter on an ineligible chunk: $chunk"
                !ineligible && chunk.dictionary && !chunk.bloom -> "no filter on an eligible dictionary chunk: $chunk"
                else -> null
            }
        }
}
