package co.datapipelines.locale

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class MessageCatalogTest {
    private val english = PackFixtures.catalog(PresentationPack.EN_US)
    private val arabic = PackFixtures.catalog(PresentationPack.AR_AE)

    @Test
    fun `an English plural picks its branch from the count alone and fills the count`() {
        english.rows(0) shouldBe "other 0"
        english.rows(1) shouldBe "one row"
        english.rows(2) shouldBe "other 2"
        english.rows(3) shouldBe "other 3"
        english.rows(10) shouldBe "other 10"
        english.rows(11) shouldBe "other 11"
        english.rows(99) shouldBe "other 99"
        english.rows(100) shouldBe "other 100"
        english.rows(102) shouldBe "other 102"
        english.rows(103) shouldBe "other 103"
        english.rows(111) shouldBe "other 111"
    }

    @Test
    fun `an Arabic plural picks one of its six branches`() {
        arabic.rows(0) shouldBe "zero 0"
        arabic.rows(1) shouldBe "one"
        arabic.rows(2) shouldBe "two"
        arabic.rows(3) shouldBe "few 3"
        arabic.rows(10) shouldBe "few 10"
        arabic.rows(11) shouldBe "many 11"
        arabic.rows(99) shouldBe "many 99"
        arabic.rows(100) shouldBe "other 100"
        arabic.rows(102) shouldBe "other 102"
        arabic.rows(103) shouldBe "few 103"
        arabic.rows(111) shouldBe "many 111"
    }

    @Test
    fun `a count is grouped for the pack's locale, under a JVM default that prints other digits`() {
        val before = Locale.getDefault()
        before.toLanguageTag() shouldBe "ar-EG"
        NumberFormat.getInstance().format(7) shouldBe "\u0667"

        // The code points of the ASCII text 1,234,567, spelled out so that no formatter makes its own expectation.
        val grouped = intArrayOf(0x31, 0x2C, 0x32, 0x33, 0x34, 0x2C, 0x35, 0x36, 0x37).toList()
        english
            .rows(1_234_567)
            .codePoints()
            .toArray()
            .toList() shouldBe "other ".map { it.code } + grouped
        arabic
            .rows(1_234_567)
            .codePoints()
            .toArray()
            .toList() shouldBe "many ".map { it.code } + grouped

        Locale.getDefault() shouldBe before
    }

    @Test
    fun `a branch may leave the count out, and the caller still supplies only the other arguments`() {
        val table = mapOf("table" to "orders")
        english.message(english.key("fixture.rows-in"), table, count = 1) shouldBe "One row in orders"
        english.message(english.key("fixture.rows-in"), table, count = 1000) shouldBe "1,000 rows in orders, orders"
        arabic.message(arabic.key("fixture.rows-in"), table, count = 2) shouldBe "صفان في orders"
        arabic.message(arabic.key("fixture.rows-in"), table, count = 11) shouldBe "11 صفًا في orders"
    }

    @Test
    fun `an argument's braces and markup come out untouched and are never read as a placeholder`() {
        val arguments = mapOf("name" to "{place} <b>&amp;</b> {count} \u202E", "place" to "\${name} {name}")
        english.message(english.key("fixture.moved"), arguments) shouldBe
            "{place} <b>&amp;</b> {count} \u202E moved to \${name} {name}."
        arabic.message(arabic.key("fixture.moved"), mapOf("name" to "{", "place" to "}")) shouldBe "نُقل { إلى }."
    }

    @Test
    fun `an unknown key is a call error`() {
        shouldThrow<PresentationCallError> { english.key("fixture.missing") }.message shouldContain "fixture.missing"
        val fromAnotherCatalog = MessageCatalogs.forLocale(Locale.US).key("value.true")
        shouldThrow<PresentationCallError> { english.message(fromAnotherCatalog) }.message shouldContain "value.true"
    }

    @Test
    fun `a key is its name, and works in every pack`() {
        val key = english.key("fixture.ready")
        key shouldBe arabic.key("fixture.ready")
        key.hashCode() shouldBe arabic.key("fixture.ready").hashCode()
        key shouldNotBe english.key("fixture.rows")
        key shouldNotBe "fixture.ready"
        key.name shouldBe "fixture.ready"
        arabic.message(key) shouldBe "جاهز"
    }

    @Test
    fun `a missing, extra or misspelled argument is a call error naming the arguments and never their values`() {
        val key = english.key("fixture.moved")
        for (arguments in listOf(
            emptyMap<String, String>(),
            mapOf("name" to "s3cret"),
            mapOf("name" to "s3cret", "place" to "s3cret", "other" to "s3cret"),
            mapOf("name" to "s3cret", "Place" to "s3cret"),
        )) {
            val error = shouldThrow<PresentationCallError> { english.message(key, arguments) }
            error.message shouldContain "takes the arguments [name, place], not ${arguments.keys.sorted()}"
            error.message shouldNotContain "s3cret"
        }
        shouldThrow<PresentationCallError> { english.message(english.key("fixture.rows-in"), count = 3) }
    }

    @Test
    fun `a plain message refuses a count`() {
        shouldThrow<PresentationCallError> { english.message(english.key("fixture.ready"), count = 1) }.message shouldContain
            "takes no count"
    }

    @Test
    fun `a plural message refuses a missing or negative count`() {
        val key = arabic.key("fixture.rows")
        shouldThrow<PresentationCallError> { arabic.message(key) }.message shouldContain "needs a nonnegative count"
        shouldThrow<PresentationCallError> { arabic.message(key, count = -1) }.message shouldContain "needs a nonnegative count"
        shouldThrow<PresentationCallError> { arabic.message(key, count = Long.MIN_VALUE) }
    }

    @Test
    fun `a count passed as an argument is a call error for a plain and for a plural message`() {
        val duplicate = mapOf("count" to "3")
        shouldThrow<PresentationCallError> { english.message(english.key("fixture.rows"), duplicate, count = 3) }
            .message shouldContain "never as an argument"
        shouldThrow<PresentationCallError> { english.message(english.key("fixture.ready"), duplicate) }
            .message shouldContain "never as an argument"
    }

    @Test
    fun `concurrent calls in both languages keep their own text`() {
        val pool = Executors.newFixedThreadPool(8)
        try {
            val calls =
                (1L..4_000L).map { call ->
                    val count = call * 100
                    val catalog = if (call % 2 == 0L) english else arabic
                    Callable { catalog.rows(count) to "other ${grouped(count)}" }
                }
            val results = pool.invokeAll(calls).map { it.get() }
            results.count { (actual, expected) -> actual == expected } shouldBe calls.size
        } finally {
            pool.shutdownNow()
        }
    }

    private fun MessageCatalog.rows(count: Long): String = message(key("fixture.rows"), count = count)

    /** [count] with a comma before each group of three digits, with no formatter. */
    private fun grouped(count: Long): String =
        count
            .toString()
            .reversed()
            .chunked(3)
            .joinToString(",")
            .reversed()
}
