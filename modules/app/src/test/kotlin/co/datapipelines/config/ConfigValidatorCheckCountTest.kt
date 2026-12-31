package co.datapipelines.config

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import java.io.File

/**
 * `CHECK_COUNT` is hand-maintained and the startup log quotes it: "Configuration validated (N
 * checks, configuration.md §7)". It has drifted before — 021/F10 found the literal claiming 10
 * against 9 functions — and nothing failed, because a number in a log line has no other reader.
 *
 * This is that reader. The literal is checked against the `check*` functions [ConfigValidator]
 * actually declares, so the next check added without touching the constant turns the build red
 * instead of quietly making the boot log lie.
 *
 * Source text rather than reflection, deliberately: the functions are `private` members of a
 * companion object, and Kotlin's compilation of those is an implementation detail this guard
 * must not depend on. It is the same shape [BootstrapConfigKeysSpecDriftTest] uses to read
 * `application.yml` and `configuration.md`.
 */
class ConfigValidatorCheckCountTest {
    @Test
    fun `CHECK_COUNT equals the number of check functions ConfigValidator declares`() {
        val declared = checkFunctionNames()

        // Non-vacuity: a regex that matched nothing would otherwise "pass" against a zeroed
        // constant, and a guard that cannot go red is not a guard.
        declared.size shouldBeGreaterThan 1
        declared shouldContain "checkRequiredKeys"

        declared.size shouldBe ConfigValidator.CHECK_COUNT
    }

    @Test
    fun managedActivitySkipsOnlyTheDeploymentCheck() {
        val environment = MockEnvironment().withProperty("datapipelines.ui.actively-developed-days", "invalid")
        val managed = ConfigValidator.snapshotFrom(environment, activityManaged = true)
        val external = ConfigValidator.snapshotFrom(environment, activityManaged = false)
        managed.uiActivelyDevelopedDays shouldBe null
        external.uiActivelyDevelopedDays shouldBe "invalid"
        val healthy = ConfigSnapshots.valid()
        ConfigValidator.validate(healthy.copy(uiActivelyDevelopedDays = managed.uiActivelyDevelopedDays)).violations shouldBe emptyList()
        ConfigValidator.validate(healthy.copy(uiActivelyDevelopedDays = external.uiActivelyDevelopedDays)).violations.size shouldBe 1
    }

    /**
     * EVERY rule file. 075 lifted the four posture rules into `PostureRules.kt` (the
     * companion had outgrown the build's own size guard) and 137 the two mail rules into
     * `MailRules.kt`; counting only `ConfigValidator.kt` would then have let those checks
     * leave the number the boot line quotes without a word.
     */
    private fun checkFunctionNames(): List<String> =
        RULE_FILES
            .flatMap { CHECK_FUNCTION.findAll(repoFile(it).readText()).map { m -> m.groupValues[1] } }
            .distinct()
            .sorted()

    /** The repo root is the nearest ancestor holding `settings.gradle.kts` (the house locator). */
    private fun repoFile(relative: String): File {
        var dir = File(".").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            dir = dir.parentFile ?: error("settings.gradle.kts not found above ${File(".").absolutePath}")
        }
        return File(dir, relative).also { check(it.isFile) { "missing $relative" } }
    }

    private companion object {
        val CHECK_FUNCTION = Regex("""fun (check[A-Z][A-Za-z0-9]*)\(""")

        val RULE_FILES =
            listOf(
                "modules/app/src/main/kotlin/co/datapipelines/config/ConfigValidator.kt",
                "modules/app/src/main/kotlin/co/datapipelines/config/OrgSettingsRules.kt",
                "modules/app/src/main/kotlin/co/datapipelines/config/PostureRules.kt",
                // #819 — the process memory admission, its own file.
                "modules/app/src/main/kotlin/co/datapipelines/config/ProcessMemoryAdmission.kt",
                // 137 — the two §3.27 mail rules, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/MailRules.kt",
                // 7b — the §3.28 script bounds, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/ScriptRules.kt",
                // 224 — the demo-key and key-budget rules, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/DemoApiRules.kt",
                // #194 — the §3.30 parameter-engine bounds, split out like the script ones.
                "modules/app/src/main/kotlin/co/datapipelines/config/ParametersRules.kt",
                // #279 — the §3.31 request-limit bounds, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/RequestLimitsRules.kt",
                // #10 L1a — the §3.33 dashboard documents' bounds, split out like the parameters' ones.
                "modules/app/src/main/kotlin/co/datapipelines/config/VisualizationRules.kt",
                // #10 L2 — the §3.34 dashboard runtime's bounds and relations, likewise.
                "modules/app/src/main/kotlin/co/datapipelines/config/DashboardRuntimeRules.kt",
                // #488 — the §3.1 Redis client bounds, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/RedisRules.kt",
                // #598b — the §3.10 actively developed window, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/UiRules.kt",
                // #655 — the §3.4 provider-protocol rule, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/AuthProviderRules.kt",
                // #442b — the §3.29 scheduler-notification rule, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/SchedulerNotificationRules.kt",
                // #785 — the §3.36 managed-lake rules, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/LakeRules.kt",
                // #325 — the §3.2 lifecycle-write ceiling, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/ExecutorRules.kt",
                // #957 — the scheduler-threads rule for lake maintenance (D9), split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/SchedulerThreadsRules.kt",
                // #1043 — the §3.22 capture window and detail retention, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/EndpointCaptureRules.kt",
                // #523 — the §3.19 promotion plan bounds, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/PromotionPlanRules.kt",
                // #1236 — the metadata database's two logins, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/MetadataDatabaseRules.kt",
                // #1292 — optional Business feature switch (§3.37).
                "modules/app/src/main/kotlin/co/datapipelines/config/PagesAdmissionRules.kt",
                "modules/app/src/main/kotlin/co/datapipelines/config/BusinessRules.kt",
                // #1237 — OAuth toggle origin and shared MFA rate-limit bounds, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/AuthOAuthRules.kt",
                // #1287 — result retention durations, opt-in, workspace budgets, and bindings, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/ResultRetentionRules.kt",
                // #1363 — the §3.38 configuration refresh timers, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/ConfigurationTimerRules.kt",
                // #1417 — whether management sign-in requires an authenticator, split out for the same size reason.
                "modules/app/src/main/kotlin/co/datapipelines/config/ManagementMfaRules.kt",
            )
    }
}
