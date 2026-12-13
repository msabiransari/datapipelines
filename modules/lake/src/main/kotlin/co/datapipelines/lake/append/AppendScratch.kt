package co.datapipelines.lake.append

import java.sql.ResultSet
import java.time.Instant

/**
 * The append writer's scratch (design record 2026-12-11 R5, R6; #1265): a neutral port, so `modules/lake` names no
 * staging or driver type (D6). The production adapter (`TrustedAppendScratch`, web) opens a sub-scratch writer
 * database inside the delivery's reservation — file-backed, one thread, insertion order preserved, UTC, its own memory
 * limit — and runs the lake's SQL on it; the lake builds every statement and decodes every result.
 *
 * [open] is called once per delivery ([ManagedLakeAppendPort]), with the delivery's reservation and deadline; the
 * adapter may defer creating the database until the first [AppendScratchSession.stage]. Not a `fun interface`: appended
 * last to constructors whose callers pass a trailing lambda, it must never bind one silently.
 */
interface AppendScratchPort {
    fun open(
        reservation: AutoCloseable,
        deadline: Instant,
    ): AppendScratchSession
}

/**
 * One delivery's writer database. [ParquetAppendWriter] serializes each target's whole stage/copy/clear sequence
 * per session. [close] refuses new work and never waits for an admitted operation or the target lock.
 */
interface AppendScratchSession : AutoCloseable {
    /**
     * Runs [createSql] (the staged table's DDL), then hands [feed] a sink taking one row per call: the partition ordinal
     * and the schema-ordered values as JDK types. Every fed row is flushed and the sink is closed before this returns.
     */
    fun stage(
        createSql: String,
        feed: ((Int, List<Any?>) -> Unit) -> Unit,
    )

    /**
     * Executes [sql] (a `COPY … RETURN_STATS true`) with a timeout from the delivery's deadline and hands its live result
     * to [consume] exactly once; the cursor is closed before this returns.
     */
    fun copy(
        sql: String,
        consume: (ResultSet) -> Unit,
    )

    /** Drops the staged table if it exists, also after a failed [stage]. A failure here forbids further use. */
    fun clear()

    /** Requests shutdown once. An admitted operation keeps its resources until it exits. */
    override fun close()
}
