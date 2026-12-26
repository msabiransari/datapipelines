package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.authority.AssembledAuthority
import co.datapipelines.application.authority.AuthorityTransitionAdapters
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.authority.AuthorityTransitionSpec
import co.datapipelines.application.oauth.SystemOauthActivation
import co.datapipelines.application.transition.SystemOauthActivationSpec
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.application.transition.WriteRecoverySpec
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemClientAccess
import co.datapipelines.authorization.SystemClientPins
import co.datapipelines.authorization.SystemGrantLineage
import co.datapipelines.authorization.SystemGrantScope
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemMintDecision
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.SystemUseDecision
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteFenceTargets
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.aop.framework.ProxyFactory
import org.springframework.context.support.GenericApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import java.time.Clock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Supplier

/**
 * The parts #1327, #1333 and Recovery deliver later, scripted for one installation (#1239): the client projection, the side
 * clearance and the owner generations. Replicas of one installation share one instance.
 */
internal class OauthLiveScript :
    SystemClientAccess,
    ClientSideAccess,
    SideClearanceSource,
    OwnerEpochReader {
    /** One admission per client and person, with the workspace, ceiling and actions it carries. */
    data class Admission(
        val id: UUID,
        val workspaceId: UUID,
        val role: String,
        val actions: List<SystemActionPin>,
    )

    val admissions = ConcurrentHashMap<Pair<UUID, UUID>, Admission>()

    @Volatile
    var side: ClientSideVerdict = ClientSideVerdict.Open

    /** Runs inside each issuing transaction, before the admission is read; a race holds one there. */
    @Volatile
    var duringMint: () -> Unit = {}
    private val installation = UUID.randomUUID()

    override fun resolveForMint(
        client: SystemClientPins,
        verifiedSubject: SystemSubject,
        resource: String,
        requestedWorkspace: UUID?,
    ): SystemMintDecision {
        duringMint()
        val one =
            admissions[client.clientId to verifiedSubject.userId]
                ?.takeIf { requestedWorkspace == null || requestedWorkspace == it.workspaceId }
                ?: return SystemMintDecision.Denied("no_single_admission")
        return SystemMintDecision.Allowed(
            SystemMintAuthority(
                client = client,
                subject = verifiedSubject,
                scope = SystemGrantScope.WORKSPACE,
                workspaceId = one.workspaceId,
                role = one.role,
                admissionId = one.id,
                admissionRevision = 1,
                actions = one.actions,
                expiresAt = null,
                fenceTargets = fences(client),
            ),
        )
    }

    override fun authorizeUse(
        lineage: SystemGrantLineage,
        exactTarget: SystemUseTarget,
        action: String,
    ): SystemUseDecision {
        val live = lineage.actions.firstOrNull { it.action == action } ?: return SystemUseDecision.Denied("action_not_approved")
        return SystemUseDecision.Allowed(live, fences(lineage.client))
    }

    override fun requireOpen(
        installation: UUID,
        side: RegistrySide,
        scope: String,
        epoch: Long,
    ): ClientSideVerdict = this.side

    override fun current(side: RegistrySide): SideClearance = SideClearance(installation, "business", 1)

    override fun currentEpoch(
        side: RegistrySide,
        ownerId: UUID,
    ): Long = 1

    private fun fences(client: SystemClientPins): Set<FenceTarget> = setOf(WriteFenceTargets.client("system", client.clientId.toString()))
}

/**
 * The shipped application with its issuer on (#1239): [script] stands for the later lanes, everything else is the packaged
 * wiring over the shipped schema. Without a script nothing activates the issuer, as in every production installation today.
 */
internal object OauthLiveApp {
    const val BASE_URL = "https://dp.example.test"

    fun shape(
        script: OauthLiveScript?,
        settings: Map<String, String> = emptyMap(),
    ) = LiveRegistryApp.Shape(BASE_URL, mapOf("datapipelines.auth.oauth.enabled" to "true") + settings) { context ->
        if (script != null) activate(context, script)
    }

    private fun activate(
        context: GenericApplicationContext,
        script: OauthLiveScript,
    ) {
        context.registerBean(WriteRecoveryAssembly::class.java, Supplier { assembly(context) })
        context.registerBean(
            SystemOauthActivation::class.java,
            Supplier {
                context
                    .getBean(WriteRecoveryAssembly::class.java)
                    .systemOauthActivation(SystemOauthActivationSpec(script, script, script, script))
            },
        )
    }

    private fun assembly(context: GenericApplicationContext): WriteRecoveryAssembly {
        val factory = context.getBean(WriteAdmissionRuntimeFactory::class.java)
        val digests = context.getBean(WriteAdmissionDigests::class.java)
        val transactions = context.getBean("metadataTransactionManager", PlatformTransactionManager::class.java)
        val jdbc = context.getBean(NamedParameterJdbcTemplate::class.java)
        lateinit var assembled: WriteRecoveryAssembly
        AuthorityTransitionRuntime.active(
            AuthorityTransitionSpec(
                systemRepository = AuthProviderRepository(jdbc.jdbcTemplate, ObjectMapper()),
                business = null,
                metadataJdbc = jdbc,
                digests = digests,
                assemble = { adapters ->
                    val store = store(context.getBean(WriteAdmissionRepository::class.java), digests, adapters, factory, transactions)
                    assembled = WriteRecoveryAssembly.create(recovery(factory, store, transactions, adapters))
                    AssembledAuthority(assembled.transitions, store)
                },
            ),
        )
        return assembled
    }

    private fun recovery(
        factory: WriteAdmissionRuntimeFactory,
        store: WriteAdmissionStore,
        transactions: PlatformTransactionManager,
        adapters: AuthorityTransitionAdapters,
    ) = WriteRecoverySpec(
        runtimeFactory = factory,
        admissionStore = store,
        metadataTransactionManager = transactions,
        settlement = UntouchedWriter,
        eligibility = adapters.eligibility,
        targetResolver = adapters.targetResolver,
        applier = adapters.applier,
        issuance = CredentialIssuance { error("No transition of this installation issues a credential") },
    )

    private fun store(
        repository: WriteAdmissionRepository,
        digests: WriteAdmissionDigests,
        adapters: AuthorityTransitionAdapters,
        factory: WriteAdmissionRuntimeFactory,
        transactions: TransactionManager,
    ): WriteAdmissionStore {
        val hook = WriteRecoveryAssembly.enqueueHook(factory)
        val target = WriteAdmissionStore(repository, digests, adapters.liveAuthority, Clock.systemUTC(), hook)
        return ProxyFactory(target)
            .apply {
                isProxyTargetClass = true
                addAdvice(TransactionInterceptor(transactions, AnnotationTransactionAttributeSource()))
            }.proxy as WriteAdmissionStore
    }
}
