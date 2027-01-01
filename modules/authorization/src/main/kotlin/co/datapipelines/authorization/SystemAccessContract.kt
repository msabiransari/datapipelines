package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/** What a System OAuth credential may reach: one workspace, or the System itself for a service. */
enum class SystemGrantScope(
    val wire: String,
) {
    WORKSPACE("workspace"),
    SYSTEM("system"),
    ;

    companion object {
        fun fromWire(value: String): SystemGrantScope =
            requireNotNull(entries.singleOrNull { it.wire == value }) { "Unsupported System grant scope: $value" }
    }
}

/**
 * The security identity of one registered System client at the moment it was verified (#1239 §A.1). [incarnation] moves when
 * a security-relevant field changes, never for a label; [ownerEpoch] is the owner generation captured at registration.
 */
data class SystemClientPins(
    val clientId: UUID,
    val profile: String,
    val kind: String,
    val resource: String,
    val incarnation: Long,
    val ownerUserId: UUID,
    val ownerEpoch: Long,
) {
    init {
        require(incarnation >= 1L && ownerEpoch >= 1L) { "Client pins must be positive" }
        require(resource.isNotBlank()) { "A client is registered for one resource" }
    }
}

/** Whom a System credential speaks for. The kind is part of the identity: a member never stands in for a service. */
sealed interface SystemSubject {
    val userId: UUID

    /**
     * A member inside one live management sign-in, with the account that sign-in proved, copied from its record and never
     * recomputed: exactly one of a verified [factorEpoch] (at least 1) or, for a sign-in without an authenticator step, the
     * member's [revocationEpoch] (at least 0) when it completed (#1239 round 3).
     */
    data class Member(
        override val userId: UUID,
        val ceremonyId: UUID,
        val factorEpoch: Int?,
        val revocationEpoch: Int?,
    ) : SystemSubject {
        /** A sign-in that verified an authenticator code at [factorEpoch]. */
        constructor(userId: UUID, ceremonyId: UUID, factorEpoch: Int) : this(userId, ceremonyId, factorEpoch, null)

        init {
            val verified = factorEpoch != null && factorEpoch >= 1 && revocationEpoch == null
            val unverified = factorEpoch == null && revocationEpoch != null && revocationEpoch >= 0
            require(verified || unverified) { "A member's sign-in proved exactly one account" }
        }
    }

    /** The dedicated service identity of a client, authenticated by one exact registered key. */
    data class Service(
        override val userId: UUID,
        val serviceRevision: Long,
        val kid: String,
        val keyRevision: Long,
    ) : SystemSubject
}

/** One approved action a mint may include, pinned to the grant that approves it. [expiresAt] is exclusive. */
data class SystemActionPin(
    val action: String,
    val grantId: UUID,
    val grantRevision: Long,
    val expiresAt: Instant?,
    /** The further approval pins of the owning registry, as one canonical digest-friendly text. */
    val approvalPins: String = "",
) {
    init {
        require(action.isNotBlank() && grantRevision >= 1L) { "An action pin names an action at a positive revision" }
    }
}

/** What the owning registry allows one mint to carry, with everything the credential must stay pinned to. */
data class SystemMintAuthority(
    val client: SystemClientPins,
    val subject: SystemSubject,
    val scope: SystemGrantScope,
    val workspaceId: UUID?,
    /** The single role ceiling of a workspace admission; null for the System scope. */
    val role: String?,
    val admissionId: UUID,
    val admissionRevision: Long,
    val actions: List<SystemActionPin>,
    /** The earliest exclusive end of the whole authority, or null when only the token's own limits apply. */
    val expiresAt: Instant?,
    val fenceTargets: Set<FenceTarget>,
) {
    init {
        require((scope == SystemGrantScope.WORKSPACE) == (workspaceId != null && !role.isNullOrBlank())) {
            "A workspace authority names its workspace and role; a System authority names neither"
        }
        require(admissionRevision >= 1L) { "An admission pin is positive" }
        require(actions.distinctBy { it.action to it.grantId }.size == actions.size) { "An action grant is listed once" }
        require(fenceTargets.isNotEmpty()) { "A mint authority links fences" }
    }
}

/** The stored lineage of one credential, as its verifier read it on primary. */
data class SystemGrantLineage(
    val grantId: UUID,
    val client: SystemClientPins,
    val subject: SystemSubject,
    val scope: SystemGrantScope,
    val workspaceId: UUID?,
    val role: String?,
    val admissionId: UUID,
    val admissionRevision: Long,
    /** Every action the mint pinned; a use needs only the one it performs. */
    val actions: List<SystemActionPin>,
    val expiresAt: Instant,
)

/** The exact thing a credential is used on. */
data class SystemUseTarget(
    val workspaceId: UUID?,
    val resourceId: String,
    val resourceVersion: Int?,
    val channel: WriteChannel,
    /** The operation performed. A delegated credential covers exactly one, so it is refused on a target that names none. */
    val operationId: String? = null,
)

/** Typed outcome of [SystemClientAccess.resolveForMint]. Only [Allowed] can lead to a credential. */
sealed interface SystemMintDecision {
    data class Allowed(
        val authority: SystemMintAuthority,
    ) : SystemMintDecision

    /** Nothing approves the request, or it is ambiguous without a workspace selector. */
    data class Denied(
        val reason: String,
    ) : SystemMintDecision

    /** The presented pins were true once; the caller starts again. */
    data class Stale(
        val reason: String,
    ) : SystemMintDecision

    data class Unavailable(
        val reason: String,
    ) : SystemMintDecision
}

/** Typed outcome of [SystemClientAccess.authorizeUse]. */
sealed interface SystemUseDecision {
    /** The one approved action this use performs and the fences its admission links. */
    data class Allowed(
        val action: SystemActionPin,
        val fenceTargets: Set<FenceTarget>,
    ) : SystemUseDecision

    data class Denied(
        val reason: String,
    ) : SystemUseDecision

    data class Stale(
        val reason: String,
    ) : SystemUseDecision

    data class Unavailable(
        val reason: String,
    ) : SystemUseDecision
}

/**
 * The System client projection (#1239 §A.1; client-administration R2 to R4). #1333 implements it over its registrations,
 * nominations and approvals, #1241 and #1301 for their own purposes. It reads primary and never asks the Business
 * registry. Production installs [Refusing] until the owning implementation is delivered.
 *
 * Both calls run inside the caller's metadata transaction and may take share locks on the rows they rely on.
 *
 * The role of a credential is a ceiling and grants nothing. The issuer checks that a member still belongs to the workspace,
 * that the admission is unmoved and that a workspace credential stays in its workspace; the implementation decides, in both
 * calls, whether the member's live role itself allows the action's capability, so a downgrade denies the action at once and
 * leaves what the lower role still allows.
 */
interface SystemClientAccess {
    /** Resolves exactly one admission; an ambiguous request without [requestedWorkspace] is denied. */
    fun resolveForMint(
        client: SystemClientPins,
        verifiedSubject: SystemSubject,
        resource: String,
        requestedWorkspace: UUID?,
    ): SystemMintDecision

    /** Decides one use of a stored credential. Losing one pinned action never invalidates another. */
    fun authorizeUse(
        lineage: SystemGrantLineage,
        exactTarget: SystemUseTarget,
        action: String,
    ): SystemUseDecision

    /** The default: no projection is installed, so nothing can be minted or used. */
    object Refusing : SystemClientAccess {
        const val REASON = "system_client_access_not_installed"

        override fun resolveForMint(
            client: SystemClientPins,
            verifiedSubject: SystemSubject,
            resource: String,
            requestedWorkspace: UUID?,
        ): SystemMintDecision = SystemMintDecision.Unavailable(REASON)

        override fun authorizeUse(
            lineage: SystemGrantLineage,
            exactTarget: SystemUseTarget,
            action: String,
        ): SystemUseDecision = SystemUseDecision.Unavailable(REASON)
    }
}
