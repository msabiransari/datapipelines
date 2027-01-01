import org.gradle.api.GradleException
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestFailure
import org.gradle.api.tasks.testing.TestOutputEvent
import org.gradle.api.tasks.testing.TestResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure unit tests for [IntegrationShards] (#1308): `@TempDir` only, reading nothing outside
 * `buildSrc/` so no cross-module guard registration or waiver is required.
 */
class IntegrationShardsTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `partition preserves whole shared-context groups, is complete, disjoint, non-empty, and order-independent`() {
        val g1 = (1..23).map { "co.example.G1_%02dTest".format(it) }
        val g2 = (1..22).map { "co.example.G2_%02dTest".format(it) }
        val g3 = (1..16).map { "co.example.G3_%02dTest".format(it) }
        val smallGroups =
            listOf(
                "G4" to (1..3).map { "co.example.G4_%02dTest".format(it) },
                "G5" to (1..3).map { "co.example.G5_%02dTest".format(it) },
                "G6" to (1..2).map { "co.example.G6_%02dTest".format(it) },
                "G7" to (1..2).map { "co.example.G7_%02dTest".format(it) },
                "G8" to (1..2).map { "co.example.G8_%02dTest".format(it) },
                "G9" to (1..2).map { "co.example.G9_%02dTest".format(it) },
            )
        val singles = (1..137).map { "co.example.S%03dTest".format(it) }
        val allNames = g1 + g2 + g3 + smallGroups.flatMap { it.second } + singles
        assertEquals(212, allNames.size)

        val groups =
            buildMap {
                g1.forEach { put(it, BalancedTestForks.GroupMember("SharedOneProviderNoSchedulerE2eBase", false)) }
                g2.forEach { put(it, BalancedTestForks.GroupMember("SharedTwoProviderOidcE2eBase", false)) }
                g3.forEach { put(it, BalancedTestForks.GroupMember("SharedOneProviderOidcE2eBase", false)) }
                smallGroups.forEach { (id, members) ->
                    members.forEach { put(it, BalancedTestForks.GroupMember(id, false)) }
                }
                singles.forEach { put(it, BalancedTestForks.GroupMember(null, false)) }
            }

        val shards = (1..3).map { IntegrationShards.partition(allNames, groups, it, 3) }
        val reversedShards = (1..3).map { IntegrationShards.partition(allNames.reversed(), groups, it, 3) }
        assertEquals(shards, reversedShards)
        assertEquals(listOf(71, 71, 70), shards.map { it.size })
        assertEquals(allNames.sorted(), shards.flatten().sorted())
        assertEquals(allNames.size, shards.flatten().toSet().size)

        val allGrouped =
            mapOf(
                "SharedOneProviderNoSchedulerE2eBase" to g1,
                "SharedTwoProviderOidcE2eBase" to g2,
                "SharedOneProviderOidcE2eBase" to g3,
            ) + smallGroups.toMap()
        for ((groupName, members) in allGrouped) {
            val owning = shards.indices.filter { idx -> members.any { it in shards[idx] } }
            assertEquals(1, owning.size, "group $groupName split across shards $owning")
        }
    }

    @Test
    fun `TestPropertySource subclasses become singletons while plain subclasses stay grouped`() {
        write(
            "co/x/SharedLocalAuthE2eBase.kt",
            "package co.x\n\nabstract class SharedLocalAuthE2eBase\n",
        )
        write(
            "co/x/MemberATest.kt",
            "package co.x\n\nclass MemberATest : SharedLocalAuthE2eBase() {\n    @Test fun a() {}\n}\n",
        )
        write(
            "co/x/MemberBTest.kt",
            "package co.x\n\nclass MemberBTest : SharedLocalAuthE2eBase() {\n    @Test fun b() {}\n}\n",
        )
        write(
            "co/x/IsolatedTpsTest.kt",
            """
            package co.x

            @TestPropertySource(properties = ["dp.flag=true"])
            class IsolatedTpsTest : SharedLocalAuthE2eBase() {
                @Test fun c() {}
            }
            """.trimIndent() + "\n",
        )
        val groups = BalancedTestForks.extractGroups(root)
        assertEquals("SharedLocalAuthE2eBase", groups["co.x.MemberATest"]?.group)
        assertEquals("SharedLocalAuthE2eBase", groups["co.x.MemberBTest"]?.group)
        assertNull(groups["co.x.IsolatedTpsTest"]?.group)

        val shards = (1..2).map { IntegrationShards.partition(root, it, 2) }
        assertEquals(listOf("co.x.MemberATest", "co.x.MemberBTest"), shards[0])
        assertEquals(listOf("co.x.IsolatedTpsTest"), shards[1])
    }

    @Test
    fun `single-fork sharded orderGrouped keeps every shared-context group intact within one 64-class restart batch`() {
        val groupSizes =
            listOf(
                "SharedOneProviderNoSchedulerE2eBase" to 23,
                "SharedTwoProviderOidcE2eBase" to 22,
                "SharedOneProviderOidcE2eBase" to 16,
                "SharedLocalAuthE2eBase" to 3,
                "SharedTwoProviderMemberDatasourcesE2eBase" to 3,
                "SharedLocalAuthHighRateLimitE2eBase" to 2,
                "SharedLocalAuthMutationsE2eBase" to 2,
                "SharedLocalAuthMutationsKeyBudgetE2eBase" to 2,
                "SharedTwoProviderHighRateLimitE2eBase" to 2,
            )
        val groups = mutableMapOf<String, BalancedTestForks.GroupMember>()
        val names = mutableListOf<String>()
        for ((groupName, size) in groupSizes) {
            repeat(size) { i ->
                val fqn = "co.example.${groupName}_%02dTest".format(i + 1)
                names += fqn
                groups[fqn] = BalancedTestForks.GroupMember(groupName, isDirty = i == size - 1)
            }
        }
        repeat(137) { i ->
            val fqn = "co.example.Singleton_%03dTest".format(i + 1)
            names += fqn
            groups[fqn] = BalancedTestForks.GroupMember(null, false)
        }
        assertEquals(212, names.size)
        val seconds = names.associateWith { 10.0 }

        var splitCount = 0
        for (shardIndex in 1..3) {
            val shardClasses = IntegrationShards.partition(names, groups, shardIndex, 3)
            val shardGroups = groups.filterKeys { it in shardClasses.toSet() }
            val ordered = BalancedTestForks.orderGrouped(shardClasses, seconds, shardGroups, forks = 1, forkEvery = 64)
            assertEquals(shardClasses.sorted(), ordered.sorted())
            val batches = ordered.chunked(64)
            for ((groupName, _) in groupSizes) {
                val presentBatches = batches.indices.filter { b -> batches[b].any { shardGroups[it]?.group == groupName } }
                if (presentBatches.size > 1) splitCount++
                for (b in presentBatches) {
                    val positions = batches[b].withIndex().filter { shardGroups[it.value]?.group == groupName }.map { it.index }
                    assertEquals((positions.first()..positions.last()).toList(), positions, "non-contiguous $groupName in batch $b")
                }
            }
        }
        assertEquals(0, splitCount)
    }

    @Test
    fun `placement charges a shared build once and an unknown class the live median`() {
        val times = mapOf("A" to 100.0, "B" to 300.0, "C" to 90.0, "D" to 100.0, "E" to 60.0, "Gone" to 999.0)
        val releases = mapOf("A" to listOf("old"), "C" to listOf("old"), "B" to listOf("shipped"))
        val estimates = IntegrationShards.Estimates(times, releases)
        val names = times.keys.minus("Gone").toList() + "New"
        assertEquals(100.0, estimates.medianSeconds(names))
        assertEquals(1.0, estimates.medianSeconds(listOf("New")))
        // A costs 310. B wins the 300 tie by name. C reuses A’s release and D brings leg two to 400.
        // Order is A, B, C, D, New, E. New breaks the tie on leg one, then E lands on leg two.
        val expected = listOf(listOf("A", "C", "New"), listOf("B", "D", "E"))
        for (input in listOf(names, names.reversed())) {
            assertEquals(expected, (1..2).map { IntegrationShards.partition(input, emptyMap(), it, 2, estimates) })
        }
    }

    @Test
    fun `parseShard accepts seven legs and refuses invalid shapes and mismatched denominator`() {
        for (index in 1..7) {
            assertEquals(BrowserShards.Shard(index, 7), IntegrationShards.parseShard(" $index/7 "))
        }
        assertRefused("0/7", "outside 1..7")
        assertRefused("8/7", "outside 1..7")
        assertRefused("1/3", "IntegrationShards.INTEGRATION_SHARDS=7")
        for (bad in listOf("", "1", "x/y", "1/3/3", "1/")) {
            assertRefused(bad, "is not <i>/<n>")
        }
    }

    private fun assertRefused(
        value: String,
        expectedFragment: String,
    ) {
        val error = assertThrows<IllegalArgumentException> { IntegrationShards.parseShard(value) }
        val message = error.message.orEmpty()
        assertTrue(message.contains(expectedFragment), "'$value' -> $message")
    }

    @Test
    fun `unshardableSources accepts abstract bases and matching Test files with inner classes and tricky literals`() {
        write(
            "co/x/SharedBase.kt",
            """
            package co.x

            abstract class SharedBase {
                @Test fun inheritedContract() {}
                @org.junit.jupiter.params.ParameterizedTest fun inheritedParam(v: String) {}
            }
            """.trimIndent() + "\n",
        )
        write(
            "co/x/GoodTest.kt",
            """
            package co.x

            class GoodTest : SharedBase() {
                @Test fun `case with {braces} and class Fake`() {
                    val quote = '"'
                    val text = "@Test class NotAClass {}"
                }
                inner class NestedInner {
                    @Test fun innerCase() {}
                }
            }
            """.trimIndent() + "\n",
        )
        assertEquals(emptyList<String>(), IntegrationShards.unshardableSources(root))
    }

    @Test
    fun `unshardableSources catches qualified ParameterizedTest, qualified Test, mixed abstract files, and stray classes`() {
        write(
            "co/x/ParamProbe.kt",
            """
            package co.x

            class ParamProbe {
                @org.junit.jupiter.params.ParameterizedTest
                @org.junit.jupiter.params.provider.ValueSource(strings = ["a"])
                fun p(s: String) {}
            }
            """.trimIndent() + "\n",
        )
        write("co/x/ApiProbe.kt", "package co.x\n\nclass ApiProbe {\n    @org.junit.jupiter.api.Test fun t() {}\n}\n")
        write(
            "co/x/MixedHelper.kt",
            "package co.x\n\nabstract class BaseHelper { @Test fun baseCase() {} }\nclass StrayCase { @Test fun t() {} }\n",
        )
        write(
            "co/x/FooTest.kt",
            """
            package co.x

            class FooTest {
                @Test fun ok() {}
                class StaticNested { @org.junit.jupiter.api.RepeatedTest(2) fun nested() {} }
            }
            class ExtraCase { @Test fun t() {} }
            """.trimIndent() + "\n",
        )

        val problems = IntegrationShards.unshardableSources(root)
        assertTrue(problems.any { "ParamProbe.kt" in it && "ParamProbe" in it }, "missing ParamProbe: $problems")
        assertTrue(problems.any { "ApiProbe.kt" in it && "ApiProbe" in it }, "missing ApiProbe: $problems")
        assertTrue(problems.any { "MixedHelper.kt" in it && "StrayCase" in it }, "missing StrayCase: $problems")
        assertFalse(problems.any { "BaseHelper" in it }, "abstract BaseHelper should be allowed: $problems")
        assertTrue(problems.any { "FooTest.kt" in it && "ExtraCase" in it }, "missing ExtraCase: $problems")
        assertTrue(problems.any { "FooTest.kt" in it && "StaticNested" in it }, "missing StaticNested: $problems")
    }

    @Test
    fun `verifyPartition and unshardableSources handle nested raw-string and multi-dollar interpolations`() {
        val raw = "\"\"\""
        val test = "@org.junit.jupiter.api.Test"
        val nestedAnnotation = "$raw\${$raw$test$raw}$raw"
        val nestedComment = "$raw\${$raw/*$raw}$raw"
        val literalDollarBrace = "\$\$$raw\${$raw"
        val multiDollarComment = "\$\$$raw\$\${$raw/*$raw}$raw"
        write("co/x/ATest.kt", "package co.x\n\nval topFixture = $nestedAnnotation\n\nclass ATest {\n    $test fun a() {}\n}\n")
        write("co/x/Helper.kt", "package co.x\n\nclass Helper {\n    val memberFixture = $nestedAnnotation\n}\n")
        write(
            "co/x/BTest.kt",
            "package co.x\n\nclass BTest {\n    val multiLiteral = $literalDollarBrace\n\n    $test fun b() {}\n}\n",
        )
        write("co/x/CTest.kt", "package co.x\n\nclass CTest {\n    $test fun c() {}\n}\n")

        assertEquals(emptyList<String>(), IntegrationShards.unshardableSources(root))
        val shards = IntegrationShards.verifyPartition(root, minClasses = 3, shardCount = 3)
        assertEquals(3, shards.size)
        assertTrue(shards.none { it.isEmpty() }, "empty shard: $shards")
        assertEquals(listOf("co.x.ATest", "co.x.BTest", "co.x.CTest"), shards.flatten().sorted())

        write("co/x/Probe.kt", "package co.x\n\nclass Probe {\n    val fixture = $nestedComment\n\n    $test fun runs() {}\n}\n")
        assertStrayClassRefused("Probe")
        assertTrue(root.resolve("co/x/Probe.kt").delete())

        write(
            "co/x/MultiProbe.kt",
            "package co.x\n\nclass MultiProbe {\n    val a = $literalDollarBrace\n    val b = $multiDollarComment\n\n" +
                "    $test fun runs() {}\n}\n",
        )
        assertStrayClassRefused("MultiProbe")
    }

    @Test
    fun `spaced qualified annotations and unqualified annotation text in nested raw strings pass and fail both scanners`() {
        val raw = "\"\"\""
        val nestedUnqualifiedTest = "$raw\${$raw@Test$raw}$raw"
        val nestedMultiDollarTest = "\$\$$raw\${@Test}$raw"
        val nestedComment = "$raw\${$raw/*$raw}$raw"
        write("co/x/ATest.kt", "package co.x\n\nclass ATest {\n    @Test fun a() {}\n}\n")
        write("co/x/BTest.kt", "package co.x\n\nclass BTest {\n    @Test fun b() {}\n}\n")
        write("co/x/CTest.kt", "package co.x\n\nclass CTest {\n    @Test fun c() {}\n}\n")
        write(
            "co/x/Helper.kt",
            "package co.x\n\n" +
                "class Helper {\n" +
                "    val fixture = $nestedUnqualifiedTest\n" +
                "    val multi = $nestedMultiDollarTest\n" +
                "    @[Marker<org.junit.jupiter.api.Test>()] fun typedMarker() {}\n" +
                "    fun run() { listOf(1).forEach Test@{ return@Test } }\n" +
                "}\n",
        )

        assertEquals(emptyList<String>(), BalancedTestForks.unscannableSources(root))
        assertEquals(emptyList<String>(), IntegrationShards.unshardableSources(root))
        val shards = IntegrationShards.verifyPartition(root, minClasses = 3, shardCount = 3)
        assertEquals(listOf(listOf("co.x.ATest"), listOf("co.x.BTest"), listOf("co.x.CTest")), shards)

        val probes =
            listOf(
                "Probe" to
                    "package co.x\n\nclass Probe {\n    val fixture = $nestedComment\n\n" +
                    "    @org.junit.jupiter.api . Test\n    fun runs() {}\n}\n",
                "SpacedParamProbe" to
                    "package co.x\n\nclass SpacedParamProbe {\n" +
                    "    @org . junit . jupiter . params .\n     ParameterizedTest\n    fun runs(v: String) {}\n}\n",
                "CommentedApiProbe" to
                    "package co.x\n\nclass/*c*/CommentedApiProbe {\n" +
                    "    @org/*c*/.junit.jupiter.api./*c*/Test\n    fun runs() {}\n}\n",
                "BracketProbe" to
                    "package co.x\n\nclass BracketProbe {\n" +
                    "    @[Suppress(\"x\") org.junit.jupiter.api . Test]\n    fun runs() {}\n}\n",
                "BacktickProbe" to
                    "package co.x\n\nclass `BacktickProbe` {\n" +
                    "    @org.junit.jupiter.api . `Test`\n    fun runs() {}\n}\n",
                "AliasProbe" to
                    "package co.x\n\nimport org.junit.jupiter.api . Test as JunitCase\n\n" +
                    "class AliasProbe {\n    @JunitCase\n    fun runs() {}\n}\n",
                "LambdaCtorProbe" to
                    "package co.x\n\nclass LambdaCtorProbe(val f: () -> Unit = {}) {\n" +
                    "    @get:[org.junit.jupiter.api . Test]\n    fun runs() {}\n}\n",
            )
        for ((className, body) in probes) {
            write("co/x/$className.kt", body)
            assertStrayClassRefusedByBothScanners(className)
            assertTrue(root.resolve("co/x/$className.kt").delete())
        }
    }

    @Test
    fun `block-commented and inline-annotated shared-base declarations keep group-map rows and co-locate in partition`() {
        val base = "SharedOneProviderOidcE2eBase"
        write("co/x/$base.kt", "package co.x\n\nabstract class $base\n")
        write("co/x/Marker.kt", "package co.x\n\ninterface Marker\n")
        write(
            "co/x/CommentedTest.kt",
            "package co.x\n\n/* shares the same context */class CommentedTest : $base() { @Test fun runs() {} }\n",
        )
        write(
            "co/x/MemberTest.kt",
            "package co.x\n\n@DirtiesContext class MemberTest<T : (Int) -> String> : Marker, $base() { @Test fun runs() {} }\n",
        )
        write("co/x/PlainATest.kt", "package co.x\n\nclass PlainATest { @Test fun runs() {} }\n")
        write("co/x/PlainBTest.kt", "package co.x\n\nclass PlainBTest { @Test fun runs() {} }\n")

        assertEquals(
            mapOf(
                "co.x.CommentedTest" to BalancedTestForks.GroupMember(base, false),
                "co.x.MemberTest" to BalancedTestForks.GroupMember(base, true),
                "co.x.PlainATest" to BalancedTestForks.GroupMember(null, false),
                "co.x.PlainBTest" to BalancedTestForks.GroupMember(null, false),
            ),
            BalancedTestForks.extractGroups(root),
        )
        for (shardCount in listOf(3, 2)) {
            val shards = IntegrationShards.verifyPartition(root, minClasses = 4, shardCount = shardCount)
            assertEquals(listOf("co.x.CommentedTest", "co.x.MemberTest"), shards[0], "shardCount=$shardCount")
        }

        val alias = "import org.springframework.test.annotation.DirtiesContext as Dirty\n"
        val headers =
            listOf(
                "class MemberTest\n@DirtiesContext constructor(val f: () -> Unit = {}) : $base()" to false,
                "class MemberTest : Marker by object : Marker { }, $base() { @Dirty fun runs() {} }" to true,
                "class MemberTest<T> : Marker by shared, $base() where T : Any { @Dirty fun runs() {} }" to true,
                "class MemberTest : $base { constructor() : super() }" to false,
                "class MemberTest : $base()\n@Dirty private class Helper" to false,
                "object Fixture { @Dirty class MemberTest }\nclass MemberTest : $base()" to false,
            )
        for ((header, isDirty) in headers) {
            write("co/x/MemberTest.kt", "/* header */package co.x\n\n$alias\n$header\n")
            assertEquals(BalancedTestForks.GroupMember(base, isDirty), BalancedTestForks.extractGroups(root)["co.x.MemberTest"], header)
        }

        write("co/x/AbstractOnlyTest.kt", "package co.x\n\nabstract class AbstractOnlyTest\n")
        val error = assertThrows<GradleException> { IntegrationShards.verifyPartition(root, minClasses = 4, shardCount = 3) }
        assertTrue(
            error.message.orEmpty().contains("co.x.AbstractOnlyTest has no source-derived group-map row"),
            error.message,
        )
    }

    @Test
    fun `nested non-inner test class inside object or interface is refused by name even when matching top-level filename`() {
        val raw = "\"\"\""
        val visible = "class VisibleTest {\n    @Test fun visible() {}\n}\n"
        val nested = "class VisibleTest {\n        @Test fun nested() {}\n    }"
        write("co/x/Helper.kt", "package co.x\n\nclass Helper {\n    val fixture = $raw\${$raw@Test$raw}$raw\n}\n")
        val refused =
            listOf(
                "$visible\nobject Fixture {\n    $nested\n}\n" to "concrete class Fixture.VisibleTest",
                "$visible\ninterface IFixture {\n    $nested\n}\n" to "concrete class IFixture.VisibleTest",
                "object Fixture {\n    $nested\n}\n\n$visible" to "concrete class Fixture.VisibleTest",
                "class VisibleTest {\n    @Test fun visible() {}\n\n    companion object {\n        $nested\n    }\n}\n" to
                    "concrete class VisibleTest.Companion.VisibleTest",
                "$visible\nobject Fixture {\n    class BodylessVisibleTest\n}\n" to "nested class Fixture.BodylessVisibleTest",
                "$visible\nobject Fixture {\n    @Test fun objectTest() {}\n}\n" to "concrete object Fixture",
                "class VisibleTest : Marker by object : Marker { } {\n    @Test fun visible() {}\n\n    $nested\n}\n" to
                    "concrete class VisibleTest.VisibleTest",
                "$visible\nfun build() {\n    $nested\n}\n" to "concrete class <local>.VisibleTest",
                "$visible\n/* stray */class ElsewhereTest : Base()\n" to "class ElsewhereTest is not in a file of its own name",
            )
        for ((body, expected) in refused) {
            write("co/x/VisibleTest.kt", "package co.x\n\n$body")
            val findings = BalancedTestForks.unscannableSources(root)
            assertEquals(1, findings.size, "$expected: $findings")
            assertTrue(findings.single().startsWith("co/x/VisibleTest.kt: $expected"), "$expected: $findings")
            assertEquals(findings, IntegrationShards.unshardableSources(root))
            val error = assertThrows<GradleException> { IntegrationShards.verifyPartition(root, minClasses = 1, shardCount = 1) }
            assertTrue(error.message.orEmpty().contains(findings.single()), error.message)
        }

        val accepted =
            listOf(
                "$visible\nobject Fixture {\n    const val X = 1\n}\n",
                "class VisibleTest : Marker by object : Marker { } {\n    @Test fun visible() {}\n\n    inner class Deep {\n" +
                    "        @Test fun deep() {}\n    }\n\n    sealed class Contract {\n        @Test fun inherited() {}\n    }\n\n" +
                    "    companion object\n\n    private val x = 1\n}\n",
            )
        for (body in accepted) {
            write("co/x/VisibleTest.kt", "package co.x\n\n$body")
            assertEquals(emptyList<String>(), BalancedTestForks.unscannableSources(root))
            assertEquals(emptyList<String>(), IntegrationShards.unshardableSources(root))
            val shards = IntegrationShards.verifyPartition(root, minClasses = 1, shardCount = 1)
            assertEquals(listOf(listOf("co.x.VisibleTest")), shards)
        }
    }

    private fun assertStrayClassRefused(className: String) {
        val finding = "co/x/$className.kt: concrete class $className declares JUnit tests outside a *Test.kt file"
        assertEquals(listOf(finding), IntegrationShards.unshardableSources(root))
        val error = assertThrows<GradleException> { IntegrationShards.verifyPartition(root, minClasses = 3, shardCount = 3) }
        assertTrue(error.message.orEmpty().contains(finding), error.message)
    }

    private fun assertStrayClassRefusedByBothScanners(className: String) {
        val finding = "co/x/$className.kt: concrete class $className declares JUnit tests outside a *Test.kt file"
        assertEquals(listOf(finding), BalancedTestForks.unscannableSources(root))
        assertEquals(listOf(finding), IntegrationShards.unshardableSources(root))
        val error = assertThrows<GradleException> { IntegrationShards.verifyPartition(root, minClasses = 3, shardCount = 3) }
        assertTrue(error.message.orEmpty().contains(finding), error.message)
    }

    @Test
    fun `verifyPartition refuses split shared-context group naming the group and verifyShardExecuted checks exact XML set`() {
        write("co/x/SharedOneProviderOidcE2eBase.kt", "package co.x\n\nabstract class SharedOneProviderOidcE2eBase\n")
        write("co/x/G1Test.kt", "package co.x\n\nclass G1Test : SharedOneProviderOidcE2eBase() { @Test fun a() {} }\n")
        write("co/x/G2Test.kt", "package co.x\n\nclass G2Test : SharedOneProviderOidcE2eBase() { @Test fun b() {} }\n")
        write("co/x/S1Test.kt", "package co.x\n\nclass S1Test { @Test fun c() {} }\n")
        write("co/x/S2Test.kt", "package co.x\n\nclass S2Test { @Test fun d() {} }\n")

        val validShards = IntegrationShards.verifyPartition(root, minClasses = 4, shardCount = 3)
        assertEquals(3, validShards.size)

        val missing = validShards.map { it - "co.x.S1Test" }
        val duplicate = validShards.mapIndexed { index, leg -> if (index == 0) leg + "co.x.S1Test" else leg }
        val empty = listOf(validShards.flatten(), emptyList(), emptyList())
        for ((invalid, reason) in listOf(missing to "in no shard", duplicate to "multiple shards", empty to "is empty")) {
            val error =
                assertThrows<GradleException> {
                    IntegrationShards.verifyPartition(root, minClasses = 4, shardCount = 3, shardsOverride = invalid)
                }
            assertTrue(error.message.orEmpty().contains(reason), error.message)
        }

        val splitShards = listOf(listOf("co.x.G1Test"), listOf("co.x.G2Test", "co.x.S1Test"), listOf("co.x.S2Test"))
        val splitError =
            assertThrows<GradleException> {
                IntegrationShards.verifyPartition(root, minClasses = 4, shardCount = 3, shardsOverride = splitShards)
            }
        assertTrue(splitError.message.orEmpty().contains("SharedOneProviderOidcE2eBase"), splitError.message)

        val resultsDir = root.resolve("results").apply { mkdirs() }
        val expected = listOf("co.x.G1Test", "co.x.G2Test")
        resultsDir.resolve("TEST-co.x.G1Test.xml").writeText("<testsuite/>")
        val missingError =
            assertThrows<GradleException> {
                IntegrationShards.verifyShardExecuted("1/3", expected, resultsDir)
            }
        assertTrue(missingError.message.orEmpty().contains("TEST-co.x.G2Test.xml"), missingError.message)

        resultsDir.resolve("TEST-co.x.G2Test.xml").writeText("<testsuite/>")
        IntegrationShards.verifyShardExecuted("1/3", expected, resultsDir)

        resultsDir.resolve("TEST-co.datapipelines.integration.OutsideShardTest.xml").writeText("<testsuite/>")
        val extraError =
            assertThrows<GradleException> {
                IntegrationShards.verifyShardExecuted("1/3", expected, resultsDir)
            }
        assertTrue(extraError.message.orEmpty().contains("OutsideShardTest"), extraError.message)
    }

    @Test
    fun `incremental XML listener keeps parameterized suite open across method container and finalizes only on top-level class suite`() {
        val checkpoints = root.resolve("checkpoints").toPath()
        val listener = IncrementalXmlListener { checkpoints }
        val fixture = parameterizedFixture("pkg.ParamTest")

        listener.onOutput(fixture.inv1, FakeOutput(TestOutputEvent.Destination.StdOut, "hello\u001b[32m]]>world\n"))
        listener.afterTest(fixture.inv1, FakeResult(TestResult.ResultType.SUCCESS, 1000L, 1250L))
        listener.afterTest(fixture.inv2, FakeResult(TestResult.ResultType.SUCCESS, 1250L, 1600L))
        // Gradle 9.7 fires afterSuite for the parameterized method container whose parent.className != null.
        listener.afterSuite(fixture.methodSuite, FakeResult(TestResult.ResultType.SUCCESS, 1000L, 1600L))

        val completedFile = checkpoints.resolve("COMPLETED-pkg.ParamTest.xml").toFile()
        val partialFile = checkpoints.resolve("PARTIAL-pkg.ParamTest.xml").toFile()
        assertFalse(completedFile.exists(), "nested parameterized method suite must NOT finalize COMPLETED XML")
        assertTrue(partialFile.isFile)

        listener.afterTest(fixture.plain, FakeResult(TestResult.ResultType.SUCCESS, 1600L, 1900L))
        assertFalse(completedFile.exists())
        val suite = parseXml(partialFile).documentElement
        assertEquals("pkg.ParamTest", suite.getAttribute("name"))
        assertEquals("3", suite.getAttribute("tests"))
        assertEquals("0", suite.getAttribute("failures"))
        assertEquals("0", suite.getAttribute("errors"))
        assertEquals("true", suite.getAttribute("partial"))
        assertEquals(
            listOf("paramCases(String) [1] p1", "paramCases(String) [2] p2", "plainAfterParam()"),
            testcaseNames(suite),
        )

        listener.afterSuite(fixture.classSuite, FakeResult(TestResult.ResultType.SUCCESS, 1000L, 2000L))
        assertTrue(completedFile.isFile)
        assertFalse(partialFile.exists())
        val completedSuite = parseXml(completedFile).documentElement
        assertEquals("3", completedSuite.getAttribute("tests"))
        assertEquals("", completedSuite.getAttribute("partial"))
    }

    private data class ParameterizedFixture(
        val classSuite: FakeDescriptor,
        val methodSuite: FakeDescriptor,
        val inv1: FakeDescriptor,
        val inv2: FakeDescriptor,
        val plain: FakeDescriptor,
    )

    private fun parameterizedFixture(className: String): ParameterizedFixture {
        val rootSuite = FakeDescriptor("Gradle Test Run", "Gradle Test Run", null, true, null)
        val classSuite = FakeDescriptor(className, className.substringAfterLast('.'), className, true, rootSuite)
        val methodSuite = FakeDescriptor("paramCases(String)", "paramCases(String)", className, true, classSuite)
        val inv1 = FakeDescriptor("paramCases(String)[1]", "[1] p1", className, false, methodSuite)
        val inv2 = FakeDescriptor("paramCases(String)[2]", "[2] p2", className, false, methodSuite)
        val plain = FakeDescriptor("plainAfterParam()", "plainAfterParam()", className, false, classSuite)
        return ParameterizedFixture(classSuite, methodSuite, inv1, inv2, plain)
    }

    private fun testcaseNames(suite: org.w3c.dom.Element): List<String> =
        (0 until suite.getElementsByTagName("testcase").length).map { idx ->
            suite
                .getElementsByTagName("testcase")
                .item(idx)
                .attributes
                .getNamedItem("name")
                .nodeValue
        }

    private fun parseXml(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

    private fun write(
        path: String,
        text: String,
    ) {
        root.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
    }

    private class FakeDescriptor(
        private val name: String,
        private val displayName: String,
        private val className: String?,
        private val isComposite: Boolean,
        private val parent: TestDescriptor?,
    ) : TestDescriptor {
        override fun getName(): String = name

        override fun getDisplayName(): String = displayName

        override fun getClassName(): String? = className

        override fun isComposite(): Boolean = isComposite

        override fun getParent(): TestDescriptor? = parent
    }

    private class FakeOutput(
        private val destination: TestOutputEvent.Destination,
        private val message: String,
    ) : TestOutputEvent {
        override fun getLogTime(): Long = 0L

        override fun getDestination(): TestOutputEvent.Destination = destination

        override fun getMessage(): String = message
    }

    private class FakeResult(
        private val resultType: TestResult.ResultType,
        private val startTime: Long,
        private val endTime: Long,
        private val exception: Throwable? = null,
    ) : TestResult {
        override fun getResultType(): TestResult.ResultType = resultType

        override fun getException(): Throwable? = exception

        override fun getExceptions(): MutableList<Throwable> = exception?.let { mutableListOf(it) } ?: mutableListOf()

        override fun getFailures(): MutableList<TestFailure> = mutableListOf()

        override fun getStartTime(): Long = startTime

        override fun getEndTime(): Long = endTime

        override fun getTestCount(): Long = 1L

        override fun getSuccessfulTestCount(): Long = if (resultType == TestResult.ResultType.SUCCESS) 1L else 0L

        override fun getFailedTestCount(): Long = if (resultType == TestResult.ResultType.FAILURE) 1L else 0L

        override fun getSkippedTestCount(): Long = if (resultType == TestResult.ResultType.SKIPPED) 1L else 0L

        override fun getAssumptionFailure(): TestFailure? = null
    }
}
