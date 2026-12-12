import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The class order behind [balanceTestForks]: pure functions, no TestKit. */
class BalancedTestForksTest {
    /** What Gradle does with the order: class at position p runs in fork p % forks. */
    private fun dealt(
        order: List<String>,
        forks: Int,
    ): List<List<String>> =
        order
            .withIndex()
            .groupBy({ it.index % forks }, { it.value })
            .toSortedMap()
            .values
            .toList()

    @Test
    fun `every class is dealt exactly once at every fork count, whatever the seconds say`() {
        val names = (1..201).map { "co.x.C%03dTest".format(it) }
        val seconds = names.take(40).withIndex().associate { (i, name) -> name to (i * 7 % 90).toDouble() } + ("co.x.GoneTest" to 900.0)
        for (forks in listOf(1, 2, 12, 16, 201, 300)) {
            assertEquals(names, BalancedTestForks.order(names.shuffled(), seconds, forks).sorted(), "forks=$forks")
        }
    }

    @Test
    fun `an adversarial arrival order still deals near-equal seconds to every fork`() {
        // Every twelfth class is long: dealt in name order, one fork would carry all seventeen of them.
        val names = (0 until 204).map { "co.x.C%03dTest".format(it) }
        val seconds = names.withIndex().associate { (i, name) -> name to if (i % 12 == 0) 120.0 else 10.0 }
        val load = { order: List<String> -> dealt(order, 12).map { fork -> fork.sumOf(seconds::getValue) } }
        assertEquals(2040.0, load(names).max())
        val balanced = load(BalancedTestForks.order(names, seconds, 12))
        assertTrue(balanced.max() <= 400.0, "slowest fork carries ${balanced.max()} s of ${seconds.values.sum()}")
    }

    @Test
    fun `the extra classes of an uneven split go to the forks the dealing reaches first`() {
        val names = (1..10).map { "co.x.C%02dTest".format(it) }
        assertEquals(listOf(3, 3, 2, 2), dealt(BalancedTestForks.order(names, emptyMap(), 4), 4).map { it.size })
    }

    @Test
    fun `a class without a measurement weighs the median, so it neither leads nor trails`() {
        val seconds = mapOf("co.x.ATest" to 1.0, "co.x.BTest" to 50.0, "co.x.CTest" to 100.0)
        assertEquals(
            listOf("co.x.CTest", "co.x.BTest", "co.x.NewTest", "co.x.ATest"),
            BalancedTestForks.order(seconds.keys + "co.x.NewTest", seconds, 1),
        )
    }

    private fun BalancedTestForks.order(
        names: Set<String>,
        seconds: Map<String, Double>,
        forks: Int,
    ) = order(names.toList(), seconds, forks)

    @Test
    fun `a test the balanced scan would miss is refused by name`(
        @TempDir root: File,
    ) {
        fun write(
            name: String,
            body: String,
        ) = root.resolve("co/x/$name").apply { parentFile.mkdirs() }.writeText("package co.x\n\n$body\n")
        write("GoodTest.kt", "class GoodTest {\n    @Test fun a() {}\n    inner class DeepTest\n}")
        write("Base.kt", "abstract class Base {\n    @Test fun a() {}\n}")
        write("Config.kt", "@TestConfiguration\nclass Config")
        assertEquals(emptyList<String>(), BalancedTestForks.unscannableSources(root))
        write("Stray.kt", "class Stray {\n    @Test fun a() {}\n}")
        write("OuterTest.kt", "class OuterTest {\n    class LostTest {\n        @Test fun a() {}\n    }\n}")
        write("Other.kt", "class ElsewhereTest {\n    @Test fun a() {}\n}")
        assertEquals(
            listOf("co/x/Other.kt", "co/x/Other.kt", "co/x/OuterTest.kt", "co/x/Stray.kt"),
            BalancedTestForks.unscannableSources(root).map { it.substringBefore(':') }.sorted(),
        )
    }

    @Test
    fun `the seconds file takes comments and blank lines and refuses any other shape`() {
        assertEquals(
            mapOf("co.x.ATest" to 12.5, "co.x.BTest" to 3.0),
            BalancedTestForks.parseSeconds("# measured\n\n12.5 co.x.ATest\n 3 co.x.BTest\n"),
        )
        assertThrows<IllegalArgumentException> { BalancedTestForks.parseSeconds("co.x.ATest 12.5") }
    }
}
