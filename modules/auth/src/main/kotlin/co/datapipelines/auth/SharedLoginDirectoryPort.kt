package co.datapipelines.auth

import java.time.Instant
import java.util.Locale
import java.util.UUID

/** Immutable side discriminator in `public.auth_identities` and `public.auth_identity_bindings` (#1337). */
enum class LoginSide(
    val wire: String,
) {
    SYSTEM("system"),
    BUSINESS("business"),
    ;

    companion object {
        fun fromWire(value: String): LoginSide =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("Unknown login side '$value'")
    }
}

/** Lifecycle state of a directory email reservation or credential binding (#1337). */
enum class DirectoryReservationState(
    val wire: String,
) {
    PENDING("PENDING"),
    ACTIVE("ACTIVE"),
    DISABLED("DISABLED"),
    QUARANTINED("QUARANTINED"),
    REVOKED("REVOKED"),
    ;

    companion object {
        fun fromWire(value: String): DirectoryReservationState =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("Unknown directory reservation state '$value'")
    }
}

/**
 * Shared locale-independent email normalizer across System and Business writers (#1337 §A.1).
 * Trims, lowercases with [Locale.ROOT], preserves dots and plus tags, and refuses blank,
 * malformed, or reserved service/system addresses (`system@system.invalid`, `*@keys.invalid`).
 */
object LoginEmailNormalizer {
    private const val MAX_EMAIL_LENGTH = 320
    private val CONTROL_OR_SPACE = Regex("[\\s\\p{Cntrl}]")

    fun normalizeOrNull(raw: String?): String? {
        if (raw == null) return null
        val normalized = raw.trim().lowercase(Locale.ROOT)
        val at = normalized.indexOf('@')
        val valid =
            normalized.isNotEmpty() &&
                normalized.length <= MAX_EMAIL_LENGTH &&
                !CONTROL_OR_SPACE.containsMatchIn(normalized) &&
                at > 0 &&
                at < normalized.length - 1 &&
                normalized.indexOf('@', at + 1) == -1 &&
                normalized != UserService.SYSTEM_ACTOR_EMAIL &&
                !normalized.endsWith("@${UserService.KEY_IDENTITY_DOMAIN}")
        return if (valid) normalized else null
    }
}

/** Row of `public.auth_identities` (#1337, V78). */
data class AuthIdentityRow(
    val id: UUID,
    val normalizedEmail: String,
    val side: LoginSide,
    val localAccountId: UUID,
    val state: DirectoryReservationState,
    val everActive: Boolean,
    val generation: Long,
    val revision: Long,
    val intentId: UUID?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val revokedAt: Instant?,
) {
    override fun toString(): String =
        "AuthIdentityRow(id=$id, side=${side.wire}, localAccountId=$localAccountId, " +
            "state=${state.wire}, generation=$generation, revision=$revision)"
}

/** Row of `public.auth_identity_bindings` (#1337, V78). */
data class AuthIdentityBindingRow(
    val id: UUID,
    val identityId: UUID?,
    val side: LoginSide,
    val localAccountId: UUID,
    val providerId: UUID,
    val providerRevision: Long,
    val namespaceKind: NamespaceKind,
    val namespaceValue: String,
    val subject: String,
    val state: DirectoryReservationState,
    val everActive: Boolean,
    val generation: Long,
    val revision: Long,
    val intentId: UUID?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val revokedAt: Instant?,
) {
    override fun toString(): String =
        "AuthIdentityBindingRow(id=$id, identityId=$identityId, side=${side.wire}, " +
            "localAccountId=$localAccountId, providerId=$providerId, state=${state.wire}, " +
            "generation=$generation, revision=$revision)"
}

/** Singleton row of `public.auth_directory_readiness` (#1337, V78). */
data class AuthDirectoryReadinessRow(
    val schemaVersion: Int,
    val phase: String,
    val inventoryGeneration: Long,
    val checkpoint: String,
    val expectedSystemCount: Long,
    val observedSystemCount: Long,
    val expectedBusinessCount: Long,
    val observedBusinessCount: Long,
    val outstandingConflicts: Long,
    val quarantinedCount: Long,
    val businessSchemaDetected: Boolean,
    val holdReason: String?,
    val revision: Long,
    val updatedAt: Instant,
) {
    val isReady: Boolean get() = phase == PHASE_READY && outstandingConflicts == 0L && holdReason == null

    companion object {
        const val PHASE_HELD = "HELD"
        const val PHASE_READY = "READY"
    }
}

/** Proved external credential inputs supplied to the single transactional writer (#1337 §A.1). */
data class VerifiedCredentialInput(
    val providerId: UUID,
    val providerRevision: Long,
    val namespaceKind: NamespaceKind,
    val namespaceValue: String,
    val subject: String,
) {
    override fun toString(): String =
        "VerifiedCredentialInput(providerId=$providerId, providerRevision=$providerRevision, " +
            "namespaceKind=${namespaceKind.wire})"

    /**
     * Whether a subject bound through the registration [boundProviderId] may be used through this credential's registration
     * (#1337 r11 D1). An OIDC issuer is shared only by a reviewed alias of that issuer, which is the same sign-in method. The
     * registrations of one independent OAuth2 service share its namespace but stay separate methods, so another one needs an
     * explicit same-account link.
     */
    fun mayUseBindingOf(boundProviderId: UUID): Boolean = boundProviderId == providerId || namespaceKind != NamespaceKind.OAUTH2_PROVIDER
}

/** Closed set of reservation intents accepted by [SharedLoginDirectoryPort] (#1337 §A.1–§A.2). */
enum class ReservationIntentKind {
    SYSTEM_BOOTSTRAP_PROVISION,
    SYSTEM_LOCAL_CREATE,
    SYSTEM_FEDERATED_CLAIM,
    SYSTEM_FEDERATED_RETURNING,
    SYSTEM_IDENTITY_RESET,
    SYSTEM_ACCOUNT_STATE_CHANGE,
    BUSINESS_CONFIGURED_SETUP,
    BUSINESS_ENROLLMENT_RESERVE,
    BUSINESS_ENROLLMENT_CONFIRM,
    BUSINESS_ENROLLMENT_ACTIVATE,
    BUSINESS_ENROLLMENT_ABORT,
    BUSINESS_LINK_REVOKE,
    BUSINESS_PRINCIPAL_CLOSE,
    BUSINESS_PRINCIPAL_STATE_CHANGE,
}

/** Typed reservation command executed atomically in the metadata transaction (#1337 §A.1). */
data class DirectoryReservationCommand<T>(
    val intentKind: ReservationIntentKind,
    val intentId: UUID = UUID.randomUUID(),
    val correlationId: UUID = UUID.randomUUID(),
    val actorSide: String,
    val actorId: String,
    val side: LoginSide,
    val localAccountId: UUID,
    val rawEmail: String? = null,
    val credential: VerifiedCredentialInput? = null,
    val targetBindingId: UUID? = null,
    val targetIdentityId: UUID? = null,
    val desiredActive: Boolean? = null,
    val expectedGeneration: Long? = null,
    val expectedBindingRevision: Long? = null,
    val allowExistingSystemBootstrapClaim: Boolean = false,
    val lockParents: () -> Unit = {},
    val sideLocalWrite: (DirectoryWriteContext) -> T,
)

/** Committed directory facts passed into [DirectoryReservationCommand.sideLocalWrite] inside the same transaction. */
data class DirectoryWriteContext(
    val identity: AuthIdentityRow?,
    val binding: AuthIdentityBindingRow?,
    val createdIdentity: Boolean,
    val createdBinding: Boolean,
    val generation: Long,
    val canonicalEmail: String?,
)

/** Stable ownership receipt handed forward to #1239, #1254, #1294, #1298 and #1300 (#1337 §A.2). */
data class DirectoryOwnershipReceipt(
    val side: LoginSide,
    val localAccountId: UUID,
    val identityId: UUID?,
    val identityRevision: Long?,
    val identityState: DirectoryReservationState?,
    val bindingId: UUID?,
    val bindingRevision: Long?,
    val bindingState: DirectoryReservationState?,
    val generation: Long,
    val correlationId: UUID,
)

/** Closed typed outcome returned by [SharedLoginDirectoryPort.execute] (#1337 §A.1). */
sealed interface DirectoryReservationOutcome<out T> {
    data class Owned<T>(
        val receipt: DirectoryOwnershipReceipt,
        val value: T,
        val createdIdentity: Boolean,
        val createdBinding: Boolean,
    ) : DirectoryReservationOutcome<T>

    data class Pending<T>(
        val receipt: DirectoryOwnershipReceipt,
        val value: T,
    ) : DirectoryReservationOutcome<T>

    data class Conflict(
        val reasonCode: String,
        val correlationId: UUID,
    ) : DirectoryReservationOutcome<Nothing>

    data class Denied(
        val reasonCode: String,
        val correlationId: UUID,
    ) : DirectoryReservationOutcome<Nothing>

    data class Impaired(
        val reasonCode: String,
        val correlationId: UUID,
    ) : DirectoryReservationOutcome<Nothing>
}

/**
 * The directory rows a command will write, named before its caller locks any side-local row (#1337 r3 D4): every row of
 * one account, or the named bindings and the email rows they hang on, and the provider the change is pinned to.
 */
data class DirectoryKeyLock(
    val side: LoginSide,
    val accountId: UUID? = null,
    val bindingIds: Set<UUID> = emptySet(),
    val providerId: UUID? = null,
)

/**
 * Single internal transactional writer and scoped reader for the shared human login directory
 * (`public.auth_identities`, `public.auth_identity_bindings`, `public.auth_directory_readiness`).
 * Declared in `modules/auth`; implemented by `SharedLoginDirectoryCoordinator` in `modules/application` (#1337 §A.2).
 */
interface SharedLoginDirectoryPort {
    fun <T> execute(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T>

    /**
     * Locks, in the caller's open metadata transaction, the directory rows [request] names in the order every writer
     * uses: the provider row FOR SHARE, the readiness row FOR SHARE, the email rows, then the credential rows FOR UPDATE
     * (#1337 r3 D4). An administration command calls it after its installation row and before its own principals and
     * links, so the later [execute] takes no further contested lock.
     */
    fun lockKeys(request: DirectoryKeyLock)

    fun readReadiness(): AuthDirectoryReadinessRow?

    fun findSystemIdentityByAccount(userId: UUID): AuthIdentityRow?

    fun findSystemIdentityByEmail(rawEmail: String): AuthIdentityRow?

    fun findSystemBindingByCredential(
        namespaceKind: NamespaceKind,
        namespaceValue: String,
        subject: String,
    ): AuthIdentityBindingRow?

    fun findActiveSystemBinding(userId: UUID): AuthIdentityBindingRow?

    fun findBindingForSide(
        bindingId: UUID,
        side: LoginSide,
    ): AuthIdentityBindingRow?

    fun findBusinessIdentitiesByPrincipal(principalId: UUID): List<AuthIdentityRow>

    fun findBusinessBindingsByPrincipal(principalId: UUID): List<AuthIdentityBindingRow>
}
