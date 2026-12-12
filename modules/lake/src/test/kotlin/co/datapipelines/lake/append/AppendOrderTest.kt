package co.datapipelines.lake.append

import co.datapipelines.pipeline.LakeOrderKey
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.iceberg.NullOrder
import org.apache.iceberg.Schema
import org.apache.iceberg.SortOrder
import org.apache.iceberg.expressions.Expressions
import org.apache.iceberg.types.Types
import org.junit.jupiter.api.Test

/**
 * #968 D2, D4, D6: the one value an append's scan order and its files' stamp are read from. Pure: no catalog,
 * no engine. O8 is the floating-column key (#971: admitted with the signed-zero tie-breaker), called directly.
 */
class AppendOrderTest {
    @Test
    fun `D2 - keys follow the sort order and take each source field's staged position`() {
        val order =
            SortOrder
                .builderFor(SCHEMA)
                .asc("region", NullOrder.NULLS_FIRST)
                .asc("score", NullOrder.NULLS_FIRST)
                .build()
        // Staged order: score at 2, region at 4; field ids 3 and 12 and schema indexes 1 and 2 are all different.
        AppendOrder.keys(order, bindings(region = 4, score = 2)) shouldBe listOf(LakeOrderKey(4, binaryText = true), LakeOrderKey(2))
    }

    @Test
    fun `D2 - a sort column the delivery does not supply is skipped`() {
        val order =
            SortOrder
                .builderFor(SCHEMA)
                .asc("region", NullOrder.NULLS_FIRST)
                .asc("score", NullOrder.NULLS_FIRST)
                .build()
        AppendOrder.keys(order, bindings(region = null, score = 1)) shouldBe listOf(LakeOrderKey(1))
        AppendOrder.keys(order, bindings(region = 3, score = null)) shouldBe listOf(LakeOrderKey(3, binaryText = true))
    }

    @Test
    fun `D4 - a sorted table's value stamps the table's order, a legacy table's stamps unsorted with no keys`() {
        val order = SortOrder.builderFor(SCHEMA).asc("score", NullOrder.NULLS_FIRST).build()
        val sorted = AppendOrder.of(order, bindings(region = 4, score = 2))
        sorted.stamp shouldBe order
        sorted.keys shouldBe listOf(LakeOrderKey(2))
        val legacy = AppendOrder.of(SortOrder.unsorted(), bindings(region = 4, score = 2))
        legacy.stamp shouldBe SortOrder.unsorted()
        legacy.keys shouldBe emptyList()
    }

    /**
     * Round 2 correction C1 and #971: each flag of a key is set from the table's field type. [LakeOrderKey.binaryText]
     * on a string sort field and on no other admitted type (the engine refuses to collate a non-string column, so a
     * wrong flag would fail every append to that table); [LakeOrderKey.signedZeroTieBreak] on a `FLOAT` or `DOUBLE`
     * field and on no other (the engine refuses `signbit` on text, but a numeric column would take it silently).
     */
    @Test
    fun `C1 - a string key compares code points, a floating key breaks the signed-zero tie, no other type sets either`() {
        val types =
            mapOf(
                "boolean" to Types.BooleanType.get(),
                "int" to Types.IntegerType.get(),
                "long" to Types.LongType.get(),
                "float" to Types.FloatType.get(),
                "double" to Types.DoubleType.get(),
                "decimal" to Types.DecimalType.of(10, 2),
                "string" to Types.StringType.get(),
                "date" to Types.DateType.get(),
                "time" to Types.TimeType.get(),
                "timestamp" to Types.TimestampType.withoutZone(),
                "timestamptz" to Types.TimestampType.withZone(),
            )
        val flags =
            types.mapValues { (_, type) ->
                val schema = Schema(Types.NestedField.optional(21, "v", type))
                val binding = AppendColumnBinding(schema.findField(21), 2, type.asPrimitiveType())
                AppendOrder.keys(SortOrder.builderFor(schema).asc("v", NullOrder.NULLS_FIRST).build(), listOf(binding)).single()
            }
        flags shouldBe
            types.mapValues { (name, _) ->
                LakeOrderKey(2, binaryText = name == "string", signedZeroTieBreak = name == "float" || name == "double")
            }
    }

    @Test
    fun `O8 - a double sort column is a key with the signed-zero tie-breaker, in the order's place`() {
        val order =
            SortOrder
                .builderFor(SCHEMA)
                .asc("approx", NullOrder.NULLS_FIRST)
                .asc("score", NullOrder.NULLS_FIRST)
                .build()
        AppendOrder.keys(order, bindings(region = 4, score = 2, approx = 1)) shouldBe
            listOf(LakeOrderKey(1, signedZeroTieBreak = true), LakeOrderKey(2))
    }

    @Test
    fun `O8 - a float sort column is a key with the tie-breaker when supplied, and skipped when the delivery leaves it out`() {
        val order =
            SortOrder
                .builderFor(SCHEMA)
                .asc("ratio", NullOrder.NULLS_FIRST)
                .asc("approx", NullOrder.NULLS_FIRST)
                .build()
        AppendOrder.keys(order, bindings(region = 4, score = 2, approx = 1, ratio = 5)) shouldBe
            listOf(LakeOrderKey(5, signedZeroTieBreak = true), LakeOrderKey(1, signedZeroTieBreak = true))
        AppendOrder.keys(order, bindings(region = 4, score = 2, approx = 1)) shouldBe listOf(LakeOrderKey(1, signedZeroTieBreak = true))
        AppendOrder.keys(order, bindings(region = 4, score = 2)) shouldBe emptyList()
    }

    @Test
    fun `D6 - descending, nulls last and a transform each fail naming the field`() {
        val orders =
            listOf(
                SortOrder.builderFor(SCHEMA).desc("score", NullOrder.NULLS_FIRST).build(),
                SortOrder.builderFor(SCHEMA).asc("score", NullOrder.NULLS_LAST).build(),
                SortOrder.builderFor(SCHEMA).asc(Expressions.bucket<Int>("score", 4), NullOrder.NULLS_FIRST).build(),
            )
        orders.forEach { order ->
            val refused = shouldThrow<IllegalStateException> { AppendOrder.keys(order, bindings(region = 4, score = 2)) }
            refused.message shouldContain "'score'"
        }
    }

    private fun bindings(
        region: Int?,
        score: Int?,
        approx: Int? = null,
        ratio: Int? = null,
    ): List<AppendColumnBinding> =
        SCHEMA.columns().map { field ->
            val index =
                when (field.name()) {
                    "id" -> 3
                    "region" -> region
                    "score" -> score
                    "approx" -> approx
                    "ratio" -> ratio
                    else -> null
                }
            AppendColumnBinding(field, index, index?.let { field.type().asPrimitiveType() })
        }

    private companion object {
        val SCHEMA =
            Schema(
                Types.NestedField.required(7, "id", Types.LongType.get()),
                Types.NestedField.optional(3, "region", Types.StringType.get()),
                Types.NestedField.optional(12, "score", Types.IntegerType.get()),
                Types.NestedField.optional(5, "approx", Types.DoubleType.get()),
                Types.NestedField.optional(9, "ratio", Types.FloatType.get()),
            )
    }
}
