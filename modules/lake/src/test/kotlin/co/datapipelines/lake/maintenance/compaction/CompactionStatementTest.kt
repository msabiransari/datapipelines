package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.parquet.DuckDbParquetCopy
import co.datapipelines.lake.parquet.ReturnedParquetHarness.Companion.PROFILE
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.apache.iceberg.DataFiles
import org.apache.iceberg.PartitionSpec
import org.apache.iceberg.Schema
import org.apache.iceberg.SortOrder
import org.apache.iceberg.types.Types
import org.junit.jupiter.api.Test
import java.sql.ResultSet
import java.util.UUID

/**
 * #969 D6 and #1264 R4, the statement as text (Security: integers, a closed type vocabulary and validated, quoted
 * column names only; the file list bound). The engine side is the integration classes'.
 */
class CompactionStatementTest {
    private val schema =
        Schema(
            Types.NestedField.optional(1, "k", Types.StringType.get()),
            Types.NestedField.optional(2, "flag", Types.BooleanType.get()),
            Types.NestedField.optional(3, "i", Types.IntegerType.get()),
            Types.NestedField.optional(4, "l", Types.LongType.get()),
            Types.NestedField.optional(5, "f", Types.FloatType.get()),
            Types.NestedField.optional(6, "d", Types.DoubleType.get()),
            Types.NestedField.optional(7, "n", Types.DecimalType.of(30, 6)),
            Types.NestedField.optional(8, "bin", Types.BinaryType.get()),
            Types.NestedField.optional(9, "day", Types.DateType.get()),
            Types.NestedField.optional(10, "at", Types.TimeType.get()),
            Types.NestedField.optional(11, "ts", Types.TimestampType.withZone()),
        )

    @Test
    fun `the map reads every column by field id and a closed type, each projected under its applied name, one bound parameter`() {
        val order =
            SortOrder
                .builderFor(schema)
                .asc("k")
                .asc("ts")
                .build()
        val statement = CompactionStatement.of(schema, order)

        statement.sql shouldBe
            "SELECT c1 AS \"k\", c2 AS \"flag\", c3 AS \"i\", c4 AS \"l\", c5 AS \"f\", c6 AS \"d\", c7 AS \"n\", c8 AS \"bin\", " +
            "c9 AS \"day\", c10 AS \"at\", c11 AS \"ts\" FROM read_parquet(?, schema = MAP {" +
            "1: {name: 'c1', type: 'VARCHAR', default_value: NULL}, 2: {name: 'c2', type: 'BOOLEAN', default_value: NULL}, " +
            "3: {name: 'c3', type: 'INTEGER', default_value: NULL}, 4: {name: 'c4', type: 'BIGINT', default_value: NULL}, " +
            "5: {name: 'c5', type: 'FLOAT', default_value: NULL}, 6: {name: 'c6', type: 'DOUBLE', default_value: NULL}, " +
            "7: {name: 'c7', type: 'DECIMAL(30,6)', default_value: NULL}, 8: {name: 'c8', type: 'BLOB', default_value: NULL}, " +
            "9: {name: 'c9', type: 'DATE', default_value: NULL}, 10: {name: 'c10', type: 'TIME', default_value: NULL}, " +
            "11: {name: 'c11', type: 'TIMESTAMPTZ', default_value: NULL}}, hive_partitioning = false) " +
            "ORDER BY #1 COLLATE \"binary\" ASC NULLS FIRST, 11 ASC NULLS FIRST"
        statement.sql.count { it == '?' } shouldBe 1
        statement.sql.count { it == '\'' } shouldBe 2 * (11 + 11)
        statement.sql.count { it == '"' } shouldBe 2 * 11 + 2
        statement.stamp shouldBe order
        statement.bindings.map { it.sourceIndex } shouldBe (1..11).toList()
    }

    @Test
    fun `G9 - a column name outside the managed grammar refuses the statement before any text exists, never repeating it`() {
        val hostile = "k'); DROP TABLE x; --"
        for (name in listOf(hostile, "Upper", "with space", "quote\"d", "x".repeat(64))) {
            val bad =
                Schema(Types.NestedField.optional(1, "ok", Types.LongType.get()), Types.NestedField.optional(2, name, Types.LongType.get()))
            val refused = shouldThrow<IllegalArgumentException> { CompactionStatement.of(bad, SortOrder.unsorted()) }
            refused.message.orEmpty() shouldContain "not a valid managed column name"
            refused.message.orEmpty() shouldNotContain name
        }
    }

    @Test
    fun `a legacy table with no sort order is merged only - no ORDER BY, stamped unsorted`() {
        val statement = CompactionStatement.of(schema, SortOrder.unsorted())
        statement.sql shouldEndWith "hive_partitioning = false)"
        statement.sql shouldNotContain "ORDER BY"
        statement.stamp.isUnsorted shouldBe true
    }

    @Test
    fun `T2 - an input in the run's output scope is refused before COPY`() {
        val location = "s3://bucket/ns/table"
        val runId = UUID.randomUUID()
        val path = "${DuckDbParquetCopy.outputScope(location, runId)}0/x.parquet"
        val file =
            DataFiles
                .builder(PartitionSpec.unpartitioned())
                .withPath(path)
                .withRecordCount(1)
                .withFileSizeInBytes(1)
                .build()
        val pinned = PinnedTable(mockk { every { location() } returns location }, 1, listOf(file), 0)
        val statement = CompactionStatement.of(schema, SortOrder.unsorted())
        var calls = 0
        val session =
            object : CompactionScratchSession {
                override fun copy(
                    sql: String,
                    files: List<String>,
                    consume: (ResultSet) -> Unit,
                ): Long {
                    calls++
                    error("COPY ran before rejecting the input in the output scope")
                }

                override fun diskBytes(): Long = 0

                override fun close() = Unit
            }

        val failure =
            shouldThrow<IllegalStateException> {
                CompactionRewriter {}.write(pinned, listOf(file), statement, session, PROFILE, runId, 0L)
            }

        calls shouldBe 0
        failure.message.orEmpty() shouldContain "input is inside the run's output scope"
        failure.message.orEmpty() shouldNotContain path
    }

    @Test
    fun `a floating sort column orders with the signed-zero tie-breaker, and a type outside the vocabulary is a defect`() {
        val double = CompactionStatement.of(schema, SortOrder.builderFor(schema).asc("d").build())
        double.sql shouldEndWith "hive_partitioning = false) ORDER BY #6 ASC NULLS FIRST, (#6 = 0.0 AND NOT signbit(#6)) ASC"
        val float = CompactionStatement.of(schema, SortOrder.builderFor(schema).asc("f").build())
        float.sql shouldEndWith "hive_partitioning = false) ORDER BY #5 ASC NULLS FIRST, (#5 = 0.0 AND NOT signbit(#5)) ASC"
        val error = shouldThrow<IllegalStateException> { CompactionStatement.duckDbType(Types.UUIDType.get()) }
        error.message.orEmpty() shouldContain "cannot be compacted"
        shouldThrow<IllegalStateException> {
            CompactionStatement.of(Schema(Types.NestedField.optional(1, "s", Types.StructType.of())), SortOrder.unsorted())
        }
    }
}
