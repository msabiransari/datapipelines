package co.datapipelines.auth.oauth

import java.time.Instant
import java.util.UUID

/** The ways a Business grant is minted; [wire] is `business_auth.oauth_grants.grant_type`. */
enum class BusinessGrantType(
    val wire: String,
    val familyKind: OauthTargetKind,
) {
    CLIENT_CREDENTIALS("client_credentials", OauthTargetKind.SERVICE),
    AUTHORIZATION_CODE("authorization_code", OauthTargetKind.CODE_CHILD),
    SESSION("session", OauthTargetKind.CODE_CHILD),

    /** Works only at the token endpoint, for one confirmed operation. */
    DELEGATION_SUBJECT("delegation_subject", OauthTargetKind.CONSENT),
    TOKEN_EXCHANGE("token_exchange", OauthTargetKind.CONSENT),
    ;

    val delegated: Boolean get() = familyKind == OauthTargetKind.CONSENT

    companion object {
        fun fromWire(value: String): BusinessGrantType =
            requireNotNull(entries.singleOrNull { it.wire == value }) { "Unsupported Business grant type: $value" }
    }
}

/** The session, entry and exact sign-in a person's grant came through. */
data class BusinessGrantSignInPin(
    val sid: UUID,
    val sessionRevision: Long,
    val contextRevision: Long,
    val entryId: UUID,
    val providerBindingId: UUID,
    val identityLinkId: UUID,
)

/** The backend and the one confirmed operation a delegated grant belongs to. */
data class BusinessGrantDelegationPin(
    val delegationClientId: UUID,
    val ownerEpoch: Long,
    val operationGrantId: UUID,
    val generation: Long,
    /** The subject token an exchanged grant descends from; null for the subject token itself. */
    val parentGrantId: UUID?,
)

/** One Business grant with its whole lineage. The token itself is never stored; [id] is its `jti`. */
data class BusinessOauthGrantRow(
    val id: UUID,
    val type: BusinessGrantType,
    val familyId: UUID,
    val codeId: UUID?,
    val clientId: UUID,
    val clientRevision: Long,
    val subjectPrincipalId: UUID,
    val actorPrincipalId: UUID?,
    val audience: String,
    /** Null for Business scope. */
    val tenantId: UUID?,
    val roleCode: String,
    val assignmentId: UUID,
    val assignmentRevision: Long,
    val signIn: BusinessGrantSignInPin?,
    val delegation: BusinessGrantDelegationPin?,
    val clientKid: String?,
    val signingKeyId: UUID,
    val pinsJson: String,
    val authorizationEpoch: Long,
    val restoreEpoch: Long,
    val issuedAt: Instant,
    val expiresAt: Instant,
) {
    val service: Boolean get() = type == BusinessGrantType.CLIENT_CREDENTIALS

    /** The client the token was given to and that its `client_id` names: a backend for what it exchanged. */
    val issuedTo: UUID get() = delegation?.takeIf { type == BusinessGrantType.TOKEN_EXCHANGE }?.delegationClientId ?: clientId
}

/** A stored grant as a verifier finds it; [usable] is on the primary's clock and [active] ignores the token's own end. */
data class StoredBusinessGrant(
    val row: BusinessOauthGrantRow,
    val revision: Long,
    val active: Boolean,
    val usable: Boolean,
    val familyOpen: Boolean,
    val familyRevision: Long,
    /** The current generation of a consent family; 0 for every other family. */
    val familyGeneration: Long,
    val familySubjectTokenId: UUID?,
)

/** The family of one code exchange. [subjectId] and [sid] are filled once the browser opened its session. */
data class NewCodeFamily(
    val id: UUID,
    val clientId: UUID,
    val subjectId: UUID?,
    val sid: UUID?,
    val createdAt: Instant,
    val expiresAt: Instant,
)
