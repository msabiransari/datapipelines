package co.datapipelines.auth

import jakarta.servlet.http.Cookie
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** Persisted status of a member's TOTP authenticator in `public.member_authenticators`. */
enum class MfaFactorStatus(
    val wire: String,
) {
    ACTIVE("ACTIVE"),
    INACTIVE("INACTIVE"),
    ;

    companion object {
        fun fromWire(value: String): MfaFactorStatus =
            entries.firstOrNull { it.wire == value } ?: error("Unknown MFA factor status: $value")
    }
}

/** Purpose of a short-lived server-side transaction in `public.member_mfa_challenges`. */
enum class MfaChallengePurpose(
    val wire: String,
) {
    LOGIN_PASSWORD("LOGIN_PASSWORD"),
    LOGIN_CHALLENGE("LOGIN_CHALLENGE"),
    LOGIN_ENROLL("LOGIN_ENROLL"),
    STEP_UP("STEP_UP"),
    REPLACE("REPLACE"),
    ;

    companion object {
        fun fromWire(value: String): MfaChallengePurpose =
            entries.firstOrNull { it.wire == value } ?: error("Unknown MFA challenge purpose: $value")
    }
}

/** One row of `public.member_authenticators`. Ciphertext never leaves `toString()`. */
data class MemberAuthenticator(
    val memberId: UUID,
    val status: MfaFactorStatus,
    val epoch: Int,
    val secretSealed: ByteArray?,
    val encryptionKeyVersion: Int?,
    val lastAcceptedStep: Long?,
    val enrolledAt: Instant?,
    val resetAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        /** The revocation epoch of a member without a factor row. A stored epoch is never below [FIRST_FACTOR_EPOCH]. */
        const val NO_FACTOR_EPOCH = 0
        const val FIRST_FACTOR_EPOCH = 1

        /** What a session that verified no authenticator records at sign-in ([LiveSessionAuthority.unrevokedSince], #1417). */
        fun revocationEpoch(stored: MemberAuthenticator?): Int = stored?.epoch ?: NO_FACTOR_EPOCH

        /**
         * The one statement of whether no recovery, host bootstrap or replacement has committed since a sign-in recorded
         * [revocationEpoch] (#1417): [currentEpoch] is the member's stored epoch (null with no factor row) and [everReset]
         * whether `reset_at` is set. Each of the three advances the stored epoch, or writes the member's first row with
         * `reset_at` set. A first enrolment also writes epoch 1, but never sets `reset_at`; it ends no session.
         */
        fun unrevokedSince(
            currentEpoch: Int?,
            everReset: Boolean,
            revocationEpoch: Int,
        ): Boolean {
            val current = currentEpoch ?: NO_FACTOR_EPOCH
            val firstEnrolment = revocationEpoch == NO_FACTOR_EPOCH && current == FIRST_FACTOR_EPOCH && !everReset
            return current == revocationEpoch || firstEnrolment
        }
    }

    override fun toString(): String =
        "MemberAuthenticator(memberId=$memberId, status=$status, epoch=$epoch, keyVersion=$encryptionKeyVersion)"

    override fun equals(other: Any?): Boolean =
        other is MemberAuthenticator &&
            memberId == other.memberId &&
            status == other.status &&
            epoch == other.epoch &&
            encryptionKeyVersion == other.encryptionKeyVersion &&
            lastAcceptedStep == other.lastAcceptedStep

    override fun hashCode(): Int = memberId.hashCode() * 31 + epoch
}

/** One row of `public.member_mfa_challenges`. Pending sealed seed and digest never appear in `toString()`. */
data class MfaChallenge(
    val id: UUID,
    val memberId: UUID,
    val purpose: MfaChallengePurpose,
    val loginMethod: LoginMethod,
    val provider: String,
    val primaryAuthenticatedAt: Instant,
    val returnTo: String,
    val handoffId: UUID?,
    val enrollmentAuthId: UUID?,
    val pendingSecretSealed: ByteArray?,
    val pendingEncryptionKeyVersion: Int?,
    val authorizedFactorEpoch: Int?,
    val failedAttempts: Int,
    val maxAttempts: Int,
    val expiresAt: Instant,
    val consumedAt: Instant?,
    val createdAt: Instant,
    /** The provider pin of a provider sign-in (#1293 r5, R5-D3); null for a local password challenge or an old row. */
    val providerPin: ProviderPin? = null,
    /** The shared directory binding pin of a provider sign-in (#1337, V78); null for local password challenges. */
    val bindingPin: LoginBindingPin? = null,
    /** The sign-in that asked for a step-up (#1239, V81); null for every other purpose and for a session without one. */
    val ceremonyId: UUID? = null,
) {
    override fun toString(): String =
        "MfaChallenge(id=$id, memberId=$memberId, purpose=$purpose, attempts=$failedAttempts/$maxAttempts, expiresAt=$expiresAt)"

    override fun equals(other: Any?): Boolean = other is MfaChallenge && id == other.id

    override fun hashCode(): Int = id.hashCode()
}

/** One row of `public.member_mfa_enrollment_authorizations`. */
data class EnrollmentAuthorization(
    val id: UUID,
    val memberId: UUID,
    val issuedBy: UUID?,
    val issuedVia: String,
    val expiresAt: Instant,
    val consumedAt: Instant?,
    val revokedAt: Instant?,
    val createdAt: Instant,
)

/** Uncached primary-PostgreSQL projection read by `JwtAuthenticationFilter` on every management request. */
data class LiveSessionAuthority(
    val userId: UUID,
    val isActive: Boolean,
    val isAdmin: Boolean,
    val kind: UserKind,
    val factorStatus: MfaFactorStatus?,
    val factorEpoch: Int?,
    /** The account's System directory identity is ACTIVE at exactly its stored email, read with the row (#1337 D5). */
    val holdsDirectoryLogin: Boolean,
    /**
     * Whether the session named a sign-in that is live, unexpired, of this member and recorded with exactly the account the
     * session presents: the same verified factor epoch, or the same revocation epoch (#1239). Whether that account is still
     * good is [LiveSessionAssurance]'s question, asked of the presented values.
     */
    val holdsSignIn: Boolean,
    /** A recovery or `dp-admin mfa-bootstrap` has reset this member's factor at least once (`reset_at` is set). */
    val factorEverReset: Boolean = true,
) {
    val isHuman: Boolean get() = kind == UserKind.HUMAN
    val hasActiveFactor: Boolean get() = factorStatus == MfaFactorStatus.ACTIVE && factorEpoch != null

    /**
     * Whether no recovery, host bootstrap or replacement has committed since a session recorded [revocationEpoch]
     * ([MemberAuthenticator.revocationEpoch] at sign-in, #1417); the rule is [MemberAuthenticator.unrevokedSince].
     */
    fun unrevokedSince(revocationEpoch: Int): Boolean = MemberAuthenticator.unrevokedSince(factorEpoch, factorEverReset, revocationEpoch)
}

/**
 * Thrown when a persisted sealed MFA seed's `encryption_key_version` column disagrees with the
 * unsigned leading version byte of `secret_sealed` (#1237, Security).
 */
class MfaSeedVersionMismatchException(
    message: String,
) : RuntimeException(message)

/** Random token minting, SHA-256 hex digesting, and MFA cookie construction (#1237). */
object MfaTokens {
    const val TRANSACTION_COOKIE = "dp_mfa_tx"
    const val TRANSACTION_COOKIE_PATH = "/auth/mfa"
    const val CHALLENGE_TTL_SECONDS = 300L
    const val ENROLLMENT_AUTH_TTL_SECONDS = 900L
    const val MAX_CHALLENGE_ATTEMPTS = 5
    const val FRESH_PRIMARY_WINDOW_SECONDS = 300L

    private const val TOKEN_BYTES = 32
    private val RANDOM = SecureRandom()

    /** Mints a 256-bit URL-safe opaque token (43 chars, no padding). */
    fun generateOpaqueToken(): String {
        val raw = ByteArray(TOKEN_BYTES).also { RANDOM.nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    /** Computes the lowercase hex SHA-256 digest persisted in PostgreSQL. */
    fun sha256Hex(rawToken: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(rawToken.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Host-only, Secure, HttpOnly, SameSite=Lax pre-session transaction cookie scoped to `/auth/mfa`. */
    fun transactionCookie(
        rawToken: String,
        authProperties: AuthProperties,
        maxAgeSeconds: Int = CHALLENGE_TTL_SECONDS.toInt(),
    ): Cookie =
        Cookie(TRANSACTION_COOKIE, rawToken).apply {
            isHttpOnly = true
            secure = authProperties.secureCookies()
            path = TRANSACTION_COOKIE_PATH
            maxAge = maxAgeSeconds
            setAttribute("SameSite", "Lax")
        }

    /** Clears the pre-session transaction cookie. */
    fun clearedTransactionCookie(authProperties: AuthProperties): Cookie =
        Cookie(TRANSACTION_COOKIE, "").apply {
            isHttpOnly = true
            secure = authProperties.secureCookies()
            path = TRANSACTION_COOKIE_PATH
            maxAge = 0
            setAttribute("SameSite", "Lax")
        }

    /** Clears any stale `dp_session` cookie on primary login entry. */
    fun clearedSessionCookie(authProperties: AuthProperties): Cookie =
        Cookie(OidcSuccessHandler.SESSION_COOKIE, "").apply {
            isHttpOnly = true
            secure = authProperties.secureCookies()
            path = "/"
            maxAge = 0
            setAttribute("SameSite", "Lax")
        }
}
