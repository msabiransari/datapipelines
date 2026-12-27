package co.datapipelines.application.oauth

import co.datapipelines.auth.business.BusinessClientRow
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import javax.sql.DataSource

/**
 * What the issuer's own reads of a browser client's registration say (#1239). While [origin] is set, every such read of the
 * replicas answers that origin and nothing else is different: the stored row, its entry and every registry command keep the
 * real one. So a case can move the registration at one moment and be sure that only the registration can refuse.
 */
internal class RegistrationSwitch {
    @Volatile var origin: String? = null

    fun over(dataSource: DataSource): JdbcTemplate =
        object : JdbcTemplate(dataSource) {
            override fun <T> query(
                sql: String,
                rowMapper: RowMapper<T>,
                vararg args: Any?,
            ): List<T> = super.query(sql, rowMapper, *args).map(::seen)
        }

    @Suppress("UNCHECKED_CAST")
    private fun <T> seen(row: T): T {
        val switched = origin ?: return row
        return if (row is BusinessClientRow && row.browserOrigin != null) row.copy(browserOrigin = switched) as T else row
    }
}
