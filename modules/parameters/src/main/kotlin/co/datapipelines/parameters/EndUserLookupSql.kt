package co.datapipelines.parameters

import co.datapipelines.templates.DialectBindLexer
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType

/** A rendered lookup has one name in its bind namespace and always returns rows in database order. */
class EndUserLookupSql private constructor(
    internal val sql: String,
) {
    fun task(
        runner: SelectorRunner,
        datasource: String,
        search: String,
        maxRows: Int,
        resolver: DatasourceResolver,
    ): SelectorTask = runner.lookupTask(datasource, this, search, maxRows, resolver)

    sealed interface Inspection {
        data class Accepted(
            val query: EndUserLookupSql,
        ) : Inspection

        enum class Refused : Inspection {
            BINDS,
            ORDER,
        }
    }

    /** Indices in the driver's result order, keyed by their canonical meaning. */
    data class Columns(
        val value: Int,
        val displayValue: Int,
    )

    enum class MetadataProblem(val reason: String) {
        COLUMNS("columns"),
        TYPE("type"),
    }

    sealed interface Metadata {
        data class Valid(val columns: Columns) : Metadata
        data class Invalid(val problem: MetadataProblem) : Metadata
    }

    companion object {
        const val SEARCH_BIND = "search"

        fun inspect(sql: String, dialect: Dialect): Inspection {
            val tokens = DialectBindLexer.scan(sql, dialect)
            return when {
                !tokens.complete || tokens.placeholders.isNotEmpty() ||
                    tokens.binds.mapTo(mutableSetOf()) { it.name } != setOf(SEARCH_BIND) -> Inspection.Refused.BINDS

                !SqlClauseText.containsOrderBy(sql) -> Inspection.Refused.ORDER
                else -> Inspection.Accepted(EndUserLookupSql(sql))
            }
        }

        fun metadata(schema: List<ColumnSchema>): Metadata {
            val names = schema.map { it.name.lowercase() }
            val value = names.indexOf("value")
            val displayValue = names.indexOf("display_value")
            return when {
                names.size != 2 || value < 0 || displayValue < 0 -> Metadata.Invalid(MetadataProblem.COLUMNS)
                schema.any { it.type != LogicalType.STRING } -> Metadata.Invalid(MetadataProblem.TYPE)
                else -> Metadata.Valid(Columns(value, displayValue))
            }
        }
    }
}
