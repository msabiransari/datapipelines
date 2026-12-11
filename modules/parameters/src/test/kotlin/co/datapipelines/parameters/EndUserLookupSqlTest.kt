package co.datapipelines.parameters

import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.LogicalType
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class EndUserLookupSqlTest {
    @Test
    fun `ordered SQL may bind search repeatedly`() {
        val sql = "SELECT :search AS value, :search AS display_value ORDER BY value"

        val inspection = EndUserLookupSql.inspect(sql, Dialect.POSTGRES)

        inspection.bindsValid shouldBe true
        inspection.ordered shouldBe true
        inspection.query?.sql shouldBe sql
    }

    @Test
    fun `ordered SQL needs at least one search bind and permits no foreign binds`() {
        val missing = "SELECT ':search' AS value ORDER BY value"
        val foreign = "SELECT :search AS value, :other AS display_value ORDER BY value"

        EndUserLookupSql.inspect(missing, Dialect.POSTGRES) shouldBe EndUserLookupSql.Inspection(null, bindsValid = false, ordered = true)
        EndUserLookupSql.inspect(foreign, Dialect.POSTGRES) shouldBe EndUserLookupSql.Inspection(null, bindsValid = false, ordered = true)
    }

    @Test
    fun `a valid search bind without ordering cannot produce a query`() {
        val sql = "SELECT :search AS value, 'ORDER BY value' AS display_value"

        EndUserLookupSql.inspect(sql, Dialect.POSTGRES) shouldBe EndUserLookupSql.Inspection(null, bindsValid = true, ordered = false)
    }

    @Test
    fun `both text column orders report their own indices`() {
        val value = ColumnSchema("value", LogicalType.STRING)
        val displayValue = ColumnSchema("display_value", LogicalType.STRING)

        EndUserLookupSql.metadata(listOf(value, displayValue)) shouldBe
            EndUserLookupSql.Metadata.Valid(EndUserLookupSql.Columns(value = 0, displayValue = 1))
        EndUserLookupSql.metadata(listOf(displayValue, value)) shouldBe
            EndUserLookupSql.Metadata.Valid(EndUserLookupSql.Columns(value = 1, displayValue = 0))
    }

    @Test
    fun `bad names and arity take precedence over bad types`() {
        val value = ColumnSchema("value", LogicalType.BOOLEAN)
        val displayValue = ColumnSchema("display_value", LogicalType.STRING)
        val extra = ColumnSchema("extra", LogicalType.STRING)
        val columnsError = EndUserLookupSql.Metadata.Invalid(EndUserLookupSql.MetadataProblem.COLUMNS)

        EndUserLookupSql.metadata(listOf(value, extra)) shouldBe columnsError
        EndUserLookupSql.metadata(listOf(value, displayValue, extra)) shouldBe columnsError
        EndUserLookupSql.metadata(listOf(value, displayValue)) shouldBe
            EndUserLookupSql.Metadata.Invalid(EndUserLookupSql.MetadataProblem.TYPE)
    }
}
