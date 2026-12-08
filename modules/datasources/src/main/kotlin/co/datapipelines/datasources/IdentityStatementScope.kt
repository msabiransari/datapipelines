package co.datapipelines.datasources

/**
 * Marks the thread performing work that can expose an identity in JDBC diagnostics, including execution and cleanup.
 *
 * Inside that window a JDBC driver or pool may format the bound value into its own diagnostics before any product code
 * sees a return: the PostgreSQL driver's protocol trace (`FE=> Bind`, JUL `FINEST`), its error response, and Hikari's
 * WARN that attaches the raw `SQLException` when it marks a connection broken. Those events reach the application's
 * Logback through the JUL bridge or SLF4J on this thread. The log filter reads [active] for picker work and [strict]
 * for pipeline and history work. The strict window also covers ordinary Spring binds and raw cleanup exceptions.
 *
 * Closing a nested window restores the previous policy. A worker must enter the window again when it takes over a call.
 */
object IdentityStatementScope {
    private val depth = ThreadLocal<Int>()
    private val jdbc = ThreadLocal<JdbcScope>()

    private class JdbcScope(
        val identity: IdentityBind?,
    )

    /** Whether the current thread is inside an identity-bearing statement's window. */
    val active: Boolean get() = strict || (depth.get() ?: 0) > 0

    /** This JDBC path can use Spring's normal binder and can report raw exceptions through product loggers. */
    val strict: Boolean get() = jdbc.get() != null

    /** Positional identity used for engine policy. History workers need only the strict logging policy. */
    val boundIdentity: IdentityBind? get() = jdbc.get()?.identity

    /** Installs the strict window on the performing thread. The caller closes it on that same thread. */
    fun enterJdbc(identity: IdentityBind? = null): AutoCloseable {
        val previous = jdbc.get()
        jdbc.set(JdbcScope(identity ?: previous?.identity))
        return AutoCloseable {
            if (previous == null) jdbc.remove() else jdbc.set(previous)
        }
    }

    /** Runs blocking JDBC, including its resource release, under the strict policy when required. */
    fun <T> aroundJdbc(
        protected: Boolean,
        block: () -> T,
    ): T = if (protected) enterJdbc().use { block() } else block()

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
