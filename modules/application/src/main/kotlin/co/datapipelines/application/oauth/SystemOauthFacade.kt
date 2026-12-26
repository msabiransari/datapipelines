package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.SystemAttemptRepository
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemCodeRepository
import co.datapipelines.auth.oauth.SystemCredentialRepository
import co.datapipelines.auth.oauth.SystemGrantRepository
import co.datapipelines.auth.oauth.SystemOauthBackend
import co.datapipelines.auth.oauth.SystemResourceTokens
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
    fun create(spec: SystemOauthSpec): SystemOauthBackend = SystemOauthRuntime(parts(spec))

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
            keys = spec.signingKeys,
            tokens = SystemResourceTokens(spec.endpoints.issuer, spec.signingKeys),
            sealer = spec.sealer,
            audit = spec.audit,
            transactions = OauthTransactions(spec.transactionManager, spec.jdbc),
            activation = spec.activation,
            limits = SystemOauthLimits(spec.attemptTtl, spec.codeTtl),
        )
    }
}
