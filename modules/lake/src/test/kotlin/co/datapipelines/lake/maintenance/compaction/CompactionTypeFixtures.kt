package co.datapipelines.lake.maintenance.compaction

import co.datapipelines.lake.definitions.LakeDefinitionFixtures.body
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.field
import co.datapipelines.lake.definitions.LakeDefinitionFixtures.partition
import org.apache.iceberg.transforms.Transforms
import org.apache.iceberg.types.Type
import org.apache.iceberg.types.Types
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Random

/**
 * #1264 B.3's inputs: the 11 types a managed column can hold (the definition vocabulary), each with a small pool of
 * partition values (the 33 admitted `(type, transform)` pairs) and a generator of many distinct values (the 10 sort
 * types: every type but `BINARY`). Signed zeros, NaN, infinities, pre-epoch instants and code-point-disagreeing strings
 * are in the pools and the generators.
 *
 * Named without the `Test` suffix so `verifyTestsExecuted` counts only real test classes.
 */
internal object CompactionTypeFixtures {
    /** One managed type: its label, its definition field attributes, its partition pool and its value generator. */
    class TypeCase(
        val label: String,
        val type: String,
        val attributes: List<Pair<String, Any?>>,
        /** The Iceberg type a definition gives this column (`LakeDefinitionBody`'s mapping). */
        val iceberg: Type,
        val pool: List<Any>,
        val generate: (Random) -> Any,
    ) {
        /** Table `(v <type>, pad BINARY)` sorted by `v`. */
        fun sortBody(): String = body(listOf(field(1, "v", type, *attributes.toTypedArray()), field(2, "pad", "BINARY")), sort = listOf(1))

        /** Table `(id BIGINTEGER required, v <type>)` sorted by `id`, partitioned by [transform] of `v`. */
        fun partitionBody(transform: String): String =
            body(
                listOf(field(1, "id", "BIGINTEGER", "required" to true), field(2, "v", type, *attributes.toTypedArray())),
                partition = listOf(partition(2, transform)),
                sort = listOf(1),
            )
    }

    private val UTC: ZoneOffset = ZoneOffset.UTC
    private const val NULL_ONE_IN = 20
    private const val MICROS_SPAN = 4_000_000_000_000_000L
    private const val SPECIAL_ONE_IN = 8

    /** Strings whose UTF-8 (code point) and UTF-16 orders disagree: U+FF61 sorts before U+1F600 by code point only. */
    private val STRINGS = listOf("｡", "😀", "a", "Z", "é", "")

    val TYPES: List<TypeCase> =
        listOf(
            TypeCase("boolean", "BOOLEAN", emptyList(), Types.BooleanType.get(), listOf(true, false)) { it.nextBoolean() },
            TypeCase("integer", "INTEGER", emptyList(), Types.IntegerType.get(), listOf(-7, 3, 12, 1000)) { it.nextInt() },
            TypeCase("long", "BIGINTEGER", emptyList(), Types.LongType.get(), listOf(-7L, 3L, 12L, 1000L)) { it.nextLong() },
            TypeCase(
                "approx",
                "DECIMAL",
                emptyList(),
                Types.DoubleType.get(),
                listOf(-0.0, 0.0, 1.5, Double.NaN, Double.NEGATIVE_INFINITY),
                ::approx,
            ),
            TypeCase(
                "decimal",
                "DECIMAL",
                listOf("precision" to 15, "scale" to 3),
                Types.DecimalType.of(15, 3),
                listOf(BigDecimal("-10.001"), BigDecimal("0.000"), BigDecimal("1.001"), BigDecimal("123.456")),
            ) { BigDecimal.valueOf(it.nextLong() % 1_000_000_000_000_000L, 3) },
            TypeCase(
                "bigdecimal",
                "BIGDECIMAL",
                listOf("precision" to 38, "scale" to 6),
                Types.DecimalType.of(38, 6),
                listOf(BigDecimal("-10.000001"), BigDecimal("0.000000"), BigDecimal("1.000001"), BigDecimal("12345678901234567890.123456")),
            ) { BigDecimal(BigInteger(120, it).let { v -> if (it.nextBoolean()) v.negate() else v }, 6) },
            TypeCase("string", "STRING", emptyList(), Types.StringType.get(), listOf("", "a", "ab", "｡x", "😀y")) {
                STRINGS[it.nextInt(STRINGS.size)] + it.nextInt()
            },
            TypeCase(
                "binary",
                "BINARY",
                emptyList(),
                Types.BinaryType.get(),
                listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(-1, 0), byteArrayOf(1, 2, 3)).map(ByteBuffer::wrap),
            ) { ByteBuffer.wrap(ByteArray(it.nextInt(8)).also(it::nextBytes)) },
            TypeCase(
                "date",
                "DATE",
                emptyList(),
                Types.DateType.get(),
                listOf(LocalDate.of(1969, 12, 31), LocalDate.of(1970, 1, 1), LocalDate.of(2000, 2, 29), LocalDate.of(2001, 3, 1)),
            ) { LocalDate.ofEpochDay(it.nextLong(-100_000L, 100_000L)) },
            TypeCase(
                "time",
                "TIME",
                emptyList(),
                Types.TimeType.get(),
                listOf(LocalTime.MIDNIGHT, LocalTime.of(12, 30, 0, 1_000), LocalTime.of(23, 59, 59, 999_999_000)),
            ) {
                LocalTime.ofNanoOfDay(it.nextLong(0L, 86_400_000_000L) * 1_000L)
            },
            TypeCase(
                "timestamp",
                "TIMESTAMP",
                emptyList(),
                Types.TimestampType.withZone(),
                listOf(
                    OffsetDateTime.parse("1969-12-31T23:59:59.999999Z"),
                    OffsetDateTime.parse("1970-01-01T00:00:00Z"),
                    OffsetDateTime.parse("2000-02-29T12:00:00.000001Z"),
                    OffsetDateTime.parse("2000-02-29T13:00:00Z"),
                ),
            ) {
                OffsetDateTime.ofInstant(Instant.EPOCH.plus(it.nextLong(-MICROS_SPAN, MICROS_SPAN), ChronoUnit.MICROS), UTC)
            },
        )

    /** The ten types a sort column may have (#971): all but `BINARY`. */
    val SORT_TYPES: List<TypeCase> = TYPES.filter { it.type != "BINARY" }

    private val TRANSFORMS = listOf("identity", "year", "month", "day", "hour", "bucket[16]", "truncate[2]")

    /** Every admitted `(type, transform)` pair: the transform can partition the type (lake.md §1). */
    fun partitionPairs(): List<Pair<TypeCase, String>> =
        TYPES.flatMap { case -> TRANSFORMS.filter { Transforms.fromString(it).canTransform(case.iceberg) }.map { case to it } }

    /** One of [case]'s generated values, null one time in twenty. */
    fun valueOrNull(
        case: TypeCase,
        random: Random,
    ): Any? = if (random.nextInt(NULL_ONE_IN) == 0) null else case.generate(random)

    private fun approx(random: Random): Double =
        if (random.nextInt(SPECIAL_ONE_IN) == 0) {
            listOf(-0.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)[random.nextInt(5)]
        } else {
            random.nextGaussian() * 1e6
        }
}
