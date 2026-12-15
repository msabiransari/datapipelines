package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionFixtureFactory
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.IssuanceGrant
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/** How a [ControlledWriter] answers for one datasource. */
internal enum class WriterMode { NORMAL, UNAVAILABLE, QUARANTINE, HANG }

/**
 * A controlled writer adapter: the receipts a writer database would hold, keyed by decision id, with the same
 * uniqueness rule (the first terminal outcome wins) and per-datasource impairment. Counts calls and concurrency.
 */
internal class ControlledWriter : WriterSettlement {
    val receipts = ConcurrentHashMap<UUID, WriterSettlementOutcome>()
    val modes = ConcurrentHashMap<String, WriterMode>()
    val lookups = AtomicInteger()
    val settles = AtomicInteger()
    val inFlight = AtomicInteger()
    val maxInFlight = AtomicInteger()
    val perSourceMax = ConcurrentHashMap<String, AtomicInteger>()
    private val perSourceInFlight = ConcurrentHashMap<String, AtomicInteger>()
    val release = AtomicReference(CountDownLatch(1))

    /** When set, the first calls wait (bounded) until that many are in flight at once: concurrency observed, not assumed. */
    val rendezvous = AtomicReference<CountDownLatch?>(null)

    fun commit(decisionId: UUID): UUID = UUID.randomUUID().also { receipts[decisionId] = WriterSettlementOutcome.Committed(it) }

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome =
        measured(datasourceId) {
            lookups.incrementAndGet()
            when (modes[datasourceId] ?: WriterMode.NORMAL) {
                WriterMode.UNAVAILABLE -> WriterLookupOutcome.WriterUnavailable("writer_unavailable")
                WriterMode.QUARANTINE -> WriterLookupOutcome.Quarantined("writer_identity_changed")
                WriterMode.HANG -> hang().let { WriterLookupOutcome.WriterUnavailable("deadline_exceeded") }
                WriterMode.NORMAL -> receipts[decisionId]?.let(WriterLookupOutcome::Found) ?: WriterLookupOutcome.NotFound
            }
        }

    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome =
        measured(datasourceId) {
            settles.incrementAndGet()
            when (modes[datasourceId] ?: WriterMode.NORMAL) {
                WriterMode.UNAVAILABLE -> {
                    WriterSettlementOutcome.WriterUnavailable("writer_unavailable")
                }

                WriterMode.QUARANTINE -> {
                    WriterSettlementOutcome.Quarantined("writer_identity_changed")
                }

                WriterMode.HANG -> {
                    hang().let { WriterSettlementOutcome.WriterUnavailable("deadline_exceeded") }
                }

                WriterMode.NORMAL -> {
                    receipts.putIfAbsent(decisionId, WriterSettlementOutcome.Cancelled)
                        ?: WriterSettlementOutcome.Cancelled
                }
            }
        }

    /** A writer that never answers and ignores its deadline: only an interrupt or the latch ends it. */
    private fun hang() {
        try {
            release.get().await(HANG_LIMIT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun <T> measured(
        datasourceId: String,
        block: () -> T,
    ): T {
        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
        val source = perSourceInFlight.computeIfAbsent(datasourceId) { AtomicInteger() }
        perSourceMax.computeIfAbsent(datasourceId) { AtomicInteger() }.accumulateAndGet(source.incrementAndGet(), ::maxOf)
        rendezvous.get()?.let { gate ->
            gate.countDown()
            gate.await(RENDEZVOUS_SECONDS, TimeUnit.SECONDS)
        }
        try {
            return block()
        } finally {
            source.decrementAndGet()
            inFlight.decrementAndGet()
        }
    }

    companion object {
        const val HANG_LIMIT_SECONDS = 60L
        const val RENDEZVOUS_SECONDS = 3L
    }
}

/** Controlled domain eligibility: a switch whose evidence or final check can be made unavailable or changed. */
internal class ScriptedEligibility : TransitionEligibility {
    @Volatile var eligible = true

    @Volatile var gatherUnavailable = false

    @Volatile var recheckUnavailable = false

    @Volatile var recheckChanged = false

    @Volatile var gatherThrows = false
    val gathers = AtomicInteger()
    val rechecks = AtomicInteger()
    val lastEpochs = AtomicReference<Map<Digest32, Long>>(emptyMap())

    override fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence {
        gathers.incrementAndGet()
        check(!gatherThrows) { "domain hook failed" }
        return if (gatherUnavailable) {
            EligibilityEvidence.Unavailable("domain_unavailable")
        } else {
            EligibilityEvidence.Observed(Instant.now(), eligible, if (eligible) "eligible" else "relationship_expired")
        }
    }

    override fun recheck(
        transition: TransitionView,
        evidence: EligibilityEvidence,
        lockedEpochs: Map<Digest32, Long>,
        now: Instant,
    ): EligibilityVerdict {
        rechecks.incrementAndGet()
        lastEpochs.set(lockedEpochs)
        return when {
            recheckUnavailable -> EligibilityVerdict.Unavailable("domain_unavailable")
            recheckChanged || !eligible -> EligibilityVerdict.Changed("eligibility_changed")
            else -> EligibilityVerdict.Eligible
        }
    }
}

/** Controlled target applier: reopens the continuing fences an action may reopen, or a scripted set. */
internal class ScriptedApplier : TransitionTargetApplier {
    @Volatile var mode: String = "applied"
    val reopenByAction = ConcurrentHashMap<TransitionAction, Set<FenceTarget>>()
    val provision = AtomicReference<Set<FenceTarget>>(emptySet())
    val applied = CopyOnWriteArrayList<UUID>()

    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome =
        when (mode) {
            "changed" -> {
                TargetApplyOutcome.Changed("approval_changed")
            }

            "unavailable" -> {
                TargetApplyOutcome.Unavailable("graph_unavailable")
            }

            else -> {
                applied += transition.transitionId
                TargetApplyOutcome.Applied(reopenByAction[transition.action] ?: defaultReopen(transition), provision.get())
            }
        }

    private fun defaultReopen(view: TransitionView): Set<FenceTarget> =
        when (view.action) {
            TransitionAction.CONTEXT_SWITCH -> setOf(FenceTarget(view.namespace, FenceDimension.SESSION, listOf(view.sid.toString())))
            else -> emptySet()
        }
}

/** Counts issuance authorizations; each one names its transition. */
internal class CountingIssuance : CredentialIssuance {
    val grants = CopyOnWriteArrayList<IssuanceGrant>()

    override fun authorize(transition: TransitionView): IssuanceGrant =
        IssuanceGrant(transition.transitionId, transition.pendingRevision, UUID.randomUUID()).also { grants += it }
}

/**
 * The live authority of the admission fixture: a write is current while its grant is not revoked and its context
 * revision is the session's current one, so a credential of the old revision is refused after a switch.
 */
internal class ScriptedAuthority : LiveWriteAuthority {
    val revokedGrants: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val sessionRevisions = ConcurrentHashMap<UUID, Long>()

    @Volatile var unavailable = false

    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict =
        evaluate(command.authority).let {
            if (it is LiveAuthorityVerdict.Current) LiveAuthorityVerdict.Current(command.fenceTargets) else it
        }

    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict = evaluate(authority)

    private fun evaluate(authority: WriteAuthorityContext): LiveAuthorityVerdict {
        val sid = authority.sid
        return when {
            unavailable -> LiveAuthorityVerdict.Unavailable("authority_unavailable")
            authority.roleId in revokedGrants -> LiveAuthorityVerdict.Denied("grant_revoked")
            sid != null && (sessionRevisions[sid] ?: 1L) != authority.contextRevision -> LiveAuthorityVerdict.Stale("context_revision")
            else -> LiveAuthorityVerdict.Current(emptySet())
        }
    }
}

/**
 * The application-module transition fixture over the shared PostgreSQL metadata database (V73 applied by the shipped
 * migrations), with controlled writer, eligibility, target and issuance adapters.
 */
internal class TransitionFixture(
    limits: WriteRecoveryLimits = WriteRecoveryLimits(),
    holdListener: RestoreHoldListener? = null,
    lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    val limits: WriteRecoveryLimits = limits
    val lateAuditor: LateCompletionAuditor = lateAuditor
    val dataSource = SharedPostgres.dataSource()
    val jdbc = NamedParameterJdbcTemplate(dataSource)
    val txManager = DataSourceTransactionManager(dataSource)
    val digests = WriteAdmissionDigests(ByteArray(32) { (it + 41).toByte() })
    val runtimeFactory = WriteAdmissionRuntimeFactory(jdbc, digests, WriteAdmissionRepository(jdbc), WriterSettlementVerifier(), clock)
    val authority = ScriptedAuthority()
    val writer = ControlledWriter()
    val eligibility = ScriptedEligibility()
    val applier = ScriptedApplier()
    val issuance = CountingIssuance()
    val hook: WriteAdmissionHook = WriteRecoveryAssembly.enqueueHook(runtimeFactory)
    val context: AnnotationConfigApplicationContext =
        AnnotationConfigApplicationContext().apply {
            register(TxConfig::class.java)
            registerBean("metadataTransactionManager", PlatformTransactionManager::class.java, Supplier { txManager })
            registerBean(
                WriteAdmissionStore::class.java,
                Supplier { WriteAdmissionFixtureFactory.createStore(runtimeFactory, authority, hook) },
            )
            refresh()
        }
    val store: WriteAdmissionStore = context.getBean(WriteAdmissionStore::class.java)
    val assembly =
        WriteRecoveryAssembly.create(
            WriteRecoverySpec(
                runtimeFactory = runtimeFactory,
                admissionStore = store,
                metadataTransactionManager = txManager,
                settlement = writer,
                eligibility = eligibility,
                applier = applier,
                issuance = issuance,
                holdListener = holdListener,
                lateAuditor = lateAuditor,
                limits = limits,
                clock = clock,
            ),
        )
    val transitions = assembly.transitions
    val runtime = assembly.runtime

    override fun close() {
        assembly.close()
        context.close()
    }

    fun admit(
        retryKey: String,
        sid: UUID = SID,
        subjectId: String = "user-1",
        grantId: String = "grant-1",
        datasourceId: String = DATASOURCE,
        contextRevision: Long = 1,
        deadline: Instant = Instant.now().plusSeconds(30),
        extraFences: Set<FenceTarget> = emptySet(),
    ): co.datapipelines.authorization.WriteAdmissionOutcome {
        val fences = fencesFor(sid, subjectId, grantId) + extraFences
        store.provisionFences(fences.map(digests::fenceKey))
        return store.admit(command(retryKey, sid, subjectId, grantId, datasourceId, contextRevision, deadline, fences)).also {
            if (it is co.datapipelines.authorization.WriteAdmissionOutcome.Admitted) decisions[retryKey] = it.record.decisionId
        }
    }

    private val decisions = ConcurrentHashMap<String, UUID>()

    /** The decision admitted under [retryKey] by this fixture. */
    fun lastDecision(retryKey: String): UUID = decisions.getValue(retryKey)

    /** Makes every work row due now, as a closure or an elapsed backoff would. */
    fun expediteAll() {
        SharedPostgres.ownerJdbc.update("UPDATE write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
    }

    fun command(
        retryKey: String,
        sid: UUID = SID,
        subjectId: String = "user-1",
        grantId: String = "grant-1",
        datasourceId: String = DATASOURCE,
        contextRevision: Long = 1,
        deadline: Instant = Instant.now().plusSeconds(30),
        fences: Set<FenceTarget> = fencesFor(sid, subjectId, grantId),
    ) = WriteAdmissionCommand(
        authority =
            WriteAuthorityContext(
                callerKind = WriteCallerKind.HUMAN,
                callerId = subjectId,
                clientId = CLIENT,
                subjectId = subjectId,
                subjectKind = WriteSubjectKind.HUMAN,
                acting = false,
                actorId = null,
                channel = WriteChannel.REST,
                audience = "dp:business:1",
                scope = WriteScopeKind.TENANT,
                tenantId = "tenant-1",
                workspaceId = null,
                resourceWorkspaceId = "00000000-0000-4000-8000-000000001286",
                datasourceId = datasourceId,
                operationId = "settings.update",
                version = 1,
                resourceId = "settings:general",
                resourceVersion = 1,
                policyId = "policy-1",
                policyVersion = 1,
                roleId = grantId,
                action = "settings.write",
                grantRevision = 1,
                sid = sid,
                sessionRevision = 1,
                contextRevision = contextRevision,
            ),
        retryKey = retryKey,
        method = "PUT",
        concreteTarget = "/settings/general",
        payload = CanonicalValue.Obj(mapOf("theme" to CanonicalValue.Text(retryKey))),
        deadline = deadline,
        fenceTargets = fences,
    )

    fun fencesFor(
        sid: UUID,
        subjectId: String,
        grantId: String,
    ): Set<FenceTarget> =
        setOf(
            FenceTarget(NAMESPACE, FenceDimension.CLIENT, listOf(CLIENT)),
            FenceTarget(NAMESPACE, FenceDimension.PRINCIPAL, listOf(subjectId)),
            FenceTarget(NAMESPACE, FenceDimension.SESSION, listOf(sid.toString())),
            FenceTarget(NAMESPACE, FenceDimension.GRANT, listOf(grantId)),
        )

    fun switchCommand(
        retryId: String = "switch-1",
        sid: UUID = SID,
        expected: Long = 1,
        target: String = "tenant-2",
    ) = TransitionCommand(
        action = TransitionAction.CONTEXT_SWITCH,
        retryId = retryId,
        closure = ClosureScope.Session(sid),
        expectedRevision = expected,
        targetRef = target,
        pins =
            TransitionPins(
                sourceId = "tenant-1",
                sourceRevision = expected,
                targetId = target,
                targetRevision = 1,
                grantPins = listOf("grant-1"),
            ),
    )

    fun sessionCommand(
        action: TransitionAction,
        retryId: String,
        sid: UUID = SID,
        expected: Long = 1,
    ) = TransitionCommand(action, retryId, ClosureScope.Session(sid), expected, "session:$sid", TransitionPins("tenant-1", expected))

    fun browser(
        sid: UUID = SID,
        subjectId: String = "user-1",
        actorId: String? = null,
        revision: Long = 1,
        active: String = "tenant-1",
        client: String = CLIENT,
        proof: Digest32 = ORIGINAL_PROOF,
    ) = VerifiedTransitionContext(
        TransitionAudience.BUSINESS,
        WriteCallerKind.HUMAN,
        actorId ?: subjectId,
        client,
        subjectId,
        actorId,
        sid,
        NAMESPACE,
        WriteScopeKind.TENANT,
        "tenant-1",
        null,
        active,
        revision,
        proof,
    )

    fun admin(callerKind: WriteCallerKind = WriteCallerKind.HUMAN) =
        VerifiedTransitionContext(
            TransitionAudience.BUSINESS,
            callerKind,
            "admin-1",
            CLIENT,
            "admin-1",
            null,
            ADMIN_SID,
            NAMESPACE,
            WriteScopeKind.BUSINESS,
            null,
            null,
            "business",
            1,
            ORIGINAL_PROOF,
        )

    fun presenter(
        context: VerifiedTransitionContext,
        proof: Digest32 = context.verifiedProofDigest,
    ) = ProofPresenter(context.clientId, context.callerId, context.subjectId, context.actorId, context.sid, proof)

    fun proof(
        issued: co.datapipelines.authorization.IssuedTransitionProof,
        context: VerifiedTransitionContext,
    ) = TransitionProof(issued.kind, issued.secret(), presenter(context))

    fun browserProof(
        secret: String,
        context: VerifiedTransitionContext,
    ) = TransitionProof(TransitionProofKind.BROWSER, secret, presenter(context))

    fun count(
        table: String,
        where: String = "TRUE",
    ): Long = requireNotNull(SharedPostgres.ownerJdbc.queryForObject("SELECT COUNT(*) FROM $table WHERE $where", Long::class.java))

    fun fence(target: FenceTarget): Map<String, Any?> =
        SharedPostgres.ownerJdbc.queryForMap(
            "SELECT epoch, closed, transition_id FROM write_fences WHERE fence_key = ?",
            digests.fenceKey(target).bytes(),
        )

    @EnableTransactionManagement
    open class TxConfig

    companion object {
        const val NAMESPACE = "business:1"
        const val CLIENT = "app-client-1"
        const val DATASOURCE = "ds-writer-1286"
        val SID: UUID = UUID.fromString("40000000-0000-4000-8000-000000001286")
        val ADMIN_SID: UUID = UUID.fromString("40000000-0000-4000-8000-000000009999")
        val ORIGINAL_PROOF: Digest32 = Digest32.of(ByteArray(32) { 0x5a })

        fun sessionFence(sid: UUID = SID) = FenceTarget(NAMESPACE, FenceDimension.SESSION, listOf(sid.toString()))

        fun truncateAll() {
            SharedPostgres.ownerJdbc.execute(
                "TRUNCATE TABLE write_recovery_work, write_transition_decisions, write_transition_fences, write_transitions, " +
                    "write_admission_fences, write_admissions, write_fences",
            )
        }
    }
}
