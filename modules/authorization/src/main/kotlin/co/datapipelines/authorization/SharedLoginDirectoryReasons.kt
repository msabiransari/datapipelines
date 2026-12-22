package co.datapipelines.authorization

/**
 * The one vocabulary of refusal reasons of the shared human login directory (#1337, implementation §2.2). They name what
 * was refused, never an address, a subject or the side that holds it.
 */
object SharedLoginDirectoryReasons {
    const val LOGIN_EMAIL_UNAVAILABLE = "login_email_unavailable"
    const val CREDENTIAL_UNAVAILABLE = "credential_unavailable"
    const val INVALID_OR_RESERVED_EMAIL = "invalid_or_reserved_email"
    const val INVALID_CREDENTIAL_INPUT = "invalid_credential_input"
    const val DIRECTORY_READINESS_HELD = "directory_readiness_held"
    const val DIRECTORY_UNAVAILABLE = "directory_unavailable"
    const val PROVIDER_NAMESPACE_UNVERIFIED = "provider_namespace_unverified"
    const val IDENTITY_OWNER_MISMATCH = "identity_owner_mismatch"
    const val IDENTITY_SIDE_MISMATCH = "identity_side_mismatch"
    const val IDENTITY_INACTIVE = "identity_inactive"
    const val BINDING_INACTIVE = "binding_inactive"
    const val BINDING_QUARANTINED = "binding_quarantined"
    const val BINDING_REVOKED = "binding_revoked"
    const val GENERATION_MISMATCH = "generation_mismatch"
    const val REVISION_MISMATCH = "revision_mismatch"
    const val RELEASE_FORBIDDEN_EVER_ACTIVE = "release_forbidden_ever_active"
    const val INTENT_MISMATCH = "intent_mismatch"
    const val PENDING_EMAIL_MISMATCH = "pending_email_mismatch"
    const val DOMAIN_RECEIPT_UNCONFIRMED = "domain_receipt_unconfirmed"
    const val RAW_LINK_INTENT_UNVERIFIED = "raw_link_intent_unverified"

    /** #1337 r3 D3: the administrator withdrew the target intent of the attempt's link ID. */
    const val LINK_INTENT_WITHDRAWN = "link_intent_withdrawn"

    /** #1337 r3 D3: the attempt names another principal, issuer or subject than its link's target intent. */
    const val LINK_INTENT_MISMATCH = "link_intent_mismatch"
}
