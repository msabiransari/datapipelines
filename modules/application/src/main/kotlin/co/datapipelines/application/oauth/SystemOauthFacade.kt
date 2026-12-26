package co.datapipelines.application.oauth

import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthAssertionRepository
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthFamilyRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthWriteProvenanceRepository
import co.datapipelines.auth.oauth.SystemAttemptRepository
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemCodeRepository
import co.datapipelines.auth.oauth.SystemConsentFamilyRepository
import co.datapipelines.auth.oauth.SystemCredentialRepository
import co.datapipelines.auth.oauth.SystemGrantRepository
import co.datapipelines.auth.oauth.SystemResourceTokens
import co.datapipelines.authorization.DelegationWithdrawals
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.SystemGrantVerifier
import co.datapipelines.authorization.SystemOriginalGrantVerifier
import co.datapipelines.authorization.SystemWriteTargetResolver
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration

/** What the System issuer of an application is assembled from. Every store reads and writes the metadata primary. */
@Suppress("LongParameterList") // the assembly spec: every parameter is one collaborator or limit
class SystemOauthSpec(
    val endpoints: IssuerEndpoints,
    val jdbc: NamedParameterJdbcTemplate,
    val transactionManager: PlatformTransactionManager,
    val signingKeys: IssuerSigningKeys,
    val sealer: SecretSealer,
    val audit: AuditEventSink,
    val mfa: MfaRepository,
    val directory: SharedLoginDirectoryPort?,
    val entries: EntryRegistryRuntime,
    val attemptTtl: Duration,
    val codeTtl: Duration,
    /** Null in production until #1327: the routes then answer `temporarily_unavailable` and write nothing. */
    val activation: SystemOauthActivation? = null,
)

/** Façade so `modules/web` mounts the System issuer without a module edge to `modules/authorization` (#1239 §A.1). */
object SystemOauthFacade {
    fun create(spec: SystemOauthSpec): OauthBackend = SystemOauthRuntime(parts(spec))

    /** Verifies the bearers this issuer signs, for a resource route of the same application (#1240). */
    fun grantVerifier(spec: SystemOauthSpec): SystemGrantVerifier = SystemGrantVerification(parts(spec))

    /**
     * Judges the grant a run or write was admitted under when its status or result is read later (#1240). The caller also
     * verifies the bearer presented for that read.
     */
    fun originalGrantVerifier(spec: SystemOauthSpec): SystemOriginalGrantVerifier = SystemGrantVerification(parts(spec))

    /** Ends a member's confirmation for the registry that recorded it (#1333). */
    fun withdrawals(spec: SystemOauthSpec): DelegationWithdrawals {
        val parts = parts(spec)
        return ConsentWithdrawals(parts.transactions, OauthFamilyEnd(parts.transactions, parts.families, parts::closer)) { id ->
            parts.confirmations.findByAuthorization(id)?.let {
                ConfirmedFamily(it.id, it.authorizationRevision, it.signIn.memberId)
            }
        }
    }

    /**
     * The live authority of writes under these grants, for `AuthorityTransitionAdapters.bindSystemWrites`. It joins the
     * admission's transaction, so [spec] must read through the same DataSource as [factory].
     */
    fun writeAuthority(
        spec: SystemOauthSpec,
        factory: WriteAdmissionRuntimeFactory,
        targets: SystemWriteTargetResolver = SystemWriteTargetResolver.FAIL_CLOSED,
    ): LiveWriteAuthority {
        require(spec.jdbc.jdbcTemplate.dataSource === factory.jdbc.jdbcTemplate.dataSource) {
            "The System write authority reads inside the admission's own transaction"
        }
        return SystemLiveWriteAuthority.over(parts(spec), factory, targets)
    }

    /** Stores which grant admitted a write; the admission store of [factory] needs it before it admits an OAuth write. */
    fun provenanceHook(factory: WriteAdmissionRuntimeFactory): WriteAdmissionHook =
        SystemWriteProvenanceHook(SystemGrantRepository(factory.jdbc), OauthWriteProvenanceRepository(factory.jdbc, OauthSide.SYSTEM))

    internal fun parts(spec: SystemOauthSpec): SystemOauthParts {
        val clients = OauthSystemClientRepository(spec.jdbc.jdbcTemplate)
        val credentials = SystemCredentialRepository(spec.jdbc)
        val entries = spec.entries.entryRegistry
        return SystemOauthParts(
            endpoints = spec.endpoints,
            clients = clients,
            approvals = AuthEntryRepository(spec.jdbc.jdbcTemplate),
            entries = entries,
            checks = SystemMintChecks(clients, credentials, spec.mfa, SystemCeremonyRepository(spec.jdbc), spec.directory, entries),
            attempts = SystemAttemptRepository(spec.jdbc),
            codes = SystemCodeRepository(spec.jdbc),
            credentials = credentials,
            grants = SystemGrantRepository(spec.jdbc),
            families = OauthFamilyRepository(spec.jdbc, OauthSide.SYSTEM),
            confirmations = SystemConsentFamilyRepository(spec.jdbc),
            spentAssertions = OauthAssertionRepository(spec.jdbc, OauthSide.SYSTEM),
            keys = spec.signingKeys,
            tokens = SystemResourceTokens(spec.endpoints.issuer, spec.signingKeys),
            sealer = spec.sealer,
            audit = spec.audit,
            transactions = OauthTransactions(spec.transactionManager, spec.jdbc),
            activation = spec.activation,
            limits = OauthFlowLimits(spec.attemptTtl, spec.codeTtl),
        )
    }
}
