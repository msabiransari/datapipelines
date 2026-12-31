package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/** Which authenticated side asks to resolve an identity provider (#1293 A01b). */
enum class RegistrySide(
    val wire: String,
) {
    SYSTEM("system"),
    BUSINESS("business"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(RegistrySide::wire)

        fun fromWire(value: String): RegistrySide = requireNotNull(BY_WIRE[value]) { "Unsupported registry side: $value" }
    }
}

/** Provider protocol stored in `public.auth_providers`. Only [OIDC] is eligible for Business bindings and links. */
enum class ProviderProtocol(
    val wire: String,
) {
    OIDC("oidc"),
    OAUTH2("oauth2"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(ProviderProtocol::wire)

        fun fromWire(value: String): ProviderProtocol = requireNotNull(BY_WIRE[value]) { "Unsupported provider protocol: $value" }
    }
}

/** Lifecycle states for providers, provider bindings, clients, admissions and admission scopes. */
enum class RegistryEntryState(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    REVOKED("REVOKED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(RegistryEntryState::wire)

        fun fromWire(value: String): RegistryEntryState = requireNotNull(BY_WIRE[value]) { "Unsupported registry state: $value" }
    }
}

/** Pin source for confidential service keys (`business_auth.service_keys`). */
enum class ServiceKeySource(
    val wire: String,
) {
    PUBLIC_JWK("public_jwk"),
    MANAGED_JWKS("managed_jwks"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(ServiceKeySource::wire)

        fun fromWire(value: String): ServiceKeySource = requireNotNull(BY_WIRE[value]) { "Unsupported service key source: $value" }
    }
}

/** Lifecycle states for `business_auth.service_keys` (add new distinct pin, explicitly retire old one). */
enum class ServiceKeyState(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    RETIRED("RETIRED"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(ServiceKeyState::wire)

        fun fromWire(value: String): ServiceKeyState = requireNotNull(BY_WIRE[value]) { "Unsupported service key state: $value" }
    }
}

/** Immutable revision vector captured on primary PostgreSQL at registry resolution time. */
data class RegistryRevisionVector(
    val registryRevision: Long = 1L,
    val providerRevision: Long? = null,
    val providerVersion: Long? = null,
    val installationRevision: Long? = null,
    val bindingRevision: Long? = null,
    val clientRevision: Long? = null,
    val serviceMappingRevision: Long? = null,
    val serviceKeyRevision: Long? = null,
    val admissionRevision: Long? = null,
    val admissionScopeRevision: Long? = null,
) {
    init {
        require(registryRevision >= 1L) { "registryRevision must be positive" }
        val optionals =
            listOfNotNull(
                providerRevision,
                providerVersion,
                installationRevision,
                bindingRevision,
                clientRevision,
                serviceMappingRevision,
                serviceKeyRevision,
                admissionRevision,
                admissionScopeRevision,
            )
        require(optionals.all { it >= 1L }) { "All present revisions must be positive" }
    }
}

/** Immutable exact pins of a resolved shared identity provider (#1293 §A.3 for #1239). */
data class ResolvedProvider(
    val providerId: UUID,
    val registrationId: String,
    val side: RegistrySide,
    val protocol: ProviderProtocol,
    val displayName: String,
    val issuerUri: String?,
    val discoveryUri: String?,
    val jwksUri: String?,
    val authorizationUri: String?,
    val tokenUri: String?,
    val userInfoUri: String?,
    val userNameAttribute: String?,
    val emailsUri: String?,
    val scopes: List<String>,
    val callbackUri: String,
    val approvedRedirects: Set<String>,
    val approvedOrigins: Set<String>,
    val clientId: String,
    val credentialRef: String,
    val credentialVersion: Int,
    val ownerId: String,
    val metadataDigest: String?,
    val jwksDigest: String?,
    val metadataExpiresAt: Instant?,
    val allowedChannels: Set<WriteChannel>,
    val revisions: RegistryRevisionVector,
    val fenceTargets: Set<FenceTarget>,
    val evaluatedAt: Instant,
) {
    init {
        require(registrationId.isNotBlank() && displayName.isNotBlank()) { "registrationId and displayName must not be blank" }
        require(callbackUri.isNotBlank() && clientId.isNotBlank() && credentialRef.isNotBlank()) { "Provider pins must not be blank" }
        require(credentialVersion >= 1 && ownerId.isNotBlank()) { "credentialVersion and ownerId must be valid" }
        require(allowedChannels.isNotEmpty() && fenceTargets.isNotEmpty()) { "allowedChannels and fenceTargets must not be empty" }
    }
}

/** Typed outcome of [ProviderRegistry.resolve]; fails closed on unknown, disabled, stale, expired or unavailable state. */
sealed interface ProviderResolution {
    data class Resolved(
        val provider: ResolvedProvider,
    ) : ProviderResolution

    data class Denied(
        val error: BusinessError,
        val reason: String,
    ) : ProviderResolution

    data class Unavailable(
        val reason: String,
    ) : ProviderResolution
}

/** Primary-PostgreSQL resolution port for shared identity providers (#1293 §A.3 for #1239). */
interface ProviderRegistry {
    fun resolve(
        side: RegistrySide,
        providerId: UUID,
    ): ProviderResolution
}

/** Immutable active service key pin for a confidential Business client. */
data class ResolvedServiceKey(
    val id: UUID,
    val clientId: UUID,
    val kid: String,
    val keySource: ServiceKeySource,
    val publicKeyJwkJson: String?,
    val managedJwksUri: String?,
    val ownerPrincipalId: UUID,
    val validFrom: Instant,
    val validUntil: Instant,
    val revision: Long,
    /** SHA-256 hex of the managed key set this pin was checked against (#1293 round 5, R5-D6); null for `public_jwk`. */
    val managedJwksDigest: String? = null,
) {
    init {
        require(kid.isNotBlank()) { "kid must not be blank" }
        require(validUntil.isAfter(validFrom)) { "validUntil must be after validFrom" }
        require(revision >= 1L) { "revision must be positive" }
    }
}

/** Immutable exact pins of a resolved Business client admission (#1293 §A.3 for #1239). */
data class ResolvedClientAdmission(
    val clientId: UUID,
    val clientCode: String,
    val clientKind: BusinessClientKind,
    val displayName: String,
    val pkceMethod: String?,
    val tokenEndpointAuthMethod: String,
    val browserOrigin: String?,
    val audience: String,
    val approvedRedirects: Set<String>,
    val approvedAudiences: Set<String>,
    val principalId: UUID,
    val principalKind: BusinessPrincipalKind,
    val serviceOwnerPrincipalId: UUID?,
    val serviceKeys: List<ResolvedServiceKey>,
    val providerBindingIds: Set<UUID>,
    val admissionId: UUID,
    val admissionScopeId: UUID,
    val scope: BusinessScope,
    val allowedChannels: Set<WriteChannel>,
    val revisions: RegistryRevisionVector,
    val fenceTargets: Set<FenceTarget>,
    val evaluatedAt: Instant,
    /**
     * The `clientRedirect` fence of each approved redirect, by exact URI (#1293 round 2, R2-D4). A sign-in that uses a
     * redirect adds that redirect's fence to its own dependencies (#1239); nothing in #1293 is admitted under one.
     */
    val redirectFenceTargets: Map<String, FenceTarget> = emptyMap(),
    /**
     * The `providerBinding` fence of each usable binding, by binding id (#1293 round 5, F6). A sign-in through one binding
     * adds that binding's fence to its own dependencies (#1239); a closed binding never ends a sign-in through another.
     */
    val providerBindingFenceTargets: Map<UUID, FenceTarget> = emptyMap(),
    /**
     * The one entry an interactive admission was resolved through (#1338); null for a confidential service admission. Its
     * fences are already in [fenceTargets], and its pins are rechecked through [EntryRegistry.recheck] before each later effect.
     */
    val entry: ResolvedEntry? = null,
) {
    init {
        require(clientCode.isNotBlank() && displayName.isNotBlank() && audience.isNotBlank()) {
            "Client admission identifiers must not be blank"
        }
        require(allowedChannels.isNotEmpty() && fenceTargets.isNotEmpty()) { "allowedChannels and fenceTargets must not be empty" }
    }
}

/** Typed outcome of [ClientRegistry.resolve]; fails closed on unknown, disabled, stale, expired or unavailable state. */
sealed interface ClientResolution {
    data class Resolved(
        val admission: ResolvedClientAdmission,
    ) : ClientResolution

    data class Denied(
        val error: BusinessError,
        val reason: String,
    ) : ClientResolution

    data class Unavailable(
        val reason: String,
    ) : ClientResolution
}

/**
 * Primary-PostgreSQL resolution port for Business OAuth clients and principal admissions (#1293 §A.3 for #1239).
 *
 * The four-argument form resolves confidential service admissions only: a browser or native client is refused there
 * with `entry_selection_required`, because interactive authority needs the verified entry the caller selected (#1338).
 */
interface ClientRegistry {
    fun resolve(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scope: BusinessScope,
    ): ClientResolution

    /** Resolves an interactive admission through exactly the verified [entry]; fails closed when no entry reader is installed. */
    fun resolve(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scope: BusinessScope,
        entry: VerifiedEntryRequest,
    ): ClientResolution = ClientResolution.Unavailable(ENTRY_REGISTRY_UNAVAILABLE)

    companion object {
        const val ENTRY_SELECTION_REQUIRED = "entry_selection_required"
        const val ENTRY_REGISTRY_UNAVAILABLE = "entry_registry_unavailable"
    }
}

/**
 * Primary-PostgreSQL resolution port for approved interactive entries on either side (#1338, implementation §2.4).
 *
 * [resolveEntry] makes one joined lookup bounded to two matches, so an ambiguous request is detected and denied; it returns
 * exactly one live tuple, a denial, or unavailability. [recheck] makes one joined lookup for the exact pins of an earlier
 * resolution and resolves only while every pin still holds on primary. Neither reads a replica or a cache.
 */
interface EntryRegistry {
    fun resolveEntry(request: VerifiedEntryRequest): EntryResolution

    fun recheck(pins: EntryPins): EntryResolution
}

/**
 * Verified Business browser caller supplied by the authentication layer (#1293 §A.2).
 * Production leaves [BusinessBrowserCallerPort] unbound until #1239/#1295 deliver live session/caller verification.
 */
data class VerifiedBusinessBrowserCaller(
    val subjectPrincipalId: UUID,
    val clientId: UUID,
    val audience: String,
    val sessionId: UUID,
    val actorPrincipalId: UUID? = null,
    val scope: BusinessScope = BusinessScope.BUSINESS,
    val contextRevision: Long,
    val sessionRevision: Long,
    val pageContextDigest: Digest32,
    val correlationId: UUID = UUID.randomUUID(),
) {
    init {
        require(audience.isNotBlank()) { "audience must not be blank" }
        require(contextRevision >= 1L && sessionRevision >= 1L) { "revisions must be positive" }
        require(actorPrincipalId == null || actorPrincipalId != subjectPrincipalId) {
            "actorPrincipalId must differ from subjectPrincipalId"
        }
    }
}

/** Resolution result from [BusinessBrowserCallerPort]. */
sealed interface BusinessBrowserCallerOutcome {
    /** No Business browser credential was presented on this request. */
    data object Absent : BusinessBrowserCallerOutcome

    data class Verified(
        val caller: VerifiedBusinessBrowserCaller,
    ) : BusinessBrowserCallerOutcome

    data class Rejected(
        val error: BusinessError,
        val reason: String,
    ) : BusinessBrowserCallerOutcome
}

/**
 * Port resolving a verified Business browser caller for protected Business HTTP routes (#1293 §A.2).
 * Never accepts unverified request assertions; production registers no implementation until #1239/#1295.
 */
fun interface BusinessBrowserCallerPort {
    fun resolve(
        authorizationHeader: String?,
        cookieHeader: String?,
        pageContextHeader: String?,
        requestPath: String,
        requestMethod: String,
    ): BusinessBrowserCallerOutcome
}
