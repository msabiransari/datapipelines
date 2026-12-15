package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.pipeline.ResultSettings
import co.datapipelines.typesystem.DatapipelinesException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Closed `details.reason` vocabulary for local result retention policy refusals (#1287). */
object ResultPolicyReasons {
    const val MISSING_PROFILE = "missing_profile"
    const val DISABLED = "disabled"
    const val DATA_CLASS = "data_class"
    const val BUDGET = "budget"
    const val DEADLINE = "deadline"

    val ALL: Set<String> = setOf(MISSING_PROFILE, DISABLED, DATA_CLASS, BUDGET, DEADLINE)
}

/**
 * Trusted server-resolved retention outcome for one root execution (#1287).
 *
 * Resolved ONCE at root execution setup and carried separately from caller input through
 * recording, materialization, status, replay, and response construction. Neither
 * `PipelineExecutor` nor any downstream surface re-clamps a policy-controlled outcome.
 */
data class ResolvedResultRetention(
    /** Effective lifetime in seconds (profile duration clamped to any binding deadline, or legacy clamped TTL). */
    val ttlSeconds: Long,
    /** Non-null when `settings.result` controls retention (`cache: true` or explicit `retention`). */
    val profile: ResultRetentionProfile? = null,
    /** Whether the pipeline declared `cache: true` (R01 still executes independently without sharing). */
    val cacheDeclared: Boolean = false,
    /** Workspace owning this execution's result and budget accounting. */
    val workspaceId: UUID? = null,
    /** Exact pipeline name at execution setup (persisted with policy-controlled Redis metadata). */
    val pipelineName: String? = null,
    /** Exact canonical body hash at execution setup (persisted with policy-controlled Redis metadata). */
    val bodyHash: String? = null,
    /** Approved local data class (`normal` or local binding's data class). */
    val dataClass: String? = null,
    /** Optional absolute UTC deadline from the matching local retention binding. */
    val deadline: Instant? = null,
    /** Resolved workspace budget for policy-controlled capacity reservation. */
    val budget: WorkspaceResultBudget? = null,
) {
    val isPolicyControlled: Boolean
        get() = profile != null

    /** Computes absolute expiry from [writtenAt], never exceeding [deadline]. */
    fun expiresAtFrom(writtenAt: Instant): Instant {
        val candidate = writtenAt.plusSeconds(ttlSeconds)
        return if (deadline != null && deadline.isBefore(candidate)) deadline else candidate
    }
}

/** Outcome of evaluating local retention policy for a pipeline declaration. */
sealed interface ResultPolicyDecision {
    /** Omitted uncached retention — legacy caller-controlled TTL clamping applies. */
    data object Legacy : ResultPolicyDecision

    /** Policy-controlled declaration admitted under current local configuration. */
    data class Allowed(
        val resolved: ResolvedResultRetention,
    ) : ResultPolicyDecision

    /** Declaration refused by current local configuration. */
    data class Refused(
        val profile: ResultRetentionProfile,
        val reason: String,
        val message: String,
    ) : ResultPolicyDecision
}

/** Outcome of rechecking a policy-controlled stored result against current local configuration. */
sealed interface StoredRetentionRecheck {
    /** Still eligible with unchanged expiry. */
    data class Keep(
        val expiresAt: Instant,
    ) : StoredRetentionRecheck

    /** Still eligible, but stricter local duration or deadline reduced expiry (never extended). */
    data class Tighten(
        val newExpiresAt: Instant,
    ) : StoredRetentionRecheck

    /** No longer eligible (disabled, missing profile/binding, mismatched hash, or deadline reached) — delete and refuse. */
    data class Remove(
        val reason: String,
    ) : StoredRetentionRecheck
}

/**
 * Evaluates local result retention configuration ([ResultConfig]) for release, activation,
 * import, promotion, execution admission, and stored-result rechecks (#1287).
 */
class ResultRetentionPolicy(
    val config: ResultConfig,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * Evaluates local policy for [resultSettings] at [now] without consuming capacity.
     * Used at release/activation (400), import/promotion (409), and root execution setup (503).
     */
    @Suppress("ReturnCount")
    fun evaluatePolicy(
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        resultSettings: ResultSettings?,
        now: Instant = clock.instant(),
    ): ResultPolicyDecision {
        if (resultSettings == null || !resultSettings.isPolicyControlled) return ResultPolicyDecision.Legacy
        val profile = requireNotNull(resultSettings.effectiveProfile)
        val duration =
            config.retentionDurations[profile]?.takeIf { it > 0 }
                ?: return refused(profile, ResultPolicyReasons.MISSING_PROFILE, "Retention profile ${profile.wire} is not configured.")
        if (profile == ResultRetentionProfile.EXTENDED && !config.extendedEnabled) {
            return refused(
                profile,
                ResultPolicyReasons.DISABLED,
                "Retention profile EXTENDED is disabled on this deployment.",
            )
        }
        val bindingCheck = checkBinding(workspaceId, pipelineName, bodyHash, profile, now)
        if (bindingCheck is BindingOutcome.Refused) return refused(profile, bindingCheck.reason, bindingCheck.message)
        val allowed = bindingCheck as BindingOutcome.Allowed
        val budget = config.budgetFor(workspaceId)
        if (budget.maxBytes < config.maxSizeBytes) {
            return refused(
                profile,
                ResultPolicyReasons.BUDGET,
                "Workspace result byte budget is smaller than the configured single-result byte cap.",
            )
        }
        val effectiveTtl = effectiveTtlWithDeadline(duration, allowed.deadline, now)
        if (effectiveTtl < 1L) {
            return refused(
                profile,
                ResultPolicyReasons.DEADLINE,
                "The local retention binding deadline has elapsed.",
            )
        }
        return ResultPolicyDecision.Allowed(
            ResolvedResultRetention(
                ttlSeconds = effectiveTtl,
                profile = profile,
                cacheDeclared = resultSettings.cacheEnabled,
                workspaceId = workspaceId,
                pipelineName = pipelineName,
                bodyHash = bodyHash,
                dataClass = allowed.dataClass,
                deadline = allowed.deadline,
                budget = budget,
            ),
        )
    }

    /**
     * Resolves the trusted [ResolvedResultRetention] for one root execution.
     *
     * - Omitted uncached retention → legacy clamp of [callerRequestedTtlSeconds] (or [legacyDefaultTtlSeconds]
     *   when caller omitted a header; schedules pass `config.ttlMaxSeconds`).
     * - Explicit retention or `cache: true` → ignores caller TTL completely and enforces local policy
     *   (throws `503 result.policy_unavailable` on refusal).
     */
    fun resolveForExecution(
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        resultSettings: ResultSettings?,
        callerRequestedTtlSeconds: Long? = null,
        legacyDefaultTtlSeconds: Long = config.ttlDefaultSeconds,
        now: Instant = clock.instant(),
    ): ResolvedResultRetention =
        when (val decision = evaluatePolicy(workspaceId, pipelineName, bodyHash, resultSettings, now)) {
            is ResultPolicyDecision.Legacy -> {
                val effective =
                    if (callerRequestedTtlSeconds != null) {
                        config.effectiveTtlSeconds(callerRequestedTtlSeconds)
                    } else {
                        legacyDefaultTtlSeconds.coerceIn(config.ttlMinSeconds, config.ttlMaxSeconds)
                    }
                ResolvedResultRetention(ttlSeconds = effective)
            }

            is ResultPolicyDecision.Allowed -> {
                decision.resolved
            }

            is ResultPolicyDecision.Refused -> {
                throw policyUnavailable(decision.profile, decision.reason, decision.message)
            }
        }

    /** Throws 400 `pipeline.validation.result_policy_invalid` when policy refuses release/activation. */
    fun requireForReleaseOrActivation(
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        resultSettings: ResultSettings?,
    ) {
        val decision = evaluatePolicy(workspaceId, pipelineName, bodyHash, resultSettings)
        if (decision is ResultPolicyDecision.Refused) {
            throw DatapipelinesException(
                code = PipelineErrorCodes.Validation.RESULT_POLICY_INVALID,
                message = decision.message,
                details =
                    mapOf(
                        "path" to policyPath(resultSettings),
                        "reason" to decision.reason,
                        "profile" to decision.profile.wire,
                    ),
            )
        }
    }

    /** Throws 409 `pipeline.import.result_policy_conflict` when policy refuses import/promotion receipt. */
    fun requireForImportOrPromotion(
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        resultSettings: ResultSettings?,
    ) {
        val decision = evaluatePolicy(workspaceId, pipelineName, bodyHash, resultSettings)
        if (decision is ResultPolicyDecision.Refused) {
            throw DatapipelinesException(
                code = PipelineErrorCodes.Import.RESULT_POLICY_CONFLICT,
                message = decision.message,
                details =
                    mapOf(
                        "path" to policyPath(resultSettings),
                        "reason" to decision.reason,
                        "profile" to decision.profile.wire,
                    ),
            )
        }
    }

    /**
     * Rechecks a stored policy-controlled result against current local configuration at write completion,
     * before describe/page/export, at startup, and during scheduled cleanup.
     *
     * Applies the earliest of [storedExpiresAt], `[writtenAt] + currentDuration`, and any binding deadline.
     * Never extends [storedExpiresAt].
     */
    @Suppress("ReturnCount")
    fun recheckStored(
        profile: ResultRetentionProfile,
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        writtenAt: Instant,
        storedExpiresAt: Instant,
        now: Instant = clock.instant(),
    ): StoredRetentionRecheck {
        if (!storedExpiresAt.isAfter(now)) return StoredRetentionRecheck.Remove(ResultPolicyReasons.DEADLINE)
        val duration =
            config.retentionDurations[profile]?.takeIf { it > 0 }
                ?: return StoredRetentionRecheck.Remove(ResultPolicyReasons.MISSING_PROFILE)
        if (profile == ResultRetentionProfile.EXTENDED && !config.extendedEnabled) {
            return StoredRetentionRecheck.Remove(ResultPolicyReasons.DISABLED)
        }
        val bindingCheck = checkBinding(workspaceId, pipelineName, bodyHash, profile, now)
        if (bindingCheck is BindingOutcome.Refused) return StoredRetentionRecheck.Remove(bindingCheck.reason)
        val allowed = bindingCheck as BindingOutcome.Allowed

        val durationCap = writtenAt.plusSeconds(duration)
        var effective = if (durationCap.isBefore(storedExpiresAt)) durationCap else storedExpiresAt
        if (allowed.deadline != null && allowed.deadline.isBefore(effective)) {
            effective = allowed.deadline
        }
        if (!effective.isAfter(now)) return StoredRetentionRecheck.Remove(ResultPolicyReasons.DEADLINE)
        return if (effective.isBefore(storedExpiresAt)) {
            StoredRetentionRecheck.Tighten(effective)
        } else {
            StoredRetentionRecheck.Keep(storedExpiresAt)
        }
    }

    /** Builds the 503 `result.policy_unavailable` refusal for admission or budget exhaustion. */
    fun policyUnavailable(
        profile: ResultRetentionProfile?,
        reason: String,
        message: String,
    ): DatapipelinesException =
        DatapipelinesException(
            code = PipelineErrorCodes.Result.POLICY_UNAVAILABLE,
            message = message,
            details =
                buildMap {
                    put("reason", reason)
                    profile?.let { put("profile", it.wire) }
                },
        )

    @Suppress("ReturnCount")
    private fun checkBinding(
        workspaceId: UUID,
        pipelineName: String,
        bodyHash: String?,
        profile: ResultRetentionProfile,
        now: Instant,
    ): BindingOutcome {
        val binding = config.bindingFor(workspaceId, pipelineName)
        if (binding != null) {
            if (binding.bodyHash != null && (bodyHash == null || !binding.bodyHash.equals(bodyHash, ignoreCase = true))) {
                return BindingOutcome.Refused(
                    ResultPolicyReasons.DATA_CLASS,
                    "Local retention binding body_hash pin does not match this pipeline version.",
                )
            }
            if (binding.expiresAt != null && !binding.expiresAt.isAfter(now)) {
                return BindingOutcome.Refused(
                    ResultPolicyReasons.DEADLINE,
                    "Local retention binding deadline has expired.",
                )
            }
            if (profile !in binding.allowedProfiles) {
                return BindingOutcome.Refused(
                    ResultPolicyReasons.DATA_CLASS,
                    "Local retention binding does not allow profile ${profile.wire}.",
                )
            }
            return BindingOutcome.Allowed(binding.dataClass, binding.expiresAt)
        }
        if (profile == ResultRetentionProfile.LONG || profile == ResultRetentionProfile.EXTENDED) {
            return BindingOutcome.Refused(
                ResultPolicyReasons.DATA_CLASS,
                "Retention profile ${profile.wire} requires an explicit local retention binding.",
            )
        }
        return BindingOutcome.Allowed(NORMAL_DATA_CLASS, null)
    }

    private fun effectiveTtlWithDeadline(
        durationSeconds: Long,
        deadline: Instant?,
        now: Instant,
    ): Long {
        if (deadline == null) return durationSeconds
        val untilDeadline = Duration.between(now, deadline).seconds
        return minOf(durationSeconds, untilDeadline)
    }

    private fun policyPath(settings: ResultSettings?): String =
        if (settings?.retention != null) "settings.result.retention" else "settings.result"

    private fun refused(
        profile: ResultRetentionProfile,
        reason: String,
        message: String,
    ) = ResultPolicyDecision.Refused(profile, reason, message)

    private sealed interface BindingOutcome {
        data class Allowed(
            val dataClass: String,
            val deadline: Instant?,
        ) : BindingOutcome

        data class Refused(
            val reason: String,
            val message: String,
        ) : BindingOutcome
    }

    companion object {
        const val NORMAL_DATA_CLASS = "normal"
    }
}
