package co.datapipelines.config

import co.datapipelines.web.config.PagesProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.mock.env.MockEnvironment

class PagesLimitsStartupTest {
    private val prefix = "datapipelines.pages"
    private val limits =
        mapOf(
            "max-components" to 32L,
            "max-bindings" to 4L,
            "max-rows" to 100L,
            "max-design-bytes" to 262144L,
            "max-projected-bytes" to 1048576L,
            "max-response-bytes" to 1048576L,
            "deadline-ms" to 3000L,
            "connection-limit" to 24L,
        )

    @TestFactory
    fun endpoints() =
        limits.flatMap { (name, ceiling) ->
            listOf(null, 1L, ceiling).map { value ->
                dynamicTest("$name = $value") {
                    val env = MockEnvironment()
                    if (value != null) env.setProperty("$prefix.$name", value.toString())
                    assertLimits(env, limits + (name to (value ?: ceiling)))
                }
            }
        }

    @TestFactory
    fun invalid() =
        limits.flatMap { (name, ceiling) ->
            listOf("0", "-1", "1.5", "abc", (ceiling + 1).toString()).map { raw ->
                dynamicTest("$name refuses $raw") {
                    val env = MockEnvironment().withProperty("$prefix.$name", raw)
                    val error = assertThrows(IllegalStateException::class.java) { ConfigValidator(env).validateOnStartup() }
                    assertTrue(error.message.orEmpty().contains("$prefix.$name"))
                }
            }
        }

    @Test
    fun independentlyBoundByteLimits() {
        for ((design, projected) in listOf(10L to 1L, 1L to 10L)) {
            val env = MockEnvironment()
            env.setProperty("$prefix.max-design-bytes", design.toString())
            env.setProperty("$prefix.max-projected-bytes", projected.toString())
            assertLimits(env, limits + mapOf("max-design-bytes" to design, "max-projected-bytes" to projected))
        }
    }

    private fun assertLimits(
        env: MockEnvironment,
        expected: Map<String, Long>,
    ) {
        val report = ConfigValidator.validate(ConfigValidator.snapshotFrom(env))
        assertTrue(report.violations.none { prefix in it }, report.violations.toString())
        val properties = Binder.get(env).bindOrCreate(prefix, PagesProperties::class.java)
        val actual =
            mapOf(
                "max-components" to properties.maxComponents,
                "max-bindings" to properties.maxBindings,
                "max-rows" to properties.maxRows,
                "max-design-bytes" to properties.maxDesignBytes,
                "max-projected-bytes" to properties.maxProjectedBytes,
                "max-response-bytes" to properties.maxResponseBytes,
                "deadline-ms" to properties.deadlineMs,
                "connection-limit" to properties.connectionLimit,
            )
        assertEquals(expected, actual)
    }
}
