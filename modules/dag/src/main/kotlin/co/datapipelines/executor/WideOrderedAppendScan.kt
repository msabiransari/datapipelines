package co.datapipelines.executor

import co.datapipelines.pipeline.LakeAppendColumn
import co.datapipelines.pipeline.LakeOrderKey
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Statement
import java.util.Locale
import java.util.UUID

/**
 * Every driver call of a [WideOrderedAppendScan] except its cleanup: refused once the run is cancelled, made under the
 * cancellation registry ([execute]), and its [SQLException] given staging's own classification. It never retries.
 */
internal class AppendScanCalls(
    val statements: StatementSource,
    val checkActive: () -> Unit,
    val classify: (SQLException) -> Exception,
    private val execute: (() -> Unit) -> Unit,
) {
    fun <T> call(block: () -> T): T {
        checkActive()
        val result = arrayOfNulls<Any?>(1)
        try {
            execute { result[0] = block() }
        } catch (e: SQLException) {
            throw classify(e)
        }
        @Suppress("UNCHECKED_CAST")
        return result[0] as T
    }

    fun run(sql: String) {
        call { statements.fresh().execute(sql) }
    }

    fun long(sql: String): Long =
        call {
            statements.fresh().executeQuery(sql).use { rows ->
                rows.next()
                rows.getLong(1)
            }
        }
}

/**
 * The ordered scan of an append whose rows are too wide for the engine to sort (#1306): a full-row sort pins more of the
 * rows than the staging memory limit holds, so this resolves the ORDER over keys and physical row ids alone, then reads
 * the rows in that order in batches of at most [BATCH_BYTES] of variable-length values.
 *
 * ## The order
 *
 * `(seq, grp, rid)` holds one entry per row: `seq` its physical position, `grp` its rank by the keys resolved so far. Each
 * key refines `grp` in turn, most significant first, and is resolved COMPLETELY before the next one: ranking by a prefix
 * of a text key together with the next key would let the next key hide a difference past the prefix. A text key is read
 * as UTF-8 bytes (Iceberg's string order, whatever collation the column carries) one window of characters at a time, and
 * after the first window only for rows still tied with another. Rows equal on every key keep their physical order.
 *
 * The positional joins pair `seq` with the relation's own physical order; a pair whose row ids disagree fails the scan.
 *
 * ## Its bounds
 *
 * The state lives in `TEMP` tables of the leased connection, so it spills to the reservation like any sort and never
 * grows the database file; nothing of it is held in the JVM. [checkScratch] runs immediately after every temporary table
 * is created, after every pass, around every batch, and before returning, so an excess of file, WAL and spill present at
 * one of those points fails the scan before anything is published.
 *
 * ## Its SQL
 *
 * The relation is always read as `__dp_p(c1, …, cN)`: no author's column or type name reaches the text, and
 * `__dp_p.rowid` is the engine's row id even when the author named a column `rowid`.
 *
 * Every batch scans the relation once, so the time grows with batches times relation size.
 */
internal class WideOrderedAppendScan(
    private val calls: AppendScanCalls,
    private val table: String,
    private val columns: List<LakeAppendColumn>,
    private val checkScratch: () -> Unit,
) {
    private val suffix = UUID.randomUUID().toString().replace("-", "")
    private val ordered = SqlIdentifiers.quote("dp_ord_$suffix")
    private val state = SqlIdentifiers.quote("dp_ord_st_$suffix")
    private val marked = SqlIdentifiers.quote("dp_ord_mk_$suffix")
    private val next = SqlIdentifiers.quote("dp_ord_nx_$suffix")
    private val aliases = (1..columns.size).map { "c$it" }
    private val relation = "$table AS __dp_p(${aliases.joinToString(",")})"

    /** [consume] is called exactly once, unless the order itself could not be resolved. */
    @Suppress("TooGenericExceptionCaught") // rethrown unchanged; remembered so a cleanup failure never replaces it
    fun scan(
        orderBy: List<LakeOrderKey>,
        consume: (ResultSet) -> Unit,
    ) {
        var primary: Throwable? = null
        var batches: OrderedBatches? = null
        try {
            val rowCount = number()
            val opened =
                if (rowCount == 0L) {
                    OrderedBatches(0L, 1L)
                } else {
                    orderBy.forEach(::refine)
                    finishOrder()
                    OrderedBatches(rowCount, batchRows())
                }
            batches = opened
            consume(opened.cursor)
            opened.close()
            checkScratch()
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            cleanUp(batches, primary)
        }
    }

    /** Creates a temporary ordering table and samples file, WAL and spill before any drop can free intermediate state. */
    private fun createTemp(sql: String) {
        calls.run(sql)
        checkScratch()
    }

    /** Every row in one group, numbered in physical order. */
    private fun number(): Long {
        createTemp(
            "CREATE TEMP TABLE $state AS " +
                "SELECT (row_number() OVER () - 1)::BIGINT AS seq, 0::BIGINT AS grp, __dp_p.rowid AS rid FROM $relation",
        )
        return calls.long("SELECT count(*) FROM temp.main.$state")
    }

    private fun refine(key: LakeOrderKey) {
        val column = "__dp_p.${aliases[key.position - 1]}"
        if (key.binaryText) refineText(column) else refineValue(column, key.signedZeroTieBreak)
    }

    private fun refineValue(
        column: String,
        signedZeroTieBreak: Boolean,
    ) {
        val zeros = if (signedZeroTieBreak) ", (kval = 0.0 AND NOT signbit(kval)) ASC NULLS FIRST" else ""
        createTemp(
            "CREATE TEMP TABLE $next AS WITH extracted AS (" +
                "SELECT st.seq, st.grp, $ALIGNED_RID, $column AS kval FROM temp.main.$state AS st POSITIONAL JOIN $relation" +
                "), ranked AS (" +
                "SELECT seq, rid, (dense_rank() OVER (ORDER BY grp ASC, kval ASC NULLS FIRST$zeros) - 1)::BIGINT AS grp FROM extracted" +
                ") SELECT seq, grp, rid FROM ranked ORDER BY seq ASC",
        )
        advanceState()
    }

    private fun refineText(column: String) {
        var offset = 1L
        var window = FIRST_WINDOW_CHARS
        while (true) {
            if (offset == 1L) firstWindow(column, window) else laterWindow(column, offset, window)
            advanceState()
            offset += window
            val tied =
                calls.long(
                    "SELECT coalesce(sum(cnt), 0) FROM (SELECT count(*) AS cnt FROM temp.main.$state " +
                        "GROUP BY grp HAVING count(*) > 1 AND max(clen) >= $offset)",
                )
            if (tied == 0L) break
            window = (WINDOW_BUDGET_CHARS / tied).coerceIn(MIN_WINDOW_CHARS, MAX_WINDOW_CHARS)
        }
        // The next key's passes carry no length.
        createTemp("CREATE TEMP TABLE $next AS SELECT seq, grp, rid FROM temp.main.$state ORDER BY seq ASC")
        advanceState()
    }

    private fun firstWindow(
        column: String,
        window: Long,
    ) = createTemp(
        "CREATE TEMP TABLE $next AS WITH extracted AS (" +
            "SELECT st.seq, st.grp, $ALIGNED_RID, encode(substr($column, 1, $window)) AS pfx, " +
            "coalesce(length($column), -1)::BIGINT AS clen FROM temp.main.$state AS st POSITIONAL JOIN $relation" +
            ")$RANK_BY_PREFIX",
    )

    /** The marks are a table of their own first, so the join with the relation stays a streaming one over base tables. */
    private fun laterWindow(
        column: String,
        offset: Long,
        window: Long,
    ) {
        createTemp(
            "CREATE TEMP TABLE $marked AS WITH gstats AS (" +
                "SELECT grp, (count(*) > 1 AND max(clen) >= $offset) AS active FROM temp.main.$state GROUP BY grp" +
                ") SELECT st.seq, st.grp, st.rid, st.clen, g.active " +
                "FROM temp.main.$state AS st JOIN gstats AS g USING (grp) ORDER BY st.seq ASC",
        )
        createTemp(
            "CREATE TEMP TABLE $next AS WITH extracted AS (" +
                "SELECT st.seq, st.grp, $ALIGNED_RID, st.clen, " +
                "CASE WHEN st.active THEN encode(substr($column, $offset, $window)) ELSE NULL::BLOB END AS pfx " +
                "FROM temp.main.$marked AS st POSITIONAL JOIN $relation" +
                ")$RANK_BY_PREFIX",
        )
        calls.run("DROP TABLE temp.main.$marked")
    }

    private fun advanceState() {
        calls.run("DROP TABLE temp.main.$state")
        calls.run("ALTER TABLE temp.main.$next RENAME TO $state")
        checkScratch()
    }

    private fun finishOrder() {
        createTemp(
            "CREATE TEMP TABLE $ordered AS " +
                "SELECT (row_number() OVER (ORDER BY grp ASC, rid ASC) - 1)::BIGINT AS ord, rid FROM temp.main.$state",
        )
        calls.run("DROP TABLE temp.main.$state")
        checkScratch()
    }

    /** Rows per batch from the widest row: [MAX_BATCH_ROWS] at most, one when a single row is past the byte target. */
    private fun batchRows(): Long {
        val widths =
            columns.mapIndexedNotNull { index, column ->
                when (baseType(column.nativeType)) {
                    in TEXT_TYPES -> "coalesce(strlen(__dp_p.${aliases[index]}), 0)"
                    in BINARY_TYPES -> "coalesce(octet_length(__dp_p.${aliases[index]}), 0)"
                    else -> null
                }
            }
        if (widths.isEmpty()) return MAX_BATCH_ROWS
        val widest = calls.long("SELECT coalesce(max(${widths.joinToString(" + ")}), 0) FROM $relation")
        return (BATCH_BYTES / maxOf(1L, widest)).coerceIn(1L, MAX_BATCH_ROWS)
    }

    private fun baseType(nativeType: String) = nativeType.uppercase(Locale.ROOT).substringBefore('(').trim()

    private fun openEmpty(): ResultSet {
        checkScratch()
        return calls.call {
            calls.statements.fresh().executeQuery("SELECT * FROM $table WHERE FALSE")
        }
    }

    private fun openBatch(
        from: Long,
        until: Long,
    ): ResultSet {
        checkScratch()
        return calls.call {
            calls.statements.fresh().executeQuery(
                "WITH __dp_slice AS (SELECT ord, rid FROM temp.main.$ordered WHERE ord >= $from AND ord < $until), " +
                    "__dp_matched AS (SELECT __dp_p.rowid AS __dp_rid, ${aliases.joinToString(",")} FROM $relation " +
                    "WHERE __dp_p.rowid IN (SELECT rid FROM __dp_slice)) " +
                    "SELECT ${aliases.joinToString(", ") { "m.$it" }} " +
                    "FROM __dp_slice AS o JOIN __dp_matched AS m ON m.__dp_rid = o.rid ORDER BY o.ord ASC",
            )
        }
    }

    /**
     * Runs whatever the run's state: a cancelled run refuses every registered call, so the drops go through a statement
     * the registry never sees. A failure here is attached to [primary], or thrown when the scan itself succeeded.
     */
    private fun cleanUp(
        batches: OrderedBatches?,
        primary: Throwable?,
    ) {
        val failures = mutableListOf<Throwable>()
        attempt(failures) { batches?.closeDirect() }
        attempt(failures) { calls.statements.closeActive() }
        attempt(failures) {
            calls.statements.cleanup()?.use { statement: Statement ->
                listOf(next, marked, state, ordered).forEach { name ->
                    attempt(failures) { statement.execute("DROP TABLE IF EXISTS temp.main.$name") }
                }
            }
        }
        val first = failures.firstOrNull() ?: return
        failures.drop(1).forEach { if (it !== first) first.addSuppressed(it) }
        if (primary == null) throw (first as? SQLException)?.let(calls.classify) ?: first
        if (first !== primary) primary.addSuppressed(first)
    }

    @Suppress("TooGenericExceptionCaught") // every step runs; cleanUp reports what failed
    private inline fun attempt(
        failures: MutableList<Throwable>,
        step: () -> Unit,
    ) {
        try {
            step()
        } catch (failure: Throwable) {
            failures += failure
        }
    }

    /**
     * One forward cursor over the batches, the only thing the consumer sees: at most one batch is open, the next one
     * opens when the last row of the current one was read. Columns carry the author's original labels. Positional
     * questions other than [ResultSet.next] (`getRow`, `isLast`) are answered by the open batch.
     */
    private inner class OrderedBatches(
        private val rowCount: Long,
        private val batchRows: Long,
    ) {
        private var until = minOf(rowCount, batchRows)
        private var open: ResultSet? = if (rowCount == 0L) openEmpty() else openBatch(0, until)

        val cursor: ResultSet =
            proxy(ResultSet::class.java) { self, method, args ->
                when (method.name) {
                    "next" -> next()
                    "close" -> close()
                    "isClosed" -> open == null
                    "getMetaData" -> labelled(calls.call { current().metaData })
                    "findColumn" -> position(args[0] as String)
                    "unwrap" -> throw SQLException("an ordered append cursor does not unwrap")
                    "isWrapperFor" -> (args[0] as Class<*>).isInstance(self)
                    else -> delegate(method, args)
                }
            }

        private fun current(): ResultSet = open ?: throw SQLException("the append's cursor is closed")

        private fun next(): Boolean {
            if (open == null) return false
            while (!calls.call { current().next() }) {
                close()
                checkScratch()
                if (until >= rowCount) return false
                val from = until
                until = minOf(rowCount, from + batchRows)
                open = openBatch(from, until)
            }
            return true
        }

        fun close() {
            val closing = open ?: return
            open = null
            calls.call {
                closing.close()
                calls.statements.closeActive()
            }
        }

        fun closeDirect() {
            val closing = open ?: return
            open = null
            closing.close()
        }

        /** A column asked for by label is asked for by position: the batch's own labels are the generated ones. */
        @Suppress("SpreadOperator") // the reflective lookup takes the parameter types as varargs
        private fun delegate(
            method: Method,
            args: Array<Any?>,
        ): Any? {
            val label = args.firstOrNull() as? String
            if (label == null || method.parameterTypes[0] != String::class.java) return calls.call { invoke(method, current(), args) }
            val types = method.parameterTypes.clone().also { it[0] = Int::class.java }
            val byPosition = ResultSet::class.java.getMethod(method.name, *types)
            val positioned = args.clone().also { it[0] = position(label) }
            return calls.call { invoke(byPosition, current(), positioned) }
        }

        private fun position(label: String): Int {
            val index = columns.indexOfFirst { folded(it.name) == folded(label) }
            if (index < 0) throw SQLException("the append's relation has no column with the requested label")
            return index + 1
        }

        private fun labelled(metadata: ResultSetMetaData): ResultSetMetaData =
            proxy(ResultSetMetaData::class.java) { _, method, args ->
                when (method.name) {
                    "getColumnLabel", "getColumnName" -> columns[(args[0] as Int) - 1].name
                    else -> calls.call { invoke(method, metadata, args) }
                }
            }
    }

    private companion object {
        /** The batch's target for text and binary values; a wider single row is a batch of its own. */
        const val BATCH_BYTES = 8L * 1024 * 1024
        const val MAX_BATCH_ROWS = 256L
        const val FIRST_WINDOW_CHARS = 256L
        const val MIN_WINDOW_CHARS = 64L
        const val MAX_WINDOW_CHARS = 4096L

        /** Characters a later window reads over all tied rows, as far as [MIN_WINDOW_CHARS] allows. */
        const val WINDOW_BUDGET_CHARS = 32L * 1024 * 1024
        val TEXT_TYPES = setOf("VARCHAR", "TEXT", "STRING", "CHAR", "BPCHAR")
        val BINARY_TYPES = setOf("BLOB", "BYTEA", "VARBINARY", "BINARY")

        const val ALIGNED_RID =
            "CASE WHEN st.rid = __dp_p.rowid THEN st.rid ELSE error('append order lost its row alignment') END AS rid"
        const val RANK_BY_PREFIX =
            ", ranked AS (SELECT seq, rid, clen, (dense_rank() OVER (ORDER BY grp ASC, pfx ASC NULLS FIRST) - 1)::BIGINT AS grp " +
                "FROM extracted) SELECT seq, grp, rid, clen FROM ranked ORDER BY seq ASC"

        /** ASCII only, as the engine matches identifiers. */
        fun folded(name: String) = String(CharArray(name.length) { i -> name[i].let { if (it in 'A'..'Z') it.lowercaseChar() else it } })

        /** A JDK proxy of [type]; [Object]'s own methods are answered by identity and never reach the driver. */
        fun <T> proxy(
            type: Class<T>,
            answer: (self: Any, method: Method, args: Array<Any?>) -> Any?,
        ): T =
            type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
                    when {
                        method.declaringClass != Any::class.java -> answer(self, method, args ?: emptyArray())
                        method.name == "equals" -> self === args[0]
                        method.name == "hashCode" -> System.identityHashCode(self)
                        else -> "ordered append ${type.simpleName}"
                    }
                },
            )

        /** The driver's own exception, never reflection's wrapper around it. */
        @Suppress("SpreadOperator") // Method.invoke takes the call's arguments as varargs
        fun invoke(
            method: Method,
            target: Any,
            args: Array<Any?>,
        ): Any? =
            try {
                method.invoke(target, *args)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
    }
}
