package co.datapipelines.authorization

/**
 * Authoritative ownership scope of an authority or reduction target resolved on the metadata primary before
 * closing fences (#1286 D2, #1293, #1298).
 */
sealed interface ResolvedTargetScope {
    /** Instance-wide System target in namespace `"system"`. Requires [WriteScopeKind.SYSTEM]. */
    data object SystemInstance : ResolvedTargetScope

    /** Shared upstream provider trust in namespace `"shared"`. Requires [WriteScopeKind.SYSTEM] and [AuthorityKind.UPSTREAM]. */
    data class SharedUpstream(
        val providerId: String,
    ) : ResolvedTargetScope {
        init {
            require(providerId.isNotBlank()) { "providerId must not be blank" }
        }
    }

    /**
     * One shared System entry approval in namespace `"shared"` (#1338). Requires [WriteScopeKind.SYSTEM] and
     * [AuthorityKind.ENTRY_APPROVAL]; no Business, tenant or workspace caller reaches it, whichever side it serves.
     */
    data class SharedEntryApproval(
        val approvalId: String,
    ) : ResolvedTargetScope {
        init {
            require(approvalId.isNotBlank()) { "approvalId must not be blank" }
        }
    }

    /**
     * Workspace-owned System target in namespace `"system"`. Permitted to [WriteScopeKind.SYSTEM] or matching
     * [WriteScopeKind.WORKSPACE].
     */
    data class Workspace(
        val workspaceId: String,
    ) : ResolvedTargetScope {
        init {
            require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        }
    }

    /** Business-wide target in Business [namespace]. Requires [WriteScopeKind.BUSINESS] in [namespace]. */
    data class BusinessWide(
        val namespace: String,
    ) : ResolvedTargetScope {
        init {
            require(namespace.isNotBlank() && namespace != "system" && namespace != "shared") {
                "Invalid Business namespace"
            }
        }
    }

    /**
     * Tenant-owned Business target in Business [namespace]. Permitted to [WriteScopeKind.BUSINESS] in [namespace]
     * or matching [WriteScopeKind.TENANT] in [namespace].
     */
    data class Tenant(
        val namespace: String,
        val tenantId: String,
    ) : ResolvedTargetScope {
        init {
            require(namespace.isNotBlank() && namespace != "system" && namespace != "shared") {
                "Invalid Business namespace"
            }
            require(tenantId.isNotBlank()) { "tenantId must not be blank" }
        }
    }
}

/** Result of resolving the authoritative scope(s) of a [ClosureScope.Authority] target. */
sealed interface AuthorityScopeResolution {
    /** Every scope affected by closing this [ClosureScope.Authority] (non-empty; caller must cover ALL of [scopes]). */
    data class Resolved(
        val scopes: Set<ResolvedTargetScope>,
    ) : AuthorityScopeResolution {
        constructor(single: ResolvedTargetScope) : this(setOf(single))

        init {
            require(scopes.isNotEmpty()) { "Resolved authority target scopes must not be empty" }
        }
    }

    data class Unverified(
        val reason: String,
    ) : AuthorityScopeResolution

    data class Unavailable(
        val reason: String,
    ) : AuthorityScopeResolution
}

/** Result of resolving the authoritative scope of every [ReductionBinding] in a [ClosureScope.Reduction]. */
sealed interface ReductionScopeResolution {
    /** Authoritative scope for every [ReductionBinding] in `reduction.bindings` (keys must equal `reduction.bindings`). */
    data class Resolved(
        val byBinding: Map<ReductionBinding, ResolvedTargetScope>,
    ) : ReductionScopeResolution {
        init {
            require(byBinding.isNotEmpty()) { "Resolved reduction binding scopes must not be empty" }
        }
    }

    data class Unverified(
        val reason: String,
    ) : ReductionScopeResolution

    data class Unavailable(
        val reason: String,
    ) : ReductionScopeResolution
}

/**
 * Primary-metadata resolver proving the authoritative target scope(s) of a [ClosureScope.Authority] or
 * [ClosureScope.Reduction] before any `write_fences` row is inserted, locked, or closed (#1286 D2).
 *
 * Called twice inside `TransitionCoordinator.begin`:
 * 1. `underFenceLocks = false` — non-locking primary read before `insertFence` / `lockFencesForUpdate` so an
 *    unauthorized caller never inserts, locks, or contends on foreign fences.
 * 2. `underFenceLocks = true` — re-verification inside the same primary transaction after `lockFencesForUpdate`
 *    and before `closeJoining` / `insertTransition`, taking `FOR SHARE` target locks in the global lock order
 *    (`lockCommand -> write_fences -> target authority rows`).
 *
 * Mandatory consumer wiring:
 * - `#1293` (`ProviderRegistry` / `ClientRegistry`): resolve `public.auth_providers(id)` to
 *   [ResolvedTargetScope.SharedUpstream] for `"shared"` [AuthorityKind.UPSTREAM] trust revocations (permitted
 *   solely to [WriteScopeKind.SYSTEM]) and [ResolvedTargetScope.SystemInstance] for `"system"` provider policy
 *   changes; resolve `business_auth` `provider_bindings`, `clients`, `services`, and Business-wide
 *   `admissions`/`tenant-bindings` to [ResolvedTargetScope.BusinessWide]; resolve single-tenant grants/bindings
 *   to [ResolvedTargetScope.Tenant] and multi-tenant principals/admissions to their complete set of affected
 *   scopes; return [AuthorityScopeResolution.Unverified] for unknown or foreign IDs; and acquire `FOR SHARE`
 *   parent/target locks in `#1293` §A.3 order when [underFenceLocks] is `true`.
 * - `#1298` (`AccessActivation`): populate `ReductionBinding(..., scope, tenantId, workspaceId)` for every
 *   narrowed binding; resolve System workspace activation reductions to [ResolvedTargetScope.Workspace] (or
 *   [ResolvedTargetScope.SystemInstance] if instance-wide) and Business activation / Option C custom-role
 *   reductions (executed at explicit [WriteScopeKind.BUSINESS]) to [ResolvedTargetScope.BusinessWide] or
 *   [ResolvedTargetScope.Tenant] per binding in `business_auth`; return [ReductionScopeResolution.Unverified]
 *   for any missing or foreign binding; and re-verify under `underFenceLocks == true` in `#1298` §A.3.2 lock
 *   order after `write_fences`.
 */
interface TransitionTargetResolver {
    fun resolveAuthority(
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): AuthorityScopeResolution

    fun resolveReduction(
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): ReductionScopeResolution

    companion object {
        /** Fail-closed sentinel; never a permissive fallback. */
        val FAIL_CLOSED: TransitionTargetResolver =
            object : TransitionTargetResolver {
                override fun resolveAuthority(
                    authority: ClosureScope.Authority,
                    context: VerifiedTransitionContext,
                    underFenceLocks: Boolean,
                ): AuthorityScopeResolution = AuthorityScopeResolution.Unverified("target_scope_resolver_unconfigured")

                override fun resolveReduction(
                    reduction: ClosureScope.Reduction,
                    context: VerifiedTransitionContext,
                    underFenceLocks: Boolean,
                ): ReductionScopeResolution = ReductionScopeResolution.Unverified("target_scope_resolver_unconfigured")
            }
    }
}
