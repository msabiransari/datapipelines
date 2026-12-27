package co.datapipelines.application.oauth

import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.business.BusinessMetadataRuntime
import co.datapipelines.application.registry.JdbcClientRegistry
import co.datapipelines.application.registry.JdbcEntryRegistry
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.oauth.BusinessAttemptRepository
import co.datapipelines.auth.oauth.BusinessCodeRepository
import co.datapipelines.auth.oauth.BusinessConsentFamilyRepository
import co.datapipelines.auth.oauth.BusinessCredentialRepository
import co.datapipelines.auth.oauth.BusinessDelegationRepository
import co.datapipelines.auth.oauth.BusinessOauthGrantRepository
import co.datapipelines.auth.oauth.BusinessOpeningRepository
import co.datapipelines.auth.oauth.BusinessProtocolSessionRepository
import co.datapipelines.auth.oauth.BusinessResourceTokens
import co.datapipelines.auth.oauth.BusinessSignInProofRepository
import co.datapipelines.auth.oauth.BusinessUpstream
import co.datapipelines.auth.oauth.IssuerEndpoints
import co.datapipelines.auth.oauth.IssuerSigningKeys
import co.datapipelines.auth.oauth.OauthAssertionRepository
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthFamilyRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.GrantVerifier
import co.datapipelines.authorization.LiveWriteAuthority
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration

/** What the Business issuer of an application is assembled from; only an installation with Business enabled has one. */
@Suppress("LongParameterList") // the assembly spec: every parameter is one collaborator or limit
class BusinessOauthSpec(
    val endpoints: IssuerEndpoints,
    val jdbc: NamedParameterJdbcTemplate,
    val transactionManager: PlatformTransactionManager,
    val signingKeys: IssuerSigningKeys,
    /** The active Business metadata over the same primary. */
    val metadata: BusinessMetadataRuntime,
    val sealer: SecretSealer,
    /** The provider side of a person's sign-in. */
    val upstream: BusinessUpstream,
    val attemptTtl: Duration,
    val codeTtl: Duration,
    /** Null in production until #1327: the routes then answer `temporarily_unavailable` and write nothing. */
    val activation: BusinessOauthActivation? = null,
)

/** Façade so `modules/web` mounts the Business issuer without a module edge to `modules/authorization` (#1239 §A.1). */
object BusinessOauthFacade {
    /** The issuer of both sides; [system] alone answers for the System resource. */
    fun create(
        system: OauthBackend,
        spec: BusinessOauthSpec,
    ): BusinessOauthIssuer = BusinessOauthIssuer(system, parts(spec), spec.endpoints.systemResource)

    /** Verifies the Business bearers this issuer signs (#1295, #1298). */
    fun grantVerifier(spec: BusinessOauthSpec): GrantVerifier = parts(spec).let { BusinessGrantVerification(it, BusinessGrantJudge(it)) }

    /**
     * The live authority of Business writes under these grants, for `AuthorityTransitionAdapters.bindBusinessWrites`, which
     * hands over the [ordinary] one of #1292. It joins the admission's transaction, so [spec] must read through the same
     * DataSource as [factory].
     */
    fun writeAuthority(
        spec: BusinessOauthSpec,
        factory: WriteAdmissionRuntimeFactory,
        ordinary: LiveWriteAuthority,
    ): LiveWriteAuthority {
        require(spec.jdbc.jdbcTemplate.dataSource === factory.jdbc.jdbcTemplate.dataSource) {
            "The Business write authority reads inside the admission's own transaction"
        }
        return BusinessOauthWriteAuthority(parts(spec), ordinary, OauthWriteOrigins(OauthSide.BUSINESS, factory))
    }

    /** Stores which grant admitted a write; the admission store of [factory] needs it before it admits an OAuth write. */
    fun provenanceHook(factory: WriteAdmissionRuntimeFactory): WriteAdmissionHook =
        BusinessWriteProvenanceHook(BusinessOauthGrantRepository(factory.jdbc), OauthWriteOrigins(OauthSide.BUSINESS, factory))

    /** For `WriteRecoverySpec.issuance`: authorizes the one issuance of a completed context switch (#1294). */
    fun credentialIssuance(spec: BusinessOauthSpec): CredentialIssuance =
        parts(spec).let { BusinessCredentialIssuance(it, BusinessSessionReader(it, BusinessPeople(it))) }

    internal fun parts(spec: BusinessOauthSpec): BusinessOauthParts {
        val jdbc = spec.jdbc.jdbcTemplate
        val credentials = BusinessCredentialRepository(spec.jdbc)
        val entries = JdbcEntryRegistry(AuthEntryRepository(jdbc), BusinessEntryRepository(jdbc))
        val registry = BusinessProviderRegistryRepository(jdbc)
        val clients = JdbcClientRegistry(registry, entries)
        return BusinessOauthParts(
            endpoints = spec.endpoints,
            installation = BusinessInstallationRepository(jdbc),
            identity = BusinessIdentityRepository(jdbc),
            credentials = credentials,
            authorities = BusinessAuthorityReader(spec.metadata.grants, clients, credentials),
            grants = BusinessOauthGrantRepository(spec.jdbc),
            families = OauthFamilyRepository(spec.jdbc, OauthSide.BUSINESS),
            spentAssertions = OauthAssertionRepository(spec.jdbc, OauthSide.BUSINESS),
            keys = spec.signingKeys,
            tokens = BusinessResourceTokens(spec.endpoints.issuer, spec.signingKeys),
            transactions = OauthTransactions(spec.transactionManager, spec.jdbc),
            signIn = signIn(spec, registry, entries),
            delegations = BusinessDelegationRepository(spec.jdbc),
            confirmations = BusinessConsentFamilyRepository(spec.jdbc),
            activation = spec.activation,
        )
    }

    private fun signIn(
        spec: BusinessOauthSpec,
        registry: BusinessProviderRegistryRepository,
        entries: EntryRegistry,
    ): BusinessSignInParts {
        val grants = BusinessOauthGrantRepository(spec.jdbc)
        return BusinessSignInParts(
            clients = BusinessInteractiveClients(registry, grants::primaryNow, spec.endpoints),
            entries = entries,
            providers = AuthProviderRepository(spec.jdbc.jdbcTemplate, ObjectMapper()),
            tenantAssignments = spec.metadata.tenantAssignments,
            attempts = BusinessAttemptRepository(spec.jdbc),
            codes = BusinessCodeRepository(spec.jdbc),
            openings = BusinessOpeningRepository(spec.jdbc),
            sessions = BusinessProtocolSessionRepository(spec.jdbc),
            proofs = BusinessSignInProofRepository(spec.jdbc),
            sealer = spec.sealer,
            upstream = spec.upstream,
            limits = OauthFlowLimits(spec.attemptTtl, spec.codeTtl),
        )
    }
}
