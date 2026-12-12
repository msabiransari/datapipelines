package co.datapipelines.integration

import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.ClassDescriptor
import org.junit.jupiter.api.ClassOrdererContext
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Proxy

/**
 * §C parity and unit tests for shared-context grouping and JUnit class orderers (#1259):
 * 1. Source-vs-reflection parity between `BalancedTestForks.extractGroups` (serialized by
 *    `stageBalancedTestClasses` to `build/balanced-test-classes/group-map.tsv`) and
 *    [IntegrationTraceState.classify] across every compiled `*Test` class in this module.
 * 2. Ordering behavior of [SharedContextClassOrderer], [SharedContextReverseMemberOrderer] and
 *    [IsolationSandwichClassOrderer] over shuffled descriptors.
 */
class SharedContextSchedulingTest {
    @Test
    fun `BalancedTestForks source-derived group map equals SharedContextClassOrderer reflection map`() {
        val mapFile = File("build/balanced-test-classes/group-map.tsv")
        check(mapFile.isFile) {
            "Expected ${mapFile.path} from stageBalancedTestClasses — run via :tests:integration-tests:test"
        }
        val sourceMap =
            mapFile
                .readLines()
                .filter { it.isNotBlank() }
                .associate { line ->
                    val parts = line.split("\t")
                    require(parts.size == 3) { "Malformed group-map row: $line" }
                    parts[0] to ((parts[1].takeUnless { it == "-" }) to parts[2].toBooleanStrict())
                }

        val sourceRoot = File("src/test/kotlin")
        val compiledFqns =
            sourceRoot
                .walkTopDown()
                .filter { it.isFile && it.name.endsWith("Test.kt") }
                .map {
                    it
                        .relativeTo(sourceRoot)
                        .invariantSeparatorsPath
                        .removeSuffix(".kt")
                        .replace('/', '.')
                }.toList()
                .sorted()

        compiledFqns.size shouldBeGreaterThanOrEqual SCANNED_TEST_FLOOR
        sourceMap.keys.sorted() shouldBe compiledFqns

        val mismatches =
            compiledFqns.mapNotNull { fqn ->
                val clazz = Class.forName(fqn)
                val reflected = IntegrationTraceState.classify(clazz)
                val expected = reflected.group to reflected.isDirty
                val actual = sourceMap[fqn]
                if (actual != expected) {
                    "$fqn: BalancedTestForks=$actual vs reflection=$expected"
                } else {
                    null
                }
            }
        mismatches.joinToString("\n") shouldBe ""
    }

    @Test
    fun `SharedContextClassOrderer groups shared classes with clean members before dirty members`() {
        val classes =
            listOf(
                SharedContextSchedulingTest::class.java, // Module-local class with no Spring context
                PipelineCompositionE2eTest::class.java, // V30_TwoOidc singleton
                FamilyRootsReleaseCascadeE2eTest::class.java, // G01_OneOidc dirty
                ParameterCascadeE2eTest::class.java, // G02_TwoOidc clean
                DependenciesGoldenE2eTest::class.java, // G01_OneOidc clean
                OidcOnlyRegressionE2eTest::class.java, // G02_TwoOidc clean
                TemplateImportClosureE2eTest::class.java, // G01_OneOidc clean
            )
        val ordered = applyOrderer(SharedContextClassOrderer(), classes)
        ordered shouldBe
            listOf(
                DependenciesGoldenE2eTest::class.java,
                TemplateImportClosureE2eTest::class.java,
                FamilyRootsReleaseCascadeE2eTest::class.java,
                OidcOnlyRegressionE2eTest::class.java,
                ParameterCascadeE2eTest::class.java,
                PipelineCompositionE2eTest::class.java,
                SharedContextSchedulingTest::class.java,
            )
    }

    @Test
    fun `SharedContextReverseMemberOrderer reverses FQN inside each group while keeping clean before dirty`() {
        val classes =
            listOf(
                FamilyRootsReleaseCascadeE2eTest::class.java, // G01_OneOidc dirty
                OidcOnlyRegressionE2eTest::class.java, // G02_TwoOidc clean
                DependenciesGoldenE2eTest::class.java, // G01_OneOidc clean
                ParameterCascadeE2eTest::class.java, // G02_TwoOidc clean
                TemplateImportClosureE2eTest::class.java, // G01_OneOidc clean
                SharedContextSchedulingTest::class.java, // Module-local class with no Spring context
                PipelineCompositionE2eTest::class.java, // V30_TwoOidc singleton
            )
        val ordered = applyOrderer(SharedContextReverseMemberOrderer(), classes)
        ordered shouldBe
            listOf(
                TemplateImportClosureE2eTest::class.java,
                DependenciesGoldenE2eTest::class.java,
                FamilyRootsReleaseCascadeE2eTest::class.java,
                ParameterCascadeE2eTest::class.java,
                OidcOnlyRegressionE2eTest::class.java,
                PipelineCompositionE2eTest::class.java,
                SharedContextSchedulingTest::class.java,
            )
    }

    @Test
    fun `IsolationSandwichClassOrderer pins Sweep then SuperAdminRecovery then Isolation`() {
        val classes =
            listOf(
                WorkspaceIsolationIntegrationTest::class.java,
                SuperAdminRecoveryE2eTest::class.java,
                WorkspaceIsolationSweepTest::class.java,
            )
        val ordered = applyOrderer(IsolationSandwichClassOrderer(), classes)
        ordered shouldBe
            listOf(
                WorkspaceIsolationSweepTest::class.java,
                SuperAdminRecoveryE2eTest::class.java,
                WorkspaceIsolationIntegrationTest::class.java,
            )
    }

    private fun applyOrderer(
        orderer: org.junit.jupiter.api.ClassOrderer,
        classes: List<Class<*>>,
    ): List<Class<*>> {
        val descriptors = classes.map(::descriptorFor).toMutableList()
        val ctx =
            Proxy.newProxyInstance(
                ClassOrdererContext::class.java.classLoader,
                arrayOf(ClassOrdererContext::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getClassDescriptors" -> descriptors
                    else -> throw UnsupportedOperationException(method.name)
                }
            } as ClassOrdererContext
        orderer.orderClasses(ctx)
        return descriptors.map { it.testClass }
    }

    private fun descriptorFor(clazz: Class<*>): ClassDescriptor =
        Proxy.newProxyInstance(
            ClassDescriptor::class.java.classLoader,
            arrayOf(ClassDescriptor::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTestClass" -> clazz
                "getDisplayName" -> clazz.simpleName
                "toString" -> clazz.name
                else -> throw UnsupportedOperationException(method.name)
            }
        } as ClassDescriptor

    private companion object {
        const val SCANNED_TEST_FLOOR = 200
    }
}
