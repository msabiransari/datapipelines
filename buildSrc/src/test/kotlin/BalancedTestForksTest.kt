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

    @Test
    fun `orderGrouped splits three equal-weight pairs on two forks with exactly one slot-pressure split`() {
        val names = listOf("co.x.A1Test", "co.x.A2Test", "co.x.B1Test", "co.x.B2Test", "co.x.C1Test", "co.x.C2Test")
        val seconds = names.associateWith { 10.0 }
        val groups =
            mapOf(
                "co.x.A1Test" to BalancedTestForks.GroupMember("G1", false),
                "co.x.A2Test" to BalancedTestForks.GroupMember("G1", false),
                "co.x.B1Test" to BalancedTestForks.GroupMember("G2", false),
                "co.x.B2Test" to BalancedTestForks.GroupMember("G2", false),
                "co.x.C1Test" to BalancedTestForks.GroupMember("G3", false),
                "co.x.C2Test" to BalancedTestForks.GroupMember("G3", false),
            )
        val ordered = BalancedTestForks.orderGrouped(names.shuffled(), seconds, groups, forks = 2, forkEvery = 64)
        assertEquals(names, ordered.sorted())
        val perFork = dealt(ordered, 2)
        assertEquals(listOf(3, 3), perFork.map { it.size })
        val forkCountByGroup =
            listOf("G1", "G2", "G3").associateWith { g ->
                perFork.count { fork -> fork.any { groups[it]?.group == g } }
            }
        assertEquals(mapOf("G1" to 1, "G2" to 1, "G3" to 2), forkCountByGroup)
    }

    @Test
    fun `orderGrouped pre-splits oversized groups into balanced contiguous chunks across forks`() {
        val g01 = (1..23).map { "co.x.G01_%02dTest".format(it) }
        val g02 = (1..21).map { "co.x.G02_%02dTest".format(it) }
        val g03 = (1..16).map { "co.x.G03_%02dTest".format(it) }
        val singles = (1..141).map { "co.x.S%03dTest".format(it) }
        val names = g01 + g02 + g03 + singles
        assertEquals(201, names.size)
        val groups =
            g01.associateWith { BalancedTestForks.GroupMember("G01", false) } +
                g02.associateWith { BalancedTestForks.GroupMember("G02", false) } +
                g03.associateWith { BalancedTestForks.GroupMember("G03", false) }
        val seconds = names.associateWith { 15.0 }
        val ordered = BalancedTestForks.orderGrouped(names, seconds, groups, forks = 12, forkEvery = 64)
        assertEquals(names.sorted(), ordered.sorted())
        val perFork = dealt(ordered, 12)
        val g01Counts = perFork.map { f -> f.count { it in g01 } }.filter { it > 0 }.sortedDescending()
        val g02Counts = perFork.map { f -> f.count { it in g02 } }.filter { it > 0 }.sortedDescending()
        val g03Counts = perFork.map { f -> f.count { it in g03 } }.filter { it > 0 }.sortedDescending()
        assertEquals(listOf(12, 11), g01Counts)
        assertEquals(listOf(11, 10), g02Counts)
        assertEquals(listOf(16), g03Counts)
        for (fork in perFork) {
            for (g in listOf("G01", "G02", "G03")) {
                val idxs = fork.withIndex().filter { groups[it.value]?.group == g }.map { it.index }
                if (idxs.isNotEmpty()) assertEquals((idxs.first()..idxs.last()).toList(), idxs)
            }
        }
    }

    @Test
    fun `orderGrouped uses median fallback for classes missing from seconds`() {
        val names = listOf("co.x.ATest", "co.x.BTest", "co.x.CTest", "co.x.NewTest")
        val seconds = mapOf("co.x.ATest" to 1.0, "co.x.BTest" to 50.0, "co.x.CTest" to 100.0)
        // On 2 forks: CTest(100) -> f0; BTest(50) -> f1; NewTest(median=50) -> f1; ATest(1) -> f0.
        val ordered = BalancedTestForks.orderGrouped(names, seconds, emptyMap(), forks = 2, forkEvery = 64)
        val perFork = dealt(ordered, 2).map { it.toSet() }
        assertEquals(setOf("co.x.CTest", "co.x.ATest"), perFork[0])
        assertEquals(setOf("co.x.BTest", "co.x.NewTest"), perFork[1])
    }

    @Test
    fun `orderGrouped at one fork keeps groups unbroken across the forkEvery 64-class boundary`() {
        // Alphabetically, 56 A-singletons followed by 15 M-group classes would straddle index 63/64.
        val singlesA = (1..56).map { "co.x.A%02dTest".format(it) }
        val groupM = (1..15).map { "co.x.M%02dTest".format(it) }
        val singlesZ = (1..10).map { "co.x.Z%02dTest".format(it) }
        val names = singlesA + groupM + singlesZ
        val groups = groupM.associateWith { BalancedTestForks.GroupMember("SharedTwoProviderOidcE2eBase", false) }
        val ordered = BalancedTestForks.orderGrouped(names, emptyMap(), groups, forks = 1, forkEvery = 64)
        assertEquals(names.sorted(), ordered.sorted())
        val batches = ordered.chunked(64)
        assertEquals(2, batches.size)
        val batchesContainingM = batches.count { batch -> batch.any { it in groupM } }
        assertEquals(1, batchesContainingM, "group M must stay inside a single 64-class worker batch")
        val batchWithM = batches.single { batch -> batch.any { it in groupM } }
        val idxs = batchWithM.withIndex().filter { it.value in groupM }.map { it.index }
        assertEquals((idxs.first()..idxs.last()).toList(), idxs)
    }

    @Test
    fun `orderGrouped sorts clean members before dirty members inside a group`() {
        val names = listOf("co.x.ATest", "co.x.BTest", "co.x.CTest")
        val groups =
            mapOf(
                "co.x.ATest" to BalancedTestForks.GroupMember("G1", isDirty = true),
                "co.x.BTest" to BalancedTestForks.GroupMember("G1", isDirty = false),
                "co.x.CTest" to BalancedTestForks.GroupMember("G1", isDirty = false),
            )
        val ordered = BalancedTestForks.orderGrouped(names, emptyMap(), groups, forks = 1, forkEvery = 64)
        assertEquals(listOf("co.x.BTest", "co.x.CTest", "co.x.ATest"), ordered)
    }

    @Test
    fun `extractGroups parses shared bases, ignores KDoc mentions, and resolves inherited DirtiesContext`(
        @TempDir root: File,
    ) {
        fun write(
            name: String,
            body: String,
        ) = root.resolve("co/x/$name").apply { parentFile.mkdirs() }.writeText("package co.x\n\n$body\n")
        write("HelperBase.kt", "@DirtiesContext\nabstract class HelperBase : SharedLocalAuthE2eBase()")
        write("GroupedTest.kt", "/** Not @TestPropertySource or @DirtiesContext */\nclass GroupedTest : SharedTwoProviderOidcE2eBase()")
        write("DirtyGroupedTest.kt", "@DirtiesContext\nclass DirtyGroupedTest : SharedOneProviderNoSchedulerE2eBase()")
        write("SingletonTest.kt", "@TestPropertySource(properties = [\"a=1\"])\nclass SingletonTest : SharedTwoProviderOidcE2eBase()")
        write("InheritedDirtyTest.kt", "@TestPropertySource(properties = [\"b=2\"])\nclass InheritedDirtyTest : HelperBase()")
        write("PlainTest.kt", "class PlainTest")
        val map = BalancedTestForks.extractGroups(root)
        assertEquals(
            mapOf(
                "co.x.GroupedTest" to BalancedTestForks.GroupMember("SharedTwoProviderOidcE2eBase", false),
                "co.x.DirtyGroupedTest" to BalancedTestForks.GroupMember("SharedOneProviderNoSchedulerE2eBase", true),
                "co.x.SingletonTest" to BalancedTestForks.GroupMember(null, false),
                "co.x.InheritedDirtyTest" to BalancedTestForks.GroupMember(null, true),
                "co.x.PlainTest" to BalancedTestForks.GroupMember(null, false),
            ),
            map,
        )
    }
}
