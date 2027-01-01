package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.authority.AssembledAuthority
import co.datapipelines.application.authority.AuthorityTransitionAdapters
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.authority.AuthorityTransitionSpec
import co.datapipelines.application.authority.BusinessRegistryRepositories
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.oauth.BusinessDelegationPolicies
import co.datapipelines.application.oauth.BusinessHumanPolicies
import co.datapipelines.application.oauth.BusinessOauthActivation
import co.datapipelines.application.oauth.BusinessOauthFacade
import co.datapipelines.application.oauth.BusinessOauthIssuer
import co.datapipelines.application.oauth.IssuerSigningKeyLifecycle
import co.datapipelines.application.oauth.SystemOauthActivation
import co.datapipelines.application.oauth.SystemOauthFacade
import co.datapipelines.application.transition.BusinessOauthActivationSpec
import co.datapipelines.application.transition.SystemOauthActivationSpec
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.application.transition.WriteRecoverySpec
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.BusinessBrowserCallerPort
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
import co.datapipelines.authorization.SystemWriteTarget
import co.datapipelines.authorization.TenantAccessState
import co.datapipelines.authorization.TenantAccessVerdict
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
import java.util.concurrent.atomic.AtomicReference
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

    /** The people's confirmations of each side, as #1333 and #1296 will keep them. */
    val systemConsents = LiveSystemConsents()
    val businessConsents = LiveBusinessConsents()

    /** The one writer database of the installation, and its host operator. */
    val writer = CountingWriter()
    val evidence = LiveHostEvidence()
    val deployment: UUID = UUID.randomUUID()

    /** What the serving registry says a System operation writes to. */
    @Volatile
    var writeTarget: SystemWriteTarget? = null

    @Volatile
    var side: ClientSideVerdict = ClientSideVerdict.Open

    private val installation = UUID.randomUUID()

    override fun resolveForMint(
        client: SystemClientPins,
        verifiedSubject: SystemSubject,
        resource: String,
        requestedWorkspace: UUID?,
    ): SystemMintDecision {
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
        people: BusinessHumanPolicies? = null,
        baseUrl: String = BASE_URL,
        beans: (GenericApplicationContext) -> Unit = {},
    ) = LiveRegistryApp.Shape(baseUrl, enabled(people != null) + settings) { context ->
        beans(context)
        if (script != null) activate(context, script, people)
    }

    private fun enabled(business: Boolean) =
        mapOf("datapipelines.auth.oauth.enabled" to "true") +
            if (business) mapOf("datapipelines.business.enabled" to "true") else emptyMap()

    private fun activate(
        context: GenericApplicationContext,
        script: OauthLiveScript,
        people: BusinessHumanPolicies?,
    ) {
        context.registerBean(OauthLiveRuntime::class.java, Supplier { assembly(context, script, people != null) })
        context.registerBean(WriteRecoveryAssembly::class.java, Supplier { context.getBean(OauthLiveRuntime::class.java).recovery })
        context.registerBean(
            SystemOauthActivation::class.java,
            Supplier {
                context
                    .getBean(WriteRecoveryAssembly::class.java)
                    .systemOauthActivation(SystemOauthActivationSpec(script, script, script, script, script.systemConsents))
            },
        )
        if (people != null) activateBusiness(context, script, people)
    }

    /** The one façade the packaged Business runtime takes its transitions from, and the activation of its issuer. */
    private fun activateBusiness(
        context: GenericApplicationContext,
        script: OauthLiveScript,
        people: BusinessHumanPolicies,
    ) {
        context.registerBean(AuthorityTransitionRuntime::class.java, Supplier { context.getBean(OauthLiveRuntime::class.java).authority })
        // #1295 registers the issuer's own browser caller; asked for per request, because the filter chain is built first.
        val callers =
            BusinessBrowserCallerPort { authorization, cookie, page, path, method ->
                context.getBean(BusinessOauthIssuer::class.java).browserCallers.resolve(authorization, cookie, page, path, method)
            }
        context.registerBean(BusinessBrowserCallerPort::class.java, Supplier { callers })
        val tenants = TenantAccessState { _, _ -> TenantAccessVerdict.Allowed(1) }
        val delegation = BusinessDelegationPolicies(script, script.businessConsents)
        context.registerBean(
            BusinessOauthActivation::class.java,
            Supplier {
                context.getBean(BusinessMetadataRuntime::class.java)
                val live = context.getBean(OauthLiveRuntime::class.java)
                live.adapters.bindBusinessWrites { ordinary ->
                    LateWriteAuthority { BusinessOauthFacade.writeAuthority(LiveIssuerSpecs(context).business, live.factory, ordinary) }
                }
                live.recovery.businessOauthActivation(BusinessOauthActivationSpec(script, script, tenants, people, delegation))
            },
        )
    }

    private fun assembly(
        context: GenericApplicationContext,
        script: OauthLiveScript,
        business: Boolean,
    ): OauthLiveRuntime {
        val parts = Parts(context, script, business)
        lateinit var assembled: OauthLiveRuntime
        val recovery = AtomicReference<WriteRecoveryAssembly>()
        val adapters = AtomicReference<AuthorityTransitionAdapters>()
        val admissions = AtomicReference<WriteAdmissionStore>()
        val authority =
            AuthorityTransitionRuntime.active(
                AuthorityTransitionSpec(
                    systemRepository = AuthProviderRepository(parts.jdbc.jdbcTemplate, ObjectMapper()),
                    business = if (business) registries(context) else null,
                    metadataJdbc = parts.jdbc,
                    digests = parts.digests,
                    assemble = { bound ->
                        val store = parts.store(bound)
                        adapters.set(bound)
                        admissions.set(store)
                        recovery.set(WriteRecoveryAssembly.create(parts.recovery(store, bound) { assembled.issuerKeys }))
                        AssembledAuthority(recovery.get().transitions, store)
                    },
                ),
            )
        assembled =
            OauthLiveRuntime(authority, recovery.get(), admissions.get(), adapters.get(), parts.factory) {
                recovery.get().issuerKeyLifecycle(LiveIssuerSpecs(context).keys(script, parts.sides))
            }
        return assembled
    }

    private fun registries(context: GenericApplicationContext) =
        BusinessRegistryRepositories(
            context.getBean(BusinessInstallationRepository::class.java),
            context.getBean(BusinessIdentityRepository::class.java),
        )

    /** The beans one assembly is built over, and the two halves that need them. */
    private class Parts(
        private val context: GenericApplicationContext,
        private val script: OauthLiveScript,
        private val business: Boolean,
    ) {
        val factory: WriteAdmissionRuntimeFactory = context.getBean(WriteAdmissionRuntimeFactory::class.java)
        val digests: WriteAdmissionDigests = context.getBean(WriteAdmissionDigests::class.java)
        val jdbc: NamedParameterJdbcTemplate = context.getBean(NamedParameterJdbcTemplate::class.java)
        val sides = if (business) listOf(OauthSide.SYSTEM, OauthSide.BUSINESS) else listOf(OauthSide.SYSTEM)
        private val transactions = context.getBean("metadataTransactionManager", PlatformTransactionManager::class.java)

        fun recovery(
            store: WriteAdmissionStore,
            adapters: AuthorityTransitionAdapters,
            keys: () -> IssuerSigningKeyLifecycle,
        ) = WriteRecoverySpec(
            runtimeFactory = factory,
            admissionStore = store,
            metadataTransactionManager = transactions,
            settlement = script.writer,
            eligibility = adapters.eligibility,
            targetResolver = adapters.targetResolver,
            applier = adapters.applier,
            issuance = CredentialIssuance { error("No transition of this installation issues a credential") },
            businessHoldRecovery = adapters::businessHoldRecovery,
            issuerKeys = keys,
        )

        /** The store #1327 will assemble: each write's grant is stored with it, and the grant's own side judges it. */
        fun store(adapters: AuthorityTransitionAdapters): WriteAdmissionStore {
            adapters.bindSystemWrites(
                LateWriteAuthority {
                    SystemOauthFacade.writeAuthority(LiveIssuerSpecs(context).system, factory) { _, _, _, _ -> script.writeTarget }
                },
            )
            val system = WriteRecoveryAssembly.enqueueHook(factory).then(SystemOauthFacade.provenanceHook(factory))
            val hook = if (business) system.then(BusinessOauthFacade.provenanceHook(factory)) else system
            val repository = context.getBean(WriteAdmissionRepository::class.java)
            val target = WriteAdmissionStore(repository, digests, adapters.liveAuthority, Clock.systemUTC(), hook)
            return ProxyFactory(target)
                .apply {
                    isProxyTargetClass = true
                    addAdvice(TransactionInterceptor(transactions as TransactionManager, AnnotationTransactionAttributeSource()))
                }.proxy as WriteAdmissionStore
        }
    }
}
