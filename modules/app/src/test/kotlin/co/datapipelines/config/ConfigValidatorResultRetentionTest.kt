package co.datapipelines.config

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Startup validation rules for `datapipelines.result.*` retention policy config (#1287, A.2).
 */
class ConfigValidatorResultRetentionTest {
    private fun validSnapshot() = ConfigSnapshots.valid()

    @Test
    fun `valid retention durations, budgets, and bindings pass startup validation`() {
        val ws = UUID.randomUUID().toString()
        val snap =
            validSnapshot().copy(
                resultRetention =
                    ResultRetentionSnapshot(
                        maxSizeBytes = "104857600",
                        extendedEnabled = "false",
                        retention =
                            mapOf(
                                "short" to "900",
                                "standard" to "3600",
                                "long" to "86400",
                                "extended" to "604800",
                            ),
                        workspaceBudgets =
                            mapOf(
                                "default" to mapOf("max-bytes" to "419430400", "max-concurrent-fills" to "2", "max-results" to "64"),
                                ws to mapOf("max-bytes" to "838860800", "max-concurrent-fills" to "4", "max-results" to "128"),
                            ),
                        retentionBindings =
                            mapOf(
                                ws to
                                    mapOf(
                                        "finance/daily_report" to
                                            mapOf(
                                                "data-class" to "approved_reporting",
                                                "allowed-profiles" to listOf("SHORT", "LONG"),
                                                "body-hash" to "sha256:abc",
                                                "expires-at" to "2030-01-01T00:00:00Z",
                                            ),
                                    ),
                            ),
                    ),
            )
        ConfigValidator.validate(snap).violations.shouldBeEmpty()
    }

    @Test
    fun `max-size-bytes overflow, invalid extended-enabled, and non-increasing durations fail startup`() {
        val overflow = ((Long.MAX_VALUE / 4L) + 1L).toString()
        val overflowReport =
            ConfigValidator.validate(
                validSnapshot().copy(resultRetention = ResultRetentionSnapshot(maxSizeBytes = overflow)),
            )
        overflowReport.violations.shouldNotBeEmpty()
        overflowReport.violations.first() shouldContain "datapipelines.result.max-size-bytes"

        val badBool =
            ConfigValidator.validate(
                validSnapshot().copy(resultRetention = ResultRetentionSnapshot(extendedEnabled = "yes")),
            )
        badBool.violations.single() shouldContain "datapipelines.result.extended-enabled"

        val nonIncreasing =
            ConfigValidator.validate(
                validSnapshot().copy(
                    resultRetention =
                        ResultRetentionSnapshot(
                            retention = mapOf("short" to "3600", "standard" to "3600", "long" to "86400", "extended" to "604800"),
                        ),
                ),
            )
        nonIncreasing.violations.single() shouldContain "strictly increasing"
    }

    @Test
    fun `missing budget leaves, invalid workspace keys, wrong-case profiles, and bad timestamps fail startup`() {
        val ws = UUID.randomUUID().toString()
        val badBudget =
            ConfigValidator.validate(
                validSnapshot().copy(
                    resultRetention =
                        ResultRetentionSnapshot(
                            workspaceBudgets =
                                mapOf(
                                    "not-a-uuid" to mapOf("max-bytes" to "1024", "max-concurrent-fills" to "0"),
                                ),
                        ),
                ),
            )
        badBudget.violations.any { it.contains("must be 'default' or a workspace UUID") }
        badBudget.violations.any { it.contains("max-concurrent-fills") }
        badBudget.violations.any { it.contains("max-results") }

        val badBinding =
            ConfigValidator.validate(
                validSnapshot().copy(
                    resultRetention =
                        ResultRetentionSnapshot(
                            retentionBindings =
                                mapOf(
                                    "not-a-uuid" to emptyMap(),
                                    ws to
                                        mapOf(
                                            "p1" to
                                                mapOf(
                                                    "data-class" to " ",
                                                    "allowed-profiles" to listOf("long"),
                                                    "body-hash" to "  ",
                                                    "expires-at" to "not-iso",
                                                ),
                                        ),
                                ),
                        ),
                ),
            )
        badBinding.violations.any { it.contains("key must be a workspace UUID") }
        badBinding.violations.any { it.contains("data-class") }
        badBinding.violations.any { it.contains("allowed-profiles") }
        badBinding.violations.any { it.contains("body-hash") }
        badBinding.violations.any { it.contains("expires-at") }
    }
}
