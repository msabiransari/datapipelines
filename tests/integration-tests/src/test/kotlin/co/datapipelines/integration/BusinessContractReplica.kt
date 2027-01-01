package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.application.authority.AssembledAuthority
import co.datapipelines.application.authority.AuthorityTransitionAdapters
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.authority.AuthorityTransitionSpec
import co.datapipelines.application.authority.BusinessRegistryRepositories
import co.datapipelines.application.business.BusinessAssignmentEvidenceProvider
import co.datapipelines.application.business.BusinessAssignmentScopeObserver
import co.datapipelines.application.business.BusinessIdentityEnrollmentService
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.business.BusinessMetadataSpec
import co.datapipelines.application.business.BusinessOperatorFacade
import co.datapipelines.application.business.BusinessRepositories
import co.datapipelines.application.business.BusinessWriteAssignments
import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.application.transition.WriteRecoverySpec
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.business.AttemptVerificationResult
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessDomainReceiptVerifier
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityAttemptVerifier
import co.datapipelines.auth.business.BusinessIdentityLinkAttemptRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.auth.business.DomainReceiptVerificationResult
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessControlledAuthorityAnswer
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.DomainOccupancyEvidence
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.springframework.aop.framework.ProxyFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * The controlled authority later lanes own: a kind nobody was given answers unavailable, as in production; once given it
 * is held by exactly those principals.
 */
internal class ContractControlledAuthority : BusinessControlledAuthority {
    private val holders = ConcurrentHashMap<BusinessControlledAuthorityKind, Set<UUID>>()

    fun give(
        kind: BusinessControlledAuthorityKind,
        principal: UUID,
    ) {
        holders.merge(kind, setOf(principal)) { held, more -> held + more }
    }

    override fun check(
        kind: BusinessControlledAuthorityKind,
        principalId: UUID,
        scope: BusinessScope,
    ): BusinessControlledAuthorityAnswer {
        val held = holders[kind] ?: return BusinessControlledAuthority.FAIL_CLOSED.check(kind, principalId, scope)
        return if (principalId in held) BusinessControlledAuthorityAnswer.Held else BusinessControlledAuthorityAnswer.NotHeld
    }
}

/** A writer that never saw the decisions it is asked about: the sweep settles each of them as cancelled, for good. */
internal object UntouchedWriter : WriterSettlement {
    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome = WriterSettlementOutcome.Cancelled

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome = WriterLookupOutcome.NotFound
}

internal fun interface ContractBusinessWriter {
    fun create(
        factory: WriteAdmissionRuntimeFactory,
        store: WriteAdmissionStore,
        authority: LiveWriteAuthority,
    ): SettledWriteTestFixture
}

/** Inputs supplied by the independent verifier and the physical writer in restore fixtures. */
internal data class ContractBusinessRecovery(
    val scopeObserver: BusinessAssignmentScopeObserver? = null,
    val evidenceProvider: BusinessAssignmentEvidenceProvider? = null,
    val writer: ContractBusinessWriter? = null,
    val limits: WriteRecoveryLimits = WriteRecoveryLimits(),
)

/**
 * One replica: its own pool under the runtime login, its own façade, and the real admission store and transition service
 * behind Spring's transaction proxy, all on one transaction manager (#1292).
 */
internal class BusinessContractReplica(
    db: SharedE2e.SharedPostgresRef,
    private val digests: WriteAdmissionDigests,
    poolSize: Int,
    val controlled: ContractControlledAuthority,
    private val restore: ContractBusinessRecovery = ContractBusinessRecovery(),
) : AutoCloseable {
    private val pool =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = db.jdbcUrl
                username = MetadataLogins.RUNTIME
                password = db.password
                maximumPoolSize = poolSize
                minimumIdle = 0
                connectionTimeout = CONNECTION_TIMEOUT_MS
            },
        )
    val statements = StatementCountingDataSource(pool)

    /** Drop only this scratch pool's idle connections so its live runtime reconnects after the checkpoint restore. */
    fun reconnectAfterRestore() {
        pool.hikariPoolMXBean.softEvictConnections()
    }

    internal val dataSource: DataSource = statements
    internal val transactionManager = DataSourceTransactionManager(dataSource)
    internal val jdbc = JdbcTemplate(dataSource)
    private val customRoles = BusinessCustomRoleRepository(jdbc)
    val repositories =
        BusinessRepositories(
            installation = BusinessInstallationRepository(jdbc),
            identity = BusinessIdentityRepository(jdbc),
            customRoles = customRoles,
            definitions = BusinessDefinitionRepository(jdbc, customRoles),
            grants = BusinessGrantRepository(jdbc),
        )

    /** The assignment each write relies on, by its operation id. */
    val selectedAssignments = ConcurrentHashMap<String, BusinessWriteAssignments>()

    /** Additional registry fence targets a write relies on (#1293, supplied by #1239 in production). */
    val extraWriteFences = ConcurrentHashMap<String, Set<FenceTarget>>()
    var afterBegin: () -> Unit = {}

    /** Replaces the scopes a verified authority target resolves to (#1338): a resolver that names something else. */
    @Volatile
    var resolvedScopes: (ClosureScope.Authority, Set<ResolvedTargetScope>) -> Set<ResolvedTargetScope> = { _, scopes -> scopes }
    lateinit var admissionStore: WriteAdmissionStore
        private set
    lateinit var recovery: WriteRecoveryAssembly
        private set
    var originalWriter: SettledWriteTestFixture? = null
        private set

    /** The composed resolver the transition service asks (#1338). */
    lateinit var targetResolver: TransitionTargetResolver
        private set
    private val named = NamedParameterJdbcTemplate(dataSource)
    private val mapper = jacksonObjectMapper()
    val authProviders = AuthProviderRepository(jdbc, mapper)
    val sharedDirectoryRepository = SharedLoginDirectoryRepository(jdbc, mapper)
    val sharedDirectory = SharedLoginDirectoryCoordinator(sharedDirectoryRepository, transactionManager)
    val attemptVerifier = ContractBusinessIdentityAttemptVerifier()
    val domainReceiptVerifier = ContractBusinessDomainReceiptVerifier()
    val enrollment: BusinessIdentityEnrollmentService get() = runtime.enrollment
    val userRepository = UserRepository(named)
    val mfaRepository = MfaRepository(named)
    val auditLogger = AuditLogger(named, mapper)

    fun systemUserService(props: AuthProperties = AuthProperties()): UserService =
        UserService(
            userRepository = userRepository,
            authCache = AuthCache(props),
            authProperties = props,
            auditLogger = auditLogger,
            sharedLoginDirectory = sharedDirectory,
            mfaRepository = mfaRepository,
        )

    /** The one transition façade in its active form, as a lane registering the runtime would supply it (#1293 R2-D3). */
    val authority: AuthorityTransitionRuntime =
        AuthorityTransitionRuntime.active(
            AuthorityTransitionSpec(
                systemRepository = authProviders,
                business = BusinessRegistryRepositories(repositories.installation, repositories.identity),
                metadataJdbc = named,
                digests = digests,
                assemble = ::transitionsOver,
            ),
        )

    /** Production's form of the façade: no transition service, fences read and never opened. */
    val inactiveAuthority: AuthorityTransitionRuntime = AuthorityTransitionRuntime.inactive(WriteAdmissionRepository(named), digests)

    val runtime: BusinessMetadataRuntime =
        BusinessMetadataRuntime.create(
            BusinessMetadataSpec(
                repositories = repositories,
                metadataTransactionManager = transactionManager,
                fences = authority.fences,
                domainOccupancy = BusinessDomainOccupancy { DomainOccupancyEvidence.Empty },
                controlledAuthority = controlled,
                assignments = { selectedAssignments[it.operationId] },
                transitions = authority::businessTransitions,
                sharedLoginDirectory = sharedDirectory,
                providerRepository = authProviders,
                attemptVerifier = attemptVerifier,
                receiptVerifier = domainReceiptVerifier,
                assignmentScopeObserver = restore.scopeObserver,
                assignmentEvidenceProvider = restore.evidenceProvider,
            ),
        )

    /** What production has today: no transition service, no controlled authority, no occupancy. */
    val production: BusinessMetadataRuntime =
        BusinessMetadataRuntime.create(repositories, transactionManager, inactiveAuthority.fences)

    val operators =
        BusinessOperatorFacade(
            BusinessSetupService(
                repositories.installation,
                repositories.identity,
                repositories.grants,
                sharedLoginDirectory = sharedDirectory,
            ),
            repositories.installation,
            transactionManager,
        )

    private fun transitionsOver(adapters: AuthorityTransitionAdapters): AssembledAuthority {
        val repository = WriteAdmissionRepository(named)
        val factory = WriteAdmissionRuntimeFactory(named, digests, repository, WriterSettlementVerifier())
        val hook = WriteRecoveryAssembly.enqueueHook(factory)
        val liveAuthority =
            object : LiveWriteAuthority by adapters.liveAuthority {
                override fun requireCurrent(
                    command: WriteAdmissionCommand,
                    lockedEpochs: Map<Digest32, Long>,
                ): LiveAuthorityVerdict {
                    val extra = extraWriteFences[command.authority.operationId].orEmpty()
                    return when (val verdict = adapters.liveAuthority.requireCurrent(command, lockedEpochs)) {
                        is LiveAuthorityVerdict.Current -> LiveAuthorityVerdict.Current(verdict.derivedFenceTargets + extra)
                        else -> verdict
                    }
                }
            }
        targetResolver = observedResolver(adapters.targetResolver)
        admissionStore = proxied(WriteAdmissionStore(repository, digests, liveAuthority, Clock.systemUTC(), hook))
        originalWriter = restore.writer?.create(factory, admissionStore, liveAuthority)
        recovery =
            WriteRecoveryAssembly.create(
                WriteRecoverySpec(
                    runtimeFactory = factory,
                    admissionStore = admissionStore,
                    metadataTransactionManager = transactionManager,
                    settlement = originalWriter?.settlement ?: UntouchedWriter,
                    eligibility = adapters.eligibility,
                    targetResolver = targetResolver,
                    applier = adapters.applier,
                    issuance = CredentialIssuance { error("No Business reduction issues a credential") },
                    limits = restore.limits,
                    businessHoldRecovery = adapters::businessHoldRecovery,
                ),
            )
        val observed =
            object : TransitionService by recovery.transitions {
                override fun begin(
                    command: TransitionCommand,
                    verifiedContext: VerifiedTransitionContext,
                ): TransitionOutcome =
                    recovery.transitions.begin(command, verifiedContext).also {
                        statements.markBeginReturned()
                        afterBegin()
                    }
            }
        return AssembledAuthority(observed, admissionStore)
    }

    private fun observedResolver(resolver: TransitionTargetResolver): TransitionTargetResolver =
        object : TransitionTargetResolver by resolver {
            override fun resolveAuthority(
                authority: ClosureScope.Authority,
                context: VerifiedTransitionContext,
                underFenceLocks: Boolean,
            ): AuthorityScopeResolution =
                when (val answer = resolver.resolveAuthority(authority, context, underFenceLocks)) {
                    is AuthorityScopeResolution.Resolved -> {
                        AuthorityScopeResolution.Resolved(resolvedScopes(authority, answer.scopes))
                    }

                    else -> {
                        answer
                    }
                }
        }

    private fun proxied(store: WriteAdmissionStore): WriteAdmissionStore {
        val manager: TransactionManager = transactionManager
        val factory = ProxyFactory(store)
        factory.isProxyTargetClass = true
        factory.addAdvice(TransactionInterceptor(manager, AnnotationTransactionAttributeSource()))
        return factory.proxy as WriteAdmissionStore
    }

    override fun close() {
        recovery.close()
        originalWriter?.close()
        pool.close()
    }

    private companion object {
        const val CONNECTION_TIMEOUT_MS = 10_000L
    }
}

/** Test-only isolated attempt verifier for integration contract suites; never packaged in main sources (#1337). */
internal class ContractBusinessIdentityAttemptVerifier : BusinessIdentityAttemptVerifier {
    @Volatile
    var available: Boolean = true

    private val refusedAttempts = ConcurrentHashMap<UUID, String>()

    fun refuseAttempt(
        attemptId: UUID,
        reasonCode: String,
    ) {
        refusedAttempts[attemptId] = reasonCode
    }

    override fun verifyAttempt(attempt: VerifiedBusinessEnrollmentAttempt): AttemptVerificationResult {
        if (!available) return AttemptVerificationResult.Refused("verifier_unavailable")
        refusedAttempts[attempt.attemptId]?.let { return AttemptVerificationResult.Refused(it) }
        return AttemptVerificationResult.Verified
    }
}

/** Test-only isolated domain receipt verifier for integration contract suites; never packaged in main sources (#1337). */
internal class ContractBusinessDomainReceiptVerifier : BusinessDomainReceiptVerifier {
    @Volatile
    var available: Boolean = true

    private val allowedReceipts = ConcurrentHashMap<UUID, String>()

    fun allowReceipt(
        attemptId: UUID,
        receiptId: String,
    ) {
        allowedReceipts[attemptId] = receiptId
    }

    fun revokeReceipt(attemptId: UUID) {
        allowedReceipts.remove(attemptId)
    }

    override fun verifyCommittedReceipt(
        attempt: BusinessIdentityLinkAttemptRow,
        domainReceiptId: String,
    ): DomainReceiptVerificationResult {
        if (!available) return DomainReceiptVerificationResult.Refused("verifier_unavailable")
        val expected = allowedReceipts[attempt.attemptId]
        return if (expected != null && expected == domainReceiptId) {
            DomainReceiptVerificationResult.Confirmed
        } else {
            DomainReceiptVerificationResult.Refused("domain_receipt_unconfirmed")
        }
    }
}
