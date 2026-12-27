package co.datapipelines.application.transition

import co.datapipelines.application.MetadataLogins
import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionFixtureFactory
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.application.oauth.IssuerSigningKeyLifecycle
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.IssuanceGrant
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionProof
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier
import javax.sql.DataSource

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

    @Volatile var recheckThrows = false

    /** How old the observation is when it is returned, on the primary's clock. */
    @Volatile var observedAge: Duration = Duration.ZERO

    /** When the observed eligibility ends, on the primary's clock. */
    @Volatile var validUntil: Instant? = null

    /** Runs inside each call, before it answers; tests hold or observe the caller here. */
    @Volatile var onGather: () -> Unit = {}

    @Volatile var onRecheck: () -> Unit = {}
    val gathers = AtomicInteger()
    val rechecks = AtomicInteger()
    val lastEpochs = AtomicReference<Map<Digest32, Long>>(emptyMap())

    override fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence {
        gathers.incrementAndGet()
        onGather()
        check(!gatherThrows) { "domain hook failed" }
        return if (gatherUnavailable) {
            EligibilityEvidence.Unavailable("domain_unavailable")
        } else {
            val observedAt = TransitionFixture.databaseNow().minus(observedAge)
            EligibilityEvidence.Observed(observedAt, eligible, if (eligible) "eligible" else "relationship_expired", validUntil)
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
        onRecheck()
        check(!recheckThrows) { "domain hook failed" }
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

    /** Runs inside the final transaction before the scripted answer, as a real applier's writes would. */
    @Volatile var onApply: (TransitionView) -> Unit = {}

    override fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome {
        onApply(transition)
        return when (mode) {
            "throws" -> {
                error("graph store failed")
            }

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
    }

    private fun defaultReopen(view: TransitionView): Set<FenceTarget> =
        when (view.action) {
            TransitionAction.CONTEXT_SWITCH -> setOf(WriteFenceTargets.session(view.namespace, view.sid!!))
            else -> emptySet()
        }
}

/** Counts issuance authorizations; each one names its transition. */
internal class CountingIssuance : CredentialIssuance {
    val grants = CopyOnWriteArrayList<IssuanceGrant>()

    @Volatile var throws = false

    override fun authorize(transition: TransitionView): IssuanceGrant {
        check(!throws) { "issuer failed" }
        return IssuanceGrant(transition.transitionId, transition.pendingRevision, UUID.randomUUID()).also { grants += it }
    }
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

/** A DataSource that counts the connections taken from it: the request pool, observed. */
internal class CountingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    val leases = AtomicInteger()

    override fun getConnection(): Connection {
        leases.incrementAndGet()
        return super.getConnection()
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
    workerDataSource: DataSource? = null,
    /** Where the requests of this assembly take their connections. */
    connections: DataSource = SharedPostgres.dataSource(),
) : AutoCloseable {
    val limits: WriteRecoveryLimits = limits
    val lateAuditor: LateCompletionAuditor = lateAuditor
    val dataSource = CountingDataSource(connections)
    val jdbc = NamedParameterJdbcTemplate(dataSource)
    val txManager = DataSourceTransactionManager(dataSource)
    val digests = WriteAdmissionDigests(ByteArray(32) { (it + 41).toByte() })
    val runtimeFactory = WriteAdmissionRuntimeFactory(jdbc, digests, WriteAdmissionRepository(jdbc), WriterSettlementVerifier(), clock)
    val authority = ScriptedAuthority()
    val writer = ControlledWriter()
    val eligibility = ScriptedEligibility()
    val targetResolver = JdbcTargetScopeResolver(jdbc)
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

    /** Set after the assembly exists, as an application does; the recovery tick then applies its commands first. */
    var issuerKeys: IssuerSigningKeyLifecycle? = null
    val assembly =
        WriteRecoveryAssembly.create(
            WriteRecoverySpec(
                runtimeFactory = runtimeFactory,
                admissionStore = store,
                metadataTransactionManager = txManager,
                settlement = writer,
                eligibility = eligibility,
                targetResolver = targetResolver,
                applier = applier,
                issuance = issuance,
                holdListener = holdListener,
                lateAuditor = lateAuditor,
                limits = limits,
                clock = clock,
                workerDataSource = workerDataSource,
                issuerKeys = { issuerKeys },
            ),
        )
    val transitions = assembly.transitions
    val runtime = assembly.runtime

    init {
        ensureTargetScopesTable()
        seedDefaultTargetScopes()
    }

    fun seedAuthorityScope(
        closure: ClosureScope.Authority,
        vararg scopes: ResolvedTargetScope,
    ) {
        val key = JdbcTargetScopeResolver.authorityKey(closure)
        SharedPostgres.ownerJdbc.update("DELETE FROM public.test_target_scopes WHERE target_key = ?", key)
        scopes.forEach { scope -> insertTargetScope(key, scope) }
    }

    fun seedBindingScope(
        namespace: String,
        binding: ReductionBinding,
        scope: ResolvedTargetScope,
    ) {
        val key = JdbcTargetScopeResolver.bindingKey(namespace, binding)
        SharedPostgres.ownerJdbc.update("DELETE FROM public.test_target_scopes WHERE target_key = ?", key)
        insertTargetScope(key, scope)
    }

    private fun seedDefaultTargetScopes() {
        val tenant1 = ResolvedTargetScope.Tenant(NAMESPACE, "tenant-1")
        seedAuthorityScope(ClosureScope.Authority(NAMESPACE, AuthorityKind.GRANT, "grant-1"), tenant1)
        seedAuthorityScope(ClosureScope.Authority(NAMESPACE, AuthorityKind.GRANT, "grant-9"), tenant1)
        seedAuthorityScope(ClosureScope.Authority.binding(NAMESPACE, "grant-1", OPERATION, RESOURCE), tenant1)
        seedAuthorityScope(ClosureScope.Authority.binding(NAMESPACE, "grant-1", "op|x", "r"), tenant1)
        seedAuthorityScope(ClosureScope.Authority(NAMESPACE, AuthorityKind.PRINCIPAL, "user-1"), tenant1)
        seedAuthorityScope(ClosureScope.Authority(NAMESPACE, AuthorityKind.PRINCIPAL, "person-p"), tenant1)
        seedAuthorityScope(ClosureScope.Authority(NAMESPACE, AuthorityKind.CLIENT, CLIENT), ResolvedTargetScope.BusinessWide(NAMESPACE))
        seedAuthorityScope(ClosureScope.Authority("system", AuthorityKind.CLIENT, "c-1"), ResolvedTargetScope.Workspace("ws-1"))
        seedAuthorityScope(
            ClosureScope.Authority(TransitionAuthorityRules.SHARED_NAMESPACE, AuthorityKind.UPSTREAM, "idp-1"),
            ResolvedTargetScope.SharedUpstream("idp-1"),
        )
        seedBindingScope(NAMESPACE, binding("grant-1"), tenant1)
        seedBindingScope(NAMESPACE, binding("grant-1", revision = 1), tenant1)
        seedBindingScope(NAMESPACE, binding("grant-1", revision = 3), tenant1)
        seedBindingScope(NAMESPACE, binding("grant-1", operationId = "op-gone"), tenant1)
        seedBindingScope(NAMESPACE, binding("grant-2"), tenant1)
    }

    private fun insertTargetScope(
        key: String,
        scope: ResolvedTargetScope,
    ) {
        val (kind, ns, value) = JdbcTargetScopeResolver.encode(scope)
        SharedPostgres.ownerJdbc.update(
            "INSERT INTO public.test_target_scopes (target_key, scope_kind, namespace, scope_value) VALUES (?, ?, ?, ?) " +
                "ON CONFLICT DO NOTHING",
            key,
            kind,
            ns,
            value,
        )
    }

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
    ): WriteAdmissionOutcome {
        val fences = fencesFor(sid, subjectId, grantId) + extraFences
        store.provisionFences(fences.map(digests::fenceKey))
        return store.admit(command(retryKey, sid, subjectId, grantId, datasourceId, contextRevision, deadline, fences)).also {
            if (it is WriteAdmissionOutcome.Admitted) decisions[retryKey] = it.record.decisionId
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
        authority = authorityOf(sid, subjectId, grantId, datasourceId, contextRevision),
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
    ): Set<FenceTarget> = WriteFenceTargets.forAdmission(NAMESPACE, authorityOf(sid, subjectId, grantId))

    /** Admits a write of exactly [authority], linking the fences production derives for it and for [delegatorIds]. */
    fun admitAs(
        retryKey: String,
        authority: WriteAuthorityContext,
        delegatorIds: Set<String> = emptySet(),
    ): WriteAdmissionOutcome {
        val fences = WriteFenceTargets.forAdmission(NAMESPACE, authority, delegatorIds = delegatorIds)
        store.provisionFences(fences.map(digests::fenceKey))
        return store.admit(command(retryKey, fences = fences).copy(authority = authority))
    }

    fun authorityOf(
        sid: UUID = SID,
        subjectId: String = "user-1",
        grantId: String = "grant-1",
        datasourceId: String = DATASOURCE,
        contextRevision: Long = 1,
    ) = WriteAuthorityContext(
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
        operationId = OPERATION,
        version = 1,
        resourceId = RESOURCE,
        resourceVersion = 1,
        policyId = "policy-1",
        policyVersion = 1,
        roleId = grantId,
        action = "settings.write",
        grantRevision = 1,
        sid = sid,
        sessionRevision = 1,
        contextRevision = contextRevision,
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

    /** A System administrator, instance-scoped unless [workspaceId] narrows it. */
    fun systemAdmin(workspaceId: String? = null) =
        admin().copy(
            audience = TransitionAudience.SYSTEM,
            namespace = "system",
            scope = if (workspaceId == null) WriteScopeKind.SYSTEM else WriteScopeKind.WORKSPACE,
            workspaceId = workspaceId,
            activeTargetRef = "system",
        )

    fun invalidation(
        retryId: String,
        closure: ClosureScope.Authority,
    ) = TransitionCommand(
        TransitionAction.AUTHORITY_INVALIDATION,
        retryId,
        closure,
        1,
        "authority:${closure.ids.first()}",
        TransitionPins(closure.ids.first(), 1, targetId = closure.ids.first()),
    )

    fun reduction(
        retryId: String,
        vararg bindings: ReductionBinding,
    ) = TransitionCommand(
        TransitionAction.ACCESS_REDUCTION,
        retryId,
        ClosureScope.Reduction(bindings.toSet()),
        1,
        "graph:8",
        TransitionPins(
            "graph:7",
            1,
            targetRevision = 8,
            grantPins = listOf("grant-1"),
            operationPins = listOf(OPERATION),
            approvalId = "ap-1",
        ),
    )

    /** An acting start from the operator session [sid], whose approval ends at [expiresAt] on the primary's clock. */
    fun actingStart(
        retryId: String,
        sid: UUID,
        expiresAt: Instant = databaseNow().plusSeconds(ACTING_SECONDS),
    ) = TransitionCommand(
        TransitionAction.ACTING_START,
        retryId,
        ClosureScope.Session(sid),
        1,
        "principal:user-9",
        TransitionPins(
            "operator-1",
            1,
            targetId = "user-9",
            targetRevision = 1,
            grantPins = listOf("impersonate"),
            delegationId = "d-1",
            expiresAt = expiresAt,
        ),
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

        const val OPERATION = "settings.update"
        const val RESOURCE = "settings:general"
        private const val ACTING_SECONDS = 600L

        /** The binding every write of [grantId] admitted by this fixture links. */
        fun binding(
            grantId: String = "grant-1",
            operationId: String = OPERATION,
            revision: Long = 2,
        ) = ReductionBinding(grantId, operationId, RESOURCE, revision)

        fun sessionFence(sid: UUID = SID) = WriteFenceTargets.session(NAMESPACE, sid)

        /** The primary's own clock, read outside the request pool. */
        fun databaseNow(): Instant =
            requireNotNull(SharedPostgres.ownerJdbc.queryForObject("SELECT clock_timestamp()", OffsetDateTime::class.java)).toInstant()

        /** Waits on the primary's clock, never on a sleep the database did not observe. */
        fun awaitDatabasePast(instant: Instant) {
            while (!databaseNow().isAfter(instant)) Thread.onSpinWait()
        }

        fun ensureTargetScopesTable() {
            SharedPostgres.ownerJdbc.execute(
                """
                CREATE TABLE IF NOT EXISTS public.test_target_scopes (
                    target_key  TEXT NOT NULL,
                    scope_kind  TEXT NOT NULL,
                    namespace   TEXT NOT NULL,
                    scope_value TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY (target_key, scope_kind, namespace, scope_value)
                )
                """.trimIndent(),
            )
            SharedPostgres.ownerJdbc.execute(
                """GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.test_target_scopes TO "${MetadataLogins.RUNTIME}"""",
            )
        }

        fun truncateAll() {
            ensureTargetScopesTable()
            SharedPostgres.ownerJdbc.execute(
                "TRUNCATE TABLE test_target_scopes, oauth_revocation_targets, oauth_write_provenance, " +
                    "write_hold_permits, write_restore_holds, write_recovery_work, " +
                    "write_transition_decisions, write_transition_fences, write_transitions, " +
                    "write_admission_fences, write_admissions, write_fences",
            )
        }
    }
}

/** Metadata-table-driven [TransitionTargetResolver] querying persisted `test_target_scopes` rows on the active connection. */
internal class JdbcTargetScopeResolver(
    private val jdbc: NamedParameterJdbcTemplate,
) : TransitionTargetResolver {
    @Volatile var unavailable: Boolean = false

    @Volatile var throwsOnResolve: Boolean = false

    @Volatile var onResolve: (underFenceLocks: Boolean) -> Unit = {}

    override fun resolveAuthority(
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): AuthorityScopeResolution {
        onResolve(underFenceLocks)
        check(!throwsOnResolve) { "target scope store failed" }
        if (unavailable) return AuthorityScopeResolution.Unavailable("target_store_unavailable")
        val scopes = queryScopes(authorityKey(authority), underFenceLocks)
        return if (scopes.isEmpty()) {
            AuthorityScopeResolution.Unverified("target_not_found")
        } else {
            AuthorityScopeResolution.Resolved(scopes)
        }
    }

    override fun resolveReduction(
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): ReductionScopeResolution {
        onResolve(underFenceLocks)
        check(!throwsOnResolve) { "target scope store failed" }
        if (unavailable) return ReductionScopeResolution.Unavailable("target_store_unavailable")
        val resolved = LinkedHashMap<ReductionBinding, ResolvedTargetScope>()
        for (binding in reduction.bindings) {
            val scopes = queryScopes(bindingKey(context.namespace, binding), underFenceLocks)
            if (scopes.size != 1) return ReductionScopeResolution.Unverified("binding_scope_unverified")
            resolved[binding] = scopes.single()
        }
        return ReductionScopeResolution.Resolved(resolved)
    }

    private fun queryScopes(
        targetKey: String,
        underFenceLocks: Boolean,
    ): Set<ResolvedTargetScope> {
        val lock = if (underFenceLocks) " FOR SHARE" else ""
        return jdbc
            .query(
                "SELECT scope_kind, namespace, scope_value FROM public.test_target_scopes WHERE target_key = :key$lock",
                mapOf("key" to targetKey),
            ) { rs, _ -> decode(rs.getString("scope_kind"), rs.getString("namespace"), rs.getString("scope_value")) }
            .toSet()
    }

    companion object {
        fun authorityKey(closure: ClosureScope.Authority): String =
            "authority:${closure.namespace}|${closure.kind.wire}|${closure.closed().id}"

        fun bindingKey(
            namespace: String,
            binding: ReductionBinding,
        ): String = "binding:$namespace|${binding.grantId}|${binding.operationId}|${binding.resourceId}"

        fun encode(scope: ResolvedTargetScope): Triple<String, String, String> =
            when (scope) {
                ResolvedTargetScope.SystemInstance -> Triple("system_instance", "system", "")
                is ResolvedTargetScope.SharedUpstream -> Triple("shared_upstream", "shared", scope.providerId)
                is ResolvedTargetScope.SharedEntryApproval -> Triple("shared_entry_approval", "shared", scope.approvalId)
                is ResolvedTargetScope.Workspace -> Triple("workspace", "system", scope.workspaceId)
                is ResolvedTargetScope.BusinessWide -> Triple("business_wide", scope.namespace, "")
                is ResolvedTargetScope.Tenant -> Triple("tenant", scope.namespace, scope.tenantId)
            }

        private fun decode(
            kind: String,
            namespace: String,
            value: String,
        ): ResolvedTargetScope =
            when (kind) {
                "system_instance" -> ResolvedTargetScope.SystemInstance
                "shared_upstream" -> ResolvedTargetScope.SharedUpstream(value)
                "shared_entry_approval" -> ResolvedTargetScope.SharedEntryApproval(value)
                "workspace" -> ResolvedTargetScope.Workspace(value)
                "business_wide" -> ResolvedTargetScope.BusinessWide(namespace)
                "tenant" -> ResolvedTargetScope.Tenant(namespace, value)
                else -> error("Unsupported test target scope kind: $kind")
            }
    }
}
