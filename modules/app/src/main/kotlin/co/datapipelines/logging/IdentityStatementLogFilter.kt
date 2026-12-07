package co.datapipelines.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import co.datapipelines.datasources.IdentityStatementScope
import org.slf4j.Marker

/**
 * #1135 r4 F3 — the application's log boundary for a statement that binds an end user's id.
 *
 * While [IdentityStatementScope] marks the thread (the read-only lease prepares, binds, executes, closes or abandons an
 * identity-bearing statement), a JDBC driver or pool may format the bound value into its own diagnostics: the
 * PostgreSQL driver's protocol trace (`FE=> Bind`, JUL `FINEST`, bridged into Logback), its server error response, and
 * Hikari's WARN that attaches the raw `SQLException` when it marks a connection broken. The value is positional — no
 * key names it — so [LogRedactor]'s keyed redaction cannot recognise it.
 *
 * A turbo filter runs before an event is created or formatted and whatever level an operator configured, so inside the
 * window every event from a logger outside [ADMITTED] is refused. The product's own loggers stay (they never format
 * the value: the lease binds it outside Spring's binder and every product exception text that could carry it is withheld
 * before projection), and so does spring-jdbc's binder, whose TRACE line names only the statement's other, non-identity
 * values. Outside the window the filter is neutral: ordinary diagnostics are untouched.
 *
 * Declared in `logback-spring.xml`; it holds no state, so a configuration reload re-creates it without loss.
 */
class IdentityStatementLogFilter : TurboFilter() {
    override fun decide(
        marker: Marker?,
        logger: Logger,
        level: Level?,
        format: String?,
        params: Array<out Any?>?,
        t: Throwable?,
    ): FilterReply = if (IdentityStatementScope.active && !admitted(logger.name)) FilterReply.DENY else FilterReply.NEUTRAL

    internal companion object {
        /**
         * The loggers an identity-bearing statement's window still admits: the product's own, and spring-jdbc's
         * parameter binder (the lease binds the identity around it, #1135 r3 F3).
         */
        val ADMITTED = listOf("co.datapipelines.", "org.springframework.jdbc.core.StatementCreatorUtils")

        fun admitted(name: String): Boolean = ADMITTED.any { prefix -> name == prefix || name.startsWith(prefix) }
    }
}
