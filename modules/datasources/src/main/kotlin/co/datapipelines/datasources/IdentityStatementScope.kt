package co.datapipelines.datasources

/**
 * #1135 r4 F3 — marks the current thread while a statement that binds a person's identity ([IdentityBind]) is prepared,
 * bound, executed, closed or abandoned by [ReadOnlyStatementLease].
 *
 * Inside that window a JDBC driver or pool may format the bound value into its own diagnostics before any product code
 * sees a return: the PostgreSQL driver's protocol trace (`FE=> Bind`, JUL `FINEST`), its error response, and Hikari's
 * WARN that attaches the raw `SQLException` when it marks a connection broken. Those events reach the application's
 * Logback through the JUL bridge or SLF4J, on THIS thread. The application's log boundary (`app`'s
 * `IdentityStatementLogFilter`, declared in `logback-spring.xml`) reads [active] and refuses every such event from a
 * logger outside the product while the window is open — before the event is formatted, whatever level an operator set.
 *
 * Nested windows count, so an inner end never closes an outer one; a thread leaves no state behind once its outermost
 * window ends.
 */
object IdentityStatementScope {
    private val depth = ThreadLocal<Int>()

    /** Whether the current thread is inside an identity-bearing statement's window. */
    val active: Boolean get() = (depth.get() ?: 0) > 0

    /** Runs [block] inside the window when [identity] is true, else just runs it. */
    fun <T> around(
        identity: Boolean,
        block: () -> T,
    ): T {
        if (!identity) return block()
        depth.set((depth.get() ?: 0) + 1)
        try {
            return block()
        } finally {
            val remaining = (depth.get() ?: 1) - 1
            if (remaining == 0) depth.remove() else depth.set(remaining)
        }
    }
}
