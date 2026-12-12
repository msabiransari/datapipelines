package co.datapipelines.pipeline

import java.sql.ResultSet

/**
 * A stable, already materialized append result. Each scan invokes its consumer once with a fresh cursor
 * over the SAME rows, then closes it. The producer owns the connection, timeout and cancellation handle.
 * Implementations must not re-execute the author's query: it may contain nondeterministic expressions.
 * This contract lets the lake check every required value before opening its first data file.
 */
interface LakeAppendInput {
    /**
     * Original query metadata, when materialization renamed duplicate labels or assigned a type to SQL NULL.
     * Null uses the scan's own metadata. Positions and column count must match the stored relation exactly.
     */
    val originalColumns: List<LakeAppendColumn>? get() = null

    /**
     * One cursor over the stored relation (#968, dp-lake design record call 37). [orderBy] holds the columns the rows are
     * ordered by, most significant first, each ascending with nulls first ([LakeOrderKey]); empty means arrival order.
     * An implementation refuses, before any statement runs, a position outside the relation's columns, a repeated
     * position and more than [MAX_ORDER_POSITIONS] keys ([orderByClause] does all three).
     */
    fun scan(
        orderBy: List<LakeOrderKey> = emptyList(),
        consume: (ResultSet) -> Unit,
    )

    companion object {
        /** A table has at most four sort columns (record call 36 item 2). */
        const val MAX_ORDER_POSITIONS = 4

        /**
         * The text an implementation appends to its `SELECT * FROM <relation>`: empty for arrival order, else
         * ` ORDER BY 2 ASC NULLS FIRST, #5 COLLATE "binary" ASC NULLS FIRST` (the second key a [LakeOrderKey.binaryText]
         * one). A [LakeOrderKey.signedZeroTieBreak] key at 3 renders as two terms,
         * `#3 ASC NULLS FIRST, (#3 = 0.0 AND NOT signbit(#3)) ASC`, still one key against [MAX_ORDER_POSITIONS]. It is
         * built from validated integers and this function's own fixed text only, never a name, a type or any caller text.
         *
         * The SELECT list must be the FROM relation's columns in their original order: a bare ordinal names the n-th
         * SELECT column, while `#n` inside an expression names the n-th FROM column. A caller that reorders or narrows
         * the columns does so inside a subquery first.
         *
         * @throws IllegalArgumentException a position outside `1..columnCount`, a repeated position, or more than
         *   [MAX_ORDER_POSITIONS] keys.
         */
        fun orderByClause(
            orderBy: List<LakeOrderKey>,
            columnCount: Int,
        ): String {
            require(orderBy.size <= MAX_ORDER_POSITIONS) {
                "An append scan orders by at most $MAX_ORDER_POSITIONS columns, not ${orderBy.size}."
            }
            val positions = orderBy.map { it.position }
            require(positions.all { it in 1..columnCount }) {
                "An append scan's order positions $positions are outside the relation's $columnCount columns."
            }
            require(positions.toSet().size == positions.size) { "An append scan's order positions $positions repeat a position." }
            return if (orderBy.isEmpty()) "" else orderBy.joinToString(", ", prefix = " ORDER BY ") { it.terms() }
        }

        private const val ASCENDING_NULLS_FIRST = " ASC NULLS FIRST"

        /**
         * #971 (design record 2026-12-11 D1, spike #1226 Q5): the engine keeps the sign of zero but ranks `-0.0` and
         * `+0.0` as equal, while Iceberg's order puts `-0.0` first. The second term is false for `-0.0` and true for
         * `+0.0`, and false or null for every other value, so it breaks only that tie and changes no stored value.
         */
        private fun LakeOrderKey.terms(): String =
            if (signedZeroTieBreak) {
                "#$position$ASCENDING_NULLS_FIRST, (#$position = 0.0 AND NOT signbit(#$position)) ASC"
            } else {
                term() + ASCENDING_NULLS_FIRST
            }

        /**
         * DuckDB's positional column reference (`#n`, the n-th column of `SELECT *`) with its built-in binary collation:
         * an explicit `COLLATE` overrides the column's own collation and the connection's `default_collation`, and
         * compares the UTF-8 bytes. `binary` is a keyword there, so it is quoted. A bare integer cannot carry a collation:
         * `ORDER BY 2 COLLATE ...` is not a positional reference.
         */
        private fun LakeOrderKey.term(): String = if (binaryText) "#$position COLLATE \"binary\"" else position.toString()
    }
}

/**
 * One column an append scan orders by (#968 D1; round 2 correction C1), ascending with nulls first. [position] is its
 * 1-based position in the stored relation. [binaryText] marks a string column: it is compared by Unicode code points
 * (UTF-8 byte order, which is Iceberg's string order), whatever collation the stored column carries. An author's
 * `COLLATE NOCASE` survives materialization while JDBC still reports `VARCHAR`, so a plain ordinal `ORDER BY` would
 * follow the author's collation instead. Only a string column may set it: the engine refuses to collate any other type,
 * so a wrong flag fails the scan loudly instead of misordering it.
 *
 * [signedZeroTieBreak] marks a floating-point column (#971): its key adds a second term that orders `-0.0` before
 * `+0.0`, Iceberg's order, which the engine otherwise ranks as equal. The engine refuses `signbit` on text, but a key
 * pointing at another numeric column succeeds silently: the term reads `#n`, the n-th column of the FROM relation, so
 * the SELECT list must keep the FROM columns in their original order (see [LakeAppendInput.orderByClause]). A key is
 * never both.
 */
data class LakeOrderKey(
    val position: Int,
    val binaryText: Boolean = false,
    val signedZeroTieBreak: Boolean = false,
) {
    init {
        require(!(binaryText && signedZeroTieBreak)) { "A sort key cannot be both binary text and floating-point." }
    }
}

/** Native query metadata captured before CTAS, without executing the query or retaining its statement. */
data class LakeAppendColumn(
    val name: String,
    val nativeType: String,
    val precision: Int,
    val scale: Int,
)
