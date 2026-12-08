package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityEnginePolicy
import co.datapipelines.staging.StageObserver
import co.datapipelines.staging.StageResult
import co.datapipelines.staging.Staging
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import java.sql.ResultSet

/**
 * H2 staging binds fetched rows as well as authored positional parameters. Check the values as the
 * staging drain reads them so it can retain its own mapping, batching and partial-table rollback.
 */
internal class IdentitySafeStaging(
    private val staging: Staging,
    private val identity: IdentityBind,
) : Staging by staging {
    override suspend fun stage(
        resultSet: ResultSet,
        tableName: String,
        sourceDialect: Dialect,
        observer: StageObserver,
    ): StageResult = staging.stage(checkedCursor(resultSet), tableName, sourceDialect, observer)

    override suspend fun stageRows(
        tableName: String,
        columns: List<ColumnSchema>,
        rows: Sequence<List<Any?>>,
        observer: StageObserver,
    ): StageResult = staging.stageRows(tableName, columns, rows.onEach { it.forEach(::checkValue) }, observer)

    private fun checkedCursor(cursor: ResultSet): ResultSet =
        object : ResultSet by cursor {
            override fun getString(columnIndex: Int): String? = cursor.getString(columnIndex).also(::checkValue)

            override fun getString(columnLabel: String): String? = cursor.getString(columnLabel).also(::checkValue)
        }

    private fun checkValue(value: Any?) {
        if (value == identity.value) throw IdentityEnginePolicy.h2Refusal()
    }
}
