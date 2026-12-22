package co.datapipelines.authorization

/**
 * Internal typed refusal and outcome contracts for the shared human login directory (#1337,
 * implementation §2.2). Keeps F01 decision/token wire schemas unchanged while giving
 * `modules/application` and tests a single typed vocabulary of directory outcomes and refusals.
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
    const val VERIFIER_UNAVAILABLE = "verifier_unavailable"
    const val DOMAIN_RECEIPT_UNCONFIRMED = "domain_receipt_unconfirmed"
    const val LEGACY_IDENTITY_FIELDS_FORBIDDEN = "legacy_identity_fields_forbidden"
    const val RAW_LINK_INTENT_UNVERIFIED = "raw_link_intent_unverified"
    const val EMAIL_VERIFICATION_REQUIRED = "email_verification_required"

    val ALL_REFUSAL_REASONS: Set<String> =
        setOf(
            LOGIN_EMAIL_UNAVAILABLE,
            CREDENTIAL_UNAVAILABLE,
            INVALID_OR_RESERVED_EMAIL,
            INVALID_CREDENTIAL_INPUT,
            DIRECTORY_READINESS_HELD,
            DIRECTORY_UNAVAILABLE,
            PROVIDER_NAMESPACE_UNVERIFIED,
            IDENTITY_OWNER_MISMATCH,
            IDENTITY_SIDE_MISMATCH,
            IDENTITY_INACTIVE,
            BINDING_INACTIVE,
            BINDING_QUARANTINED,
            BINDING_REVOKED,
            GENERATION_MISMATCH,
            REVISION_MISMATCH,
            RELEASE_FORBIDDEN_EVER_ACTIVE,
            INTENT_MISMATCH,
            PENDING_EMAIL_MISMATCH,
            VERIFIER_UNAVAILABLE,
            DOMAIN_RECEIPT_UNCONFIRMED,
            LEGACY_IDENTITY_FIELDS_FORBIDDEN,
            RAW_LINK_INTENT_UNVERIFIED,
            EMAIL_VERIFICATION_REQUIRED,
        )
}

/** Side discriminator for the shared login directory boundary (#1337). */
enum class DirectorySide(
    val wire: String,
) {
    SYSTEM("system"),
    BUSINESS("business"),
}

/** Outcome category of a shared login directory command (#1337 §A.1). */
enum class DirectoryOutcomeKind(
    val wire: String,
) {
    OWNED("OWNED"),
    PENDING("PENDING"),
    CONFLICT("CONFLICT"),
    DENIED("DENIED"),
    IMPAIRED("IMPAIRED"),
}
