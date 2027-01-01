package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.authority.AuthorityTransitionAdapters
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.oauth.BusinessOauthActivation
import co.datapipelines.application.oauth.BusinessOauthSpec
import co.datapipelines.application.oauth.IssuerKeyAuthority
import co.datapipelines.application.oauth.IssuerKeyAuthorityVerifier
import co.datapipelines.application.oauth.IssuerKeyCommand
import co.datapipelines.application.oauth.IssuerKeySide
import co.datapipelines.application.oauth.IssuerSigningKeyLifecycle
import co.datapipelines.application.oauth.SystemOauthActivation
import co.datapipelines.application.oauth.SystemOauthSpec
import co.datapipelines.application.oauth.VerifiedHostOperator
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.transition.IssuerKeyLifecycleSpec
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.oauth.BusinessUpstream
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerKeyCommandRepository
import co.datapipelines.auth.oauth.IssuerKeyFactory
import co.datapipelines.auth.oauth.IssuerSigningKeyRepository
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.web.BusinessOauthHttpConfiguration
import co.datapipelines.auth.oauth.web.OauthHttpConfiguration
import co.datapipelines.authorization.BusinessDelegationConsents
import co.datapipelines.authorization.DelegationConsentState
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.LockedDelegationConsent
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SystemConsentDecision
import co.datapipelines.authorization.SystemConsentRequest
import co.datapipelines.authorization.SystemDelegationConsents
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** What one start-up of a live server assembles once (#1239): the transition façade, the store behind it and its recovery. */
internal class OauthLiveRuntime(
    val authority: AuthorityTransitionRuntime,
    val recovery: WriteRecoveryAssembly,
    val store: WriteAdmissionStore,
    val adapters: AuthorityTransitionAdapters,
    val factory: WriteAdmissionRuntimeFactory,
    keys: () -> IssuerSigningKeyLifecycle,
) {
    /** The host-only lifecycle of the issuer keys; the recovery tick of this server applies its commands. */
    val issuerKeys: IssuerSigningKeyLifecycle by lazy(keys)
}

/** The System confirmations #1333 will keep, scripted: exactly one match or none. */
internal class LiveSystemConsents : SystemDelegationConsents {
    val live = ConcurrentHashMap<UUID, LockedSystemConsent>()

    override fun forPickup(request: SystemConsentRequest): SystemConsentDecision =
        live.values
            .singleOrNull {
                it.member == request.member && it.origin.clientId == request.originClientId &&
                    it.audience == request.audience && it.selectors == request.selectors
            }?.let(SystemConsentDecision::Live) ?: SystemConsentDecision.Denied("no_single_confirmation")

    override fun current(authorizationId: UUID): SystemConsentDecision =
        live[authorizationId]?.let(SystemConsentDecision::Live) ?: SystemConsentDecision.Denied("confirmation_withdrawn")
}

/** The Business confirmations #1296 will keep, scripted: the current state of each, with its generation. */
internal class LiveBusinessConsents : BusinessDelegationConsents {
    val live = ConcurrentHashMap<UUID, LockedDelegationConsent>()

    override fun current(authorizationId: UUID): DelegationConsentState =
        live[authorizationId]?.let(DelegationConsentState::Live) ?: DelegationConsentState.Ended("confirmation_withdrawn")
}

/** A writer that never saw a decision and cancels it for good, counting how often it was asked to settle each. */
internal class CountingWriter : WriterSettlement {
    private val calls = ConcurrentHashMap<UUID, AtomicInteger>()

    fun calls(decisionId: UUID): Int = calls[decisionId]?.get() ?: 0

    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome {
        calls.computeIfAbsent(decisionId) { AtomicInteger() }.incrementAndGet()
        return WriterSettlementOutcome.Cancelled
    }

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome = WriterLookupOutcome.NotFound
}

/** The host operator #1328 will verify: it recognizes only evidence it issued itself, for the command it is shown with. */
internal class LiveHostEvidence : IssuerKeyAuthorityVerifier {
    private val issued = ConcurrentHashMap.newKeySet<String>()

    fun fresh(): IssuerKeyAuthority = IssuerKeyAuthority("live-host-${UUID.randomUUID()}").also { issued += it.presented }

    override fun verify(
        authority: IssuerKeyAuthority,
        command: IssuerKeyCommand,
        now: Instant,
    ): VerifiedHostOperator? {
        if (authority.presented !in issued) return null
        return VerifiedHostOperator(
            operatorRef = "host:live",
            deploymentId = command.deploymentId,
            side = command.side,
            action = command.action,
            targetKid = command.targetKid,
            expectedKeyRevision = command.expectedKeyRevision,
            commandDigest = command.digest(),
            evidenceDigest = MessageDigest.getInstance("SHA-256").digest(authority.presented.toByteArray()),
            validFrom = now.minusSeconds(WINDOW_SECONDS),
            validUntil = now.plusSeconds(WINDOW_SECONDS),
        )
    }

    private companion object {
        const val WINDOW_SECONDS = 60L
    }
}

/** A write authority the store is given before the issuer it belongs to exists; it is asked for at the first write. */
internal class LateWriteAuthority(
    source: () -> LiveWriteAuthority,
) : LiveWriteAuthority {
    private val target by lazy(source)

    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict = target.requireCurrent(command, lockedEpochs)

    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict = target.requireDisclosureAllowed(authority, decisionId)

    override fun invalidateOnClose(
        transitionId: UUID,
        advancedEpochs: Map<Digest32, Long>,
    ) = target.invalidateOnClose(transitionId, advancedEpochs)
}

/** The specs the shipped configuration builds its issuers from, read from the beans of a running server. */
internal class LiveIssuerSpecs(
    private val context: ApplicationContext,
) {
    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private val limits get() = bean<AuthProperties>().oauth

    val system: SystemOauthSpec by lazy {
        SystemOauthSpec(
            endpoints = bean<IssuerEndpoints>(),
            jdbc = bean<NamedParameterJdbcTemplate>(),
            transactionManager = transactions(),
            signingKeys = context.getBean(OauthHttpConfiguration.SYSTEM_KEYS, IssuerSigningKeys::class.java),
            sealer = bean<SecretSealer>(),
            audit = bean<AuditLogger>(),
            mfa = bean<MfaRepository>(),
            directory = bean<SharedLoginDirectoryPort>(),
            entries = bean<EntryRegistryRuntime>(),
            attemptTtl = Duration.ofSeconds(limits.transactionTtlSeconds),
            codeTtl = Duration.ofSeconds(limits.codeTtlSeconds),
            activation = bean<SystemOauthActivation>(),
        )
    }

    val business: BusinessOauthSpec by lazy {
        BusinessOauthSpec(
            endpoints = bean<IssuerEndpoints>(),
            jdbc = bean<NamedParameterJdbcTemplate>(),
            transactionManager = transactions(),
            signingKeys = context.getBean(BusinessOauthHttpConfiguration.BUSINESS_KEYS, IssuerSigningKeys::class.java),
            metadata = bean<BusinessMetadataRuntime>(),
            sealer = bean<SecretSealer>(),
            upstream = bean<BusinessUpstream>(),
            attemptTtl = Duration.ofSeconds(limits.transactionTtlSeconds),
            codeTtl = Duration.ofSeconds(limits.codeTtlSeconds),
            activation = bean<BusinessOauthActivation>(),
        )
    }

    /** The issuer keys of [sides], under the host evidence of [script]. */
    fun keys(
        script: OauthLiveScript,
        sides: List<OauthSide>,
    ): IssuerKeyLifecycleSpec {
        val jdbc = bean<NamedParameterJdbcTemplate>()
        val stores =
            sides.map { side ->
                val factory = IssuerKeyFactory(bean<SecretSealer>(), side)
                IssuerKeySide(IssuerSigningKeyRepository(jdbc, side), IssuerKeyCommandRepository(jdbc, side), factory) to
                    OauthRevocationRepository(jdbc, side)
            }
        return IssuerKeyLifecycleSpec(script.deployment, stores, script.evidence, transactions(), bean<AuditLogger>())
    }

    private fun transactions() = context.getBean("metadataTransactionManager", PlatformTransactionManager::class.java)
}
