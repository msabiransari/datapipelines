package co.datapipelines.datasources

import co.datapipelines.typesystem.Dialect
import java.sql.SQLException

/** Refuses identity binds on engines whose own diagnostics bypass the application's log filter. */
object IdentityEnginePolicy {
    /** Feature not supported. */
    const val REFUSED_SQL_STATE = "0A000"

    /** Use both the declared dialect and the JDBC subprotocol. A registration can disagree with its URL. */
    fun isH2(
        dialect: Dialect? = null,
        jdbcUrl: String? = null,
    ): Boolean = dialect == Dialect.H2 || jdbcUrl?.trimStart()?.startsWith("jdbc:h2:", ignoreCase = true) == true

    /** H2 can print its bound values to standard output or a trace file. */
    fun h2Refusal(): SQLException =
        SQLException("H2 does not receive the end user's id, so a statement that binds it is not run on it.", REFUSED_SQL_STATE)

    /** Executor policy for an identity-bearing bind, by registration and again at the physical statement. */
    fun executionRefusal(
        dialect: Dialect? = null,
        jdbcUrl: String? = null,
    ): SQLException? =
        when {
            isH2(dialect, jdbcUrl) -> {
                h2Refusal()
            }

            isMysql(dialect, jdbcUrl) -> {
                SQLException(
                    "MySQL Connector/J can write bound values outside application logging.",
                    REFUSED_SQL_STATE,
                )
            }

            else -> {
                null
            }
        }

    // Connector/J's default StandardLogger writes straight to stderr. JDBC options can enable
    // that path and the application filter cannot govern it.
    private fun isMysql(
        dialect: Dialect?,
        jdbcUrl: String?,
    ): Boolean =
        dialect == Dialect.MYSQL ||
            jdbcUrl?.trimStart()?.startsWith("jdbc:mysql:", ignoreCase = true) == true ||
            jdbcUrl?.trimStart()?.startsWith("jdbc:mysql+srv:", ignoreCase = true) == true
}
