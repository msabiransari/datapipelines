package co.datapipelines.datasources

import co.datapipelines.typesystem.Dialect
import java.sql.SQLException

/**
 * Shared helpers for the end-user identity fence. The 2026-12-08 ruling (#1124 r10) removed the
 * executor's bind refusals — Datapipelines' own logs, traces, events and records may carry the
 * id — so what remains is the read-only lease's H2 marker (#1135) and the dialect/subprotocol
 * detection it needs.
 */
object IdentityEnginePolicy {
    /** Feature not supported. */
    const val REFUSED_SQL_STATE = "0A000"

    /** Use both the declared dialect and the JDBC subprotocol. A registration can disagree with its URL. */
    fun isH2(
        dialect: Dialect? = null,
        jdbcUrl: String? = null,
    ): Boolean = dialect == Dialect.H2 || jdbcUrl?.trimStart()?.startsWith("jdbc:h2:", ignoreCase = true) == true

    /** The read-only lease's refusal for a statement H2 cannot serve without violating its contract (#1135). */
    fun h2Refusal(): SQLException =
        SQLException("H2 does not receive the end user's id, so a statement that binds it is not run on it.", REFUSED_SQL_STATE)
}
