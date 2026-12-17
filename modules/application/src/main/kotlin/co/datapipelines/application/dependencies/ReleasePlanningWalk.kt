package co.datapipelines.application.dependencies

import co.datapipelines.application.dependencies.dashboard.ParameterNamesConstraint
import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.CycleHandling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DependencyWalker
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.GraphLimits
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ReadIsolation
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.WorkMeter
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseClosure
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.ReleasePrerequisite
import co.datapipelines.pipeline.release.ReleaseRefusal
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The deadline of one release planning walk (record §25.4): ONE injected supplier, opened once per walk. G1 pinned it to
 * [Deadline.none]; #786 §E.3 wires a finite one of `metadata-timeout-seconds` (owner ruling 2026-11-08, 868 R1-4
 * option 1), and an expired walk is refused `<family>.release.metadata_unavailable` by [ReleasePlanningWalk].
 */
fun interface ReleasePlanningDeadline {
    fun open(): Deadline

    companion object {
        /** The unbounded deadline — the directly constructed test default; production wires [after]. */
        val NONE = ReleasePlanningDeadline { Deadline.none() }

        /** A fresh deadline [budget] after [clock]'s now, for every walk. */
        fun after(
            budget: Duration,
            clock: Clock = Clock.systemUTC(),
        ): ReleasePlanningDeadline = ReleasePlanningDeadline { Deadline.after(budget, clock) }
    }
}

/**
 * The planning walk's batch and time bounds (#786 §E.3, record §25.4; configuration.md §3.35): the provider batch size,
 * the plan's cumulative metadata deadline and one statement's ceiling inside it. [DEFAULT] equals the documented
 * defaults and the contract's own.
 */
data class ReleasePlanningLimits(
    val resolveBatchSize: Int = GraphLimits.DEFAULT_RESOLVE_BATCH_SIZE,
    val metadataTimeout: Duration = GraphLimits.DEFAULT_METADATA_TIMEOUT,
    val statementTimeout: Duration = GraphLimits.DEFAULT_STATEMENT_TIMEOUT,
) {
    companion object {
        val DEFAULT = ReleasePlanningLimits()
    }
}

/** The release bounds as the walk's [GraphLimits] (brief B.5): `maxVersions` is the node bound, `maxBlockers` the diagnostic one. */
object ReleaseGraphLimits {
    fun of(
        bounds: ReleaseBounds,
        planning: ReleasePlanningLimits = ReleasePlanningLimits.DEFAULT,
    ): GraphLimits =
        GraphLimits(
            depth = bounds.maxDepth,
            nodes = bounds.maxVersions,
            edges = bounds.maxEdges,
            diagnostics = bounds.maxBlockers,
            wireBytes = bounds.maxWireBytes,
            lockWaitSeconds = bounds.lockWaitSeconds,
            resolveBatchSize = planning.resolveBatchSize,
            metadataTimeout = planning.metadataTimeout,
            statementTimeout = planning.statementTimeout,
        )
}

/** A planning walk's split snapshot (#873 §F.3 b): the artifact [closure] and the datasource [prerequisites] it needs. */
data class PlannedClosure(
    val closure: ReleaseClosure,
    val prerequisites: List<ReleasePrerequisite>,
)

/**
 * The release closure read through the neutral walk (#868 G1 section D.3): the registry's release families, the
 * [ReleaseClosureAdapter], purpose `RELEASE_PLANNING`, the caller as a member authority and the [deadline] supplier.
 *
 * - [plan] — the plan path's read: ONE explicitly read-only REPEATABLE READ transaction of its own ([planningTransaction]:
 *   `REQUIRES_NEW`, so it never joins a weaker caller), ended before the caller builds anything from the closure. Every
 *   provider batch reads the one snapshot (record §7.2 step 2, §7.3).
 * - [walkInCurrentTransaction] — the compatibility path's walk and the plan path's guarded re-walk, inside the release
 *   write transaction the coordinator already holds (unchanged: its isolation, its guard, its re-compare).
 *
 * Both walks fence their speculative reads with `speculativeReads` — in production a [SavepointReadIsolation] on the
 * same `metadataTransactionManager`, built by the companion's factory of that name — so a speculative read that fails
 * cannot leave either transaction aborted and turn into the walk's outcome (#868 R1, round 3).
 */
class ReleasePlanningWalk(
    registry: FamilyRegistry,
    bounds: ReleaseBounds,
    private val planningTransactions: TransactionOperations,
    private val speculativeReads: ReadIsolation,
    private val deadline: ReleasePlanningDeadline,
    private val clock: Clock = Clock.systemUTC(),
    private val planning: ReleasePlanningLimits = ReleasePlanningLimits.DEFAULT,
) {
    /** Stops at the first cycle, as `ReleaseGraph` refused there: no read after the refusal can overtake it (#868 R1). */
    private val walker = DependencyWalker(registry, ReleaseGraphLimits.of(bounds, planning), clock, CycleHandling.STOP)

    /** A34 (#873 R3): every walk — the plan's and the guarded re-walk — evaluates the dashboard set edges' bound names. */
    private val parameterNames = ParameterNamesConstraint(registry, planning.resolveBatchSize, bounds.maxBlockers)

    /** The closure of [root] in the planning transaction; null when the root does not resolve. */
    fun plan(
        root: ReleaseNodeIdentity,
        actor: UUID,
    ): ReleaseClosure? = planned(root, actor)?.closure

    /**
     * The closure of [root] and its datasource prerequisites (#873 §F.3 b), read in ONE planning transaction: what a plan
     * wire is built from (`ReleasePlan.session(closure, maxWireBytes, prerequisites)`). Null when the root does not resolve.
     */
    fun planned(
        root: ReleaseNodeIdentity,
        actor: UUID,
    ): PlannedClosure? = planningTransactions.execute { walk(root, actor, MetadataSnapshot.SINGLE_REPEATABLE_READ) }

    /** The closure of [root] in the caller's transaction; null when the root does not resolve. */
    fun walkInCurrentTransaction(
        root: ReleaseNodeIdentity,
        actor: UUID,
    ): ReleaseClosure? = walk(root, actor, MetadataSnapshot.READ_COMMITTED)?.closure

    /**
     * #523 (promotion-tree-walk R1; brief §B) — the RAW tree of one exact release, for the promotion planner: `planned`'s
     * walk (same walker, registry, planning transaction, speculative reads, purpose and member authority) with three
     * differences. (1) Its time: it runs under the EARLIER of its configured deadline ([deadline] `.open()`) and the
     * caller's [deadline] — the two expiries as they were opened ([Deadline.earlierOf], #523 r16 D67: the time left is
     * never measured into a new deadline, so the walk can never outlive the press) — and each statement is bounded by the
     * smaller of the configured statement limit and the time left under both. (2) Its result: the [GraphSnapshot]
     * itself — no closure is built, so nothing is refused inside it; a draft dependency is a node. (3) Its two endings by
     * time: when a bound is reached, the CALLER's deadline is asked — expired: [DeadlineExceeded] propagates (the
     * planner's `plan_limit_exceeded`); not expired: it was the walk's own bound, and the walk answers what [planned]
     * answers, [metadataUnavailable].
     *
     * #523 r11 (R11): that earlier deadline also bounds the walk's IN-MEMORY work — the references followed from the memo,
     * the requests queued and grouped, the snapshot's post-order and its fingerprint — read every
     * [co.datapipelines.dependencies.WorkMeter.INTERVAL] units ([WorkMeter.reading]), so work between and after the
     * metadata reads ends in progress with the same [DeadlineExceeded] and the same two endings. No other walk is metered.
     */
    fun snapshot(
        root: ReleaseNodeIdentity,
        actor: UUID,
        deadline: Deadline,
    ): GraphSnapshot =
        snapshot(
            workspaceId = root.workspaceId,
            family = ReleaseDependencyFamilies.keyOf(root.family),
            lookupKey = root.entityId,
            version = root.version,
            errorPrefix = root.family.codePrefix,
            actor = actor,
            deadline = deadline,
        )

    /**
     * Family-keyed overload of [snapshot] for any registered [FamilyKey] (including extensions without a legacy
     * [ReleaseFamily] enum value). Emits `<errorPrefix>.release.metadata_unavailable` when the walk's own bound fires.
     */
    @Suppress("LongParameterList") // workspace, family key, lookup key, version, error prefix, actor and deadline
    fun snapshot(
        workspaceId: UUID,
        family: co.datapipelines.dependencies.FamilyKey,
        lookupKey: String,
        version: Int,
        errorPrefix: String,
        actor: UUID,
        deadline: Deadline,
    ): GraphSnapshot =
        checkNotNull(
            planningTransactions.execute {
                val bounded =
                    this.deadline
                        .open()
                        .earlierOf(deadline)
                        .withStatementLimit(planning.statementTimeout)
                val context =
                    ResolveContext(
                        workspaceId,
                        MetadataSnapshot.SINGLE_REPEATABLE_READ,
                        Purpose.RELEASE_PLANNING,
                        Authority.Member(actor),
                        bounded,
                        speculativeReads,
                    )
                val request =
                    co.datapipelines.dependencies.ObjectRequest(
                        co.datapipelines.dependencies.ObjectAddress(
                            family,
                            co.datapipelines.dependencies.LookupScope(workspaceId),
                            lookupKey,
                        ),
                        co.datapipelines.dependencies.Selector
                            .ExactVersion(version),
                    )
                val work = WorkMeter.reading(bounded, family)
                val graph =
                    try {
                        walker.walk(listOf(request), context, work)
                    } catch (expired: DeadlineExceeded) {
                        throw timedOut(errorPrefix, deadline, expired)
                    }
                if (bounded.expired()) throw timedOut(errorPrefix, deadline, DeadlineExceeded(family))
                graph
            },
        )

    /** (3) above: the caller's deadline decides which of the two bounds ended the walk. */
    private fun timedOut(
        errorPrefix: String,
        caller: Deadline,
        expired: DeadlineExceeded,
    ): RuntimeException = if (caller.expired()) expired else metadataUnavailable(errorPrefix, expired)

    private fun walk(
        root: ReleaseNodeIdentity,
        actor: UUID,
        snapshot: MetadataSnapshot,
    ): PlannedClosure? {
        val context =
            ResolveContext(
                root.workspaceId,
                snapshot,
                Purpose.RELEASE_PLANNING,
                Authority.Member(actor),
                // #786 R3 (§25.4): one statement's ceiling rides the deadline; each provider read is bounded by
                // min(statement-timeout-seconds, the time left).
                deadline.open().withStatementLimit(planning.statementTimeout),
                speculativeReads,
            )
        val graph =
            try {
                walker.walk(listOf(ReleaseDependencyFamilies.request(root)), context)
            } catch (expired: DeadlineExceeded) {
                throw metadataUnavailable(root, expired)
            }
        // #786 R2: the walker checks the deadline BEFORE each provider read, so a read that runs past it — the final
        // needed batch, one answering Missing, or a traversal finished from the memo after it — would otherwise return a
        // closure read outside its budget. The cumulative deadline covers the whole walk: expired at its end, refused.
        if (context.deadline.expired()) throw metadataUnavailable(root, expiredAt(root))
        val closure = ReleaseClosureAdapter.closure(root, graph) ?: return null
        checkBoundNames(root, graph, context)
        return PlannedClosure(closure, ReleaseClosureAdapter.prerequisites(graph))
    }

    /**
     * #873 R3 (A34): a dashboard → parameter set edge whose bound names the exact set version lacks is the dashboard's
     * native binding refusal, located at that edge — at plan, and again on the guarded re-walk before any flip. Its read
     * (a walk without such an edge issues none) is held to the walk's own cumulative deadline.
     */
    private fun checkBoundNames(
        root: ReleaseNodeIdentity,
        graph: GraphSnapshot,
        context: ResolveContext,
    ) {
        val read =
            try {
                parameterNames.check(graph, context)
            } catch (expired: DeadlineExceeded) {
                throw metadataUnavailable(root, expired)
            }
        if (read && context.deadline.expired()) throw metadataUnavailable(root, expiredAt(root))
    }

    private fun expiredAt(root: ReleaseNodeIdentity) = DeadlineExceeded(ReleaseDependencyFamilies.keyOf(root.family))

    companion object {
        /**
         * The plan's deadline expired — before a provider batch, during one (#786 R2: checked again when the walk
         * ends), or a metadata statement was cancelled at its bound (#786 R3) (record §25.4 erratum 6):
         * `<root family>.release.metadata_unavailable` — 503 with `Retry-After`, nothing released, no partial plan. The
         * details name no fact of the closure; the blocking family's key is not a visible identity, so it travels only
         * in the log's cause.
         */
        fun metadataUnavailable(
            root: ReleaseNodeIdentity,
            cause: DeadlineExceeded,
        ): DatapipelinesException = metadataUnavailable(root.family, cause)

        /**
         * The same refusal for a planning read of [family] outside a walk (#523 R1 (1): the promotion planner's reads of
         * an object's RELEASED numbers and of a name), when a statement bound ended it and the caller's deadline did not.
         */
        fun metadataUnavailable(
            family: ReleaseFamily,
            cause: DeadlineExceeded,
        ): DatapipelinesException = metadataUnavailable(family.codePrefix, cause)

        /** Extension-friendly overload formatting `<errorPrefix>.release.metadata_unavailable`. */
        fun metadataUnavailable(
            errorPrefix: String,
            cause: DeadlineExceeded,
        ): DatapipelinesException =
            DatapipelinesException(
                code = "$errorPrefix.release.${ReleaseRefusal.METADATA_UNAVAILABLE.wire}",
                message = "The release plan couldn't be read in time. Nothing was released; try again in a moment.",
                details = emptyMap(),
                cause = cause,
            )

        /**
         * The planning transaction on [metadataTransactionManager]: REPEATABLE READ, read-only, REQUIRES_NEW. A template
         * of its own, never a bean — a `TransactionOperations` bean would switch off Boot's auto-configured template.
         */
        fun planningTransaction(metadataTransactionManager: PlatformTransactionManager): TransactionTemplate =
            TransactionTemplate(metadataTransactionManager).apply {
                isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
                isReadOnly = true
                propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
                setName(PLANNING_TRANSACTION_NAME)
            }

        /** The planning transaction's name, for a reader of the transaction log. */
        const val PLANNING_TRANSACTION_NAME = "release-planning-snapshot"

        /**
         * The speculative-read fence on [metadataTransactionManager]: a savepoint in whichever transaction the walk reads
         * in — the planning transaction, or the guarded caller's write transaction.
         */
        fun speculativeReads(metadataTransactionManager: PlatformTransactionManager): ReadIsolation =
            SavepointReadIsolation(metadataTransactionManager)
    }
}
