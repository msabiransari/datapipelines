package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Unit tests for [ResultRetentionPolicy] local admission, binding replacement, pins,
 * deadlines, EXTENDED opt-in, and tightening-only recheck semantics (#1287, A.2).
 */
class ResultRetentionPolicyTest {
    private val workspaceId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val now = Instant.parse("2026-12-15T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `omitted settings preserve legacy caller TTL clamping`() {
        val policy = ResultRetentionPolicy(ResultConfig(), clock)
        val resolved = policy.resolveForExecution(workspaceId, "p1", "hash1", null, callerRequestedTtlSeconds = 1800)

        resolved.isPolicyControlled shouldBe false
        resolved.profile shouldBe null
        resolved.ttlSeconds shouldBe 1800L
    }

    @Test
    fun `normal class admits SHORT and STANDARD without binding, and refuses LONG and EXTENDED`() {
        val policy = ResultRetentionPolicy(ResultConfig(extendedEnabled = true), clock)

        val cacheOnly =
            policy.resolveForExecution(workspaceId, "p1", "hash1", ResultSettings(cache = true), callerRequestedTtlSeconds = 1800)
        cacheOnly.isPolicyControlled shouldBe true
        cacheOnly.profile shouldBe ResultRetentionProfile.SHORT
        cacheOnly.ttlSeconds shouldBe 300L

        val standard =
            policy.resolveForExecution(
                workspaceId,
                "p1",
                "hash1",
                ResultSettings(retention = ResultRetentionProfile.STANDARD),
                callerRequestedTtlSeconds = 120,
            )
        standard.profile shouldBe ResultRetentionProfile.STANDARD
        standard.ttlSeconds shouldBe 3600L

        val longRefused =
            policy.evaluatePolicy(workspaceId, "p1", "hash1", ResultSettings(retention = ResultRetentionProfile.LONG))
                .shouldBeInstanceOf<ResultPolicyDecision.Refused>()
        longRefused.reason shouldBe ResultPolicyReasons.DATA_CLASS

        val extRefused =
            policy.evaluatePolicy(workspaceId, "p1", "hash1", ResultSettings(retention = ResultRetentionProfile.EXTENDED))
                .shouldBeInstanceOf<ResultPolicyDecision.Refused>()
        extRefused.reason shouldBe ResultPolicyReasons.DATA_CLASS
    }

    @Test
    fun `explicit binding replaces normal class and never falls back on hash mismatch or expiry`() {
        val binding =
            RetentionBinding(
                dataClass = "restricted",
                allowedProfiles = setOf(ResultRetentionProfile.SHORT),
                bodyHash = "sha256:pinned",
                expiresAt = now.plusSeconds(120),
            )
        val config = ResultConfig(retentionBindings = mapOf(workspaceId to mapOf("p1" to binding)))
        val policy = ResultRetentionPolicy(config, clock)

        // Binding allows only SHORT -> STANDARD is denied even though normal class allows STANDARD.
        val stdDenied =
            policy.evaluatePolicy(workspaceId, "p1", "sha256:pinned", ResultSettings(retention = ResultRetentionProfile.STANDARD))
                .shouldBeInstanceOf<ResultPolicyDecision.Refused>()
        stdDenied.reason shouldBe ResultPolicyReasons.DATA_CLASS

        // Hash mismatch -> denied without falling back to normal class (even for SHORT!).
        val hashDenied =
            policy.evaluatePolicy(workspaceId, "p1", "sha256:different", ResultSettings(retention = ResultRetentionProfile.SHORT))
                .shouldBeInstanceOf<ResultPolicyDecision.Refused>()
        hashDenied.reason shouldBe ResultPolicyReasons.DATA_CLASS

        // Matching pin -> allowed and clamped to binding deadline (120s < 300s SHORT duration).
        val shortAllowed =
            policy.resolveForExecution(workspaceId, "p1", "sha256:pinned", ResultSettings(retention = ResultRetentionProfile.SHORT), null)
        shortAllowed.expiresAtFrom(now) shouldBe now.plusSeconds(120)

        // Expired binding -> denied even for SHORT (no fallback to normal class!).
        val expiredPolicy = ResultRetentionPolicy(config, Clock.fixed(now.plusSeconds(121), ZoneOffset.UTC))
        val expiredDenied =
            expiredPolicy.evaluatePolicy(workspaceId, "p1", "sha256:pinned", ResultSettings(retention = ResultRetentionProfile.SHORT))
                .shouldBeInstanceOf<ResultPolicyDecision.Refused>()
        expiredDenied.reason shouldBe ResultPolicyReasons.DEADLINE
    }

    @Test
    fun `EXTENDED requires both extendedEnabled opt-in and binding approval`() {
        val binding =
            RetentionBinding(
                dataClass = "warehouse_export",
                allowedProfiles = setOf(ResultRetentionProfile.LONG, ResultRetentionProfile.EXTENDED),
            )
        val disabledConfig =
            ResultConfig(
                extendedEnabled = false,
                retentionBindings = mapOf(workspaceId to mapOf("p1" to binding)),
            )
        val ex =
            shouldThrow<DatapipelinesException> {
                ResultRetentionPolicy(disabledConfig, clock).resolveForExecution(
                    workspaceId,
                    "p1",
                    "h1",
                    ResultSettings(retention = ResultRetentionProfile.EXTENDED),
                    null,
                )
            }
        ex.code shouldBe PipelineErrorCodes.Result.POLICY_UNAVAILABLE
        ex.details["reason"] shouldBe ResultPolicyReasons.DISABLED

        val enabled =
            ResultRetentionPolicy(disabledConfig.copy(extendedEnabled = true), clock)
                .resolveForExecution(workspaceId, "p1", "h1", ResultSettings(retention = ResultRetentionProfile.EXTENDED), null)
        enabled.ttlSeconds shouldBe 604_800L
    }

    @Test
    fun `recheck tightens or deletes stored results and never extends stored expiry`() {
        val writtenAt = now
        val originalExpiresAt = now.plusSeconds(3600)
        val tighterConfig =
            ResultConfig(
                retentionDurations =
                    mapOf(
                        ResultRetentionProfile.SHORT to 300L,
                        ResultRetentionProfile.STANDARD to 1200L,
                        ResultRetentionProfile.LONG to 7200L,
                        ResultRetentionProfile.EXTENDED to 86_400L,
                    ),
            )
        val tightened =
            ResultRetentionPolicy(tighterConfig, clock).recheckStored(
                profile = ResultRetentionProfile.STANDARD,
                workspaceId = workspaceId,
                pipelineName = "p1",
                bodyHash = "h1",
                writtenAt = writtenAt,
                storedExpiresAt = originalExpiresAt,
            ).shouldBeInstanceOf<StoredRetentionRecheck.Tighten>()
        tightened.newExpiresAt shouldBe writtenAt.plusSeconds(1200)

        // Subsequent relaxation cannot extend past storedExpiresAt!
        val looserConfig =
            ResultConfig(
                retentionDurations =
                    mapOf(
                        ResultRetentionProfile.SHORT to 900L,
                        ResultRetentionProfile.STANDARD to 7200L,
                        ResultRetentionProfile.LONG to 86_400L,
                        ResultRetentionProfile.EXTENDED to 604_800L,
                    ),
            )
        val capped =
            ResultRetentionPolicy(looserConfig, clock).recheckStored(
                profile = ResultRetentionProfile.STANDARD,
                workspaceId = workspaceId,
                pipelineName = "p1",
                bodyHash = "h1",
                writtenAt = writtenAt,
                storedExpiresAt = originalExpiresAt,
            ).shouldBeInstanceOf<StoredRetentionRecheck.Keep>()
        capped.expiresAt shouldBe originalExpiresAt

        // Disabling EXTENDED removes previously stored EXTENDED results!
        val binding = RetentionBinding("approved", setOf(ResultRetentionProfile.EXTENDED))
        val disabledExt =
            ResultRetentionPolicy(
                ResultConfig(extendedEnabled = false, retentionBindings = mapOf(workspaceId to mapOf("p1" to binding))),
                clock,
            ).recheckStored(
                profile = ResultRetentionProfile.EXTENDED,
                workspaceId = workspaceId,
                pipelineName = "p1",
                bodyHash = "h1",
                writtenAt = writtenAt,
                storedExpiresAt = now.plusSeconds(86_400),
            ).shouldBeInstanceOf<StoredRetentionRecheck.Remove>()
        disabledExt.reason shouldBe ResultPolicyReasons.DISABLED
    }
}
