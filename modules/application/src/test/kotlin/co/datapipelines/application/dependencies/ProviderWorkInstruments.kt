package co.datapipelines.application.dependencies

import co.datapipelines.application.dependencies.ReleasePlanningSnapshotWorkTest.MutableClock
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Duration
import javax.sql.DataSource

/**
 * #523 r14 — the instruments the provider controls share: they count a pass's work THEMSELVES, independently of the walk's
 * meter, and move the clock where the control says. The r13 controls (`DashboardProviderWorkPostgresTest`,
 * `StoredBodyDecodeWorkPostgresTest`) keep their own copies.
 */
internal class Tally(
    private val clock: MutableClock,
    private val moveAt: Int?,
    private val by: Duration,
) {
    /** Elements taken since [armed] was set. */
    var visited = 0
        private set

    /** True once the clock moved, at the [moveAt]-th element taken. */
    var moved = false
        private set

    /** Off while a wrapped model is being built (a data class's copy may walk its lists); on for the provider's passes. */
    var armed = true

    /** One element taken by the pass under control. */
    fun take() {
        if (!armed) return
        if (++visited == moveAt) {
            moved = true
            clock.advance(by)
        }
    }
}

/** A list whose iterator calls [taken] for each element taken; equal to the plain list it wraps. */
internal class CountingList<T>(
    private val inner: List<T>,
    private val taken: () -> Unit,
) : List<T> by inner {
    override fun iterator(): Iterator<T> {
        val each = inner.iterator()
        return object : Iterator<T> {
            override fun hasNext(): Boolean = each.hasNext()

            override fun next(): T {
                if (!each.hasNext()) throw NoSuchElementException()
                taken()
                return each.next()
            }
        }
    }

    override fun equals(other: Any?): Boolean = inner == (if (other is CountingList<*>) other.inner else other)

    override fun hashCode(): Int = inner.hashCode()

    override fun toString(): String = inner.toString()
}

/**
 * The database side of one walk, observed through a [DataSource] proxy that the transaction manager, the ceiling and every
 * repository share (the ceiling's `SET LOCAL` needs the one data source the transaction is bound to): per statement whose
 * SQL contains [marker], the rows its result set advanced to and the [column] reads; [onRead] runs with the 1-based index
 * of each [column] read over the whole walk, BEFORE the read is delegated — a move there lands inside the read's bracket.
 */
internal class ObservedReads(
    target: DataSource,
    private val marker: String,
    private val column: String,
    private val onRead: (Int) -> Unit,
) {
    /** One marked statement as the database answered it. */
    class Statement {
        var rows = 0
        var reads = 0
    }

    val statements = mutableListOf<Statement>()
    private var reads = 0

    val dataSource: DataSource =
        proxy(target) { method, args ->
            if (method.name == "getConnection") connection(invoke(target, method, args) as Connection) else null
        }

    private fun connection(raw: Connection): Connection =
        proxy(raw) { method, args ->
            if (method.name == "prepareStatement") {
                val statement = invoke(raw, method, args) as PreparedStatement
                if (marker in checkNotNull(args)[0] as String) statement(statement) else statement
            } else {
                null
            }
        }

    private fun statement(raw: PreparedStatement): PreparedStatement =
        proxy(raw) { method, args ->
            if (method.name ==
                "executeQuery"
            ) {
                resultSet(invoke(raw, method, args) as ResultSet, Statement().also { statements += it })
            } else {
                null
            }
        }

    private fun resultSet(
        raw: ResultSet,
        statement: Statement,
    ): ResultSet =
        proxy(raw) { method, args ->
            when {
                method.name == "next" -> {
                    (invoke(raw, method, args) as Boolean).also { if (it) statement.rows++ }
                }

                method.name == "getString" && args?.get(0) == column -> {
                    statement.reads++
                    onRead(++reads)
                    invoke(raw, method, args)
                }

                else -> {
                    null
                }
            }
        }

    private companion object {
        /** A proxy of [target]'s interface that lets [intercept] answer a call (non-null) or passes it through. */
        inline fun <reified T : Any> proxy(
            target: T,
            crossinline intercept: (Method, Array<out Any?>?) -> Any?,
        ): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                intercept(method, args) ?: invoke(target, method, args)
            } as T

        fun invoke(
            target: Any,
            method: Method,
            args: Array<out Any?>?,
        ): Any? =
            try {
                method.invoke(target, *(args ?: emptyArray()))
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
    }
}
