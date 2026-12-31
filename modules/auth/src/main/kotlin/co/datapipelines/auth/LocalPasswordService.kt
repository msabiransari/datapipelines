package co.datapipelines.auth

import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/**
 * Password mutations for local accounts (auth.md §5A): the self-service change,
 * and the user-administration operations (create local user, reset, disable
 * local access, unlock).
 *
 * There is **no self-service email flow** (no "forgot password" link): a forgotten
 * password means an admin resets it here — a new random one-time credential under
 * the same forced-change rule as the config seed (§5A.2/§5A.4). Since 137 the
 * credential an admin mints is MAILED to the user when mail is configured
 * (§5A.8, [MailNotices]) — the welcome at creation, the reset mail at a reset —
 * and sys-ops hears about every creation; with mail off the admin screen shows
 * the password as before. Every mutation evicts the liveness/user cache
 * immediately (the forced-change gate reads `must_change_password` through it)
 * and audits with the actor, never any credential material.
 */
class LocalPasswordService(
    private val userRepository: UserRepository,
    private val userService: UserService,
    private val secretHasher: SecretHasher,
    private val authCache: AuthCache,
    private val auditLogger: AuditLogger,
    private val authProperties: AuthProperties,
    /** The two §5A.8 hook points hand the credential and the creation here; [MailNotices.NONE] is for test slices only. */
    private val mailNotices: MailNotices = MailNotices.NONE,
    transactionManager: PlatformTransactionManager? = null,
) {
    private val log = LoggerFactory.getLogger(LocalPasswordService::class.java)
    private val tx = transactionManager?.let(::TransactionTemplate)

    sealed interface ChangeResult {
        data object Success : ChangeResult

        /** The current-password check failed — same wording whatever the row state. */
        data object WrongCurrentPassword : ChangeResult

        /** Below (or above) the §5A.5 policy floor. */
        data class PolicyViolation(
            val reason: String,
        ) : ChangeResult

        /** The account has no local password to change (OIDC-only). */
        data object NoLocalAccount : ChangeResult

        /**
         * The account is inside its §5A.3 lockout window, so the current-password check
         * was not attempted. Without this, `changeOwn` is a brute-force oracle that the
         * lockout on `POST /login` does not cover.
         */
        data object AccountLocked : ChangeResult
    }

    sealed interface CreateResult {
        data class Success(
            val user: User,
            /** Shown to the admin exactly once — it is never stored retrievably. */
            val oneTimePassword: String,
        ) : CreateResult

        data object EmailTaken : CreateResult

        /** The login directory is held or unreadable (#1337); nothing was written and a later retry may succeed. */
        data object DirectoryUnavailable : CreateResult
    }

    /**
     * Self-service change (also the §5A.4 forced change): verifies the CURRENT
     * password first (a hijacked session must not be able to rotate the
     * credential), enforces the §5A.5 floor on the new one, and clears
     * `must_change_password` — the gate's key.
     */
    fun changeOwn(
        userId: UUID,
        currentPassword: String,
        newPassword: String,
    ): ChangeResult {
        val user = userRepository.findById(userId)
        val credential =
            user?.let { userRepository.findLocalCredential(it.email) }
                ?: return ChangeResult.NoLocalAccount

        rejectionFor(userId, credential, currentPassword, newPassword)?.let { return it }

        userRepository.setPassword(userId, secretHasher.hash(newPassword), mustChange = false)
        authCache.invalidateUser(userId)
        auditLogger.log("auth.password.changed", userId = userId)
        return ChangeResult.Success
    }

    /**
     * The three ways a self-service change is refused, in the order the login path uses,
     * or `null` when the change may proceed. Split out of [changeOwn] so the happy path
     * reads as one statement — and so each refusal carries its own audit trail beside the
     * condition that produced it.
     */
    private fun rejectionFor(
        userId: UUID,
        credential: LocalCredential,
        currentPassword: String,
        newPassword: String,
    ): ChangeResult? {
        // The §5A.3 lockout is consulted BEFORE any Argon2 work, exactly as the login path
        // does it: a locked account must cost an attacker nothing to probe, or the lock
        // becomes a CPU amplifier instead of a brake.
        val lockedUntil = credential.lockedUntil
        if (lockedUntil != null && lockedUntil.isAfter(Instant.now())) {
            auditLogger.log(
                "auth.password.change_failed",
                userId = userId,
                details = mapOf("reason" to "locked"),
            )
            return ChangeResult.AccountLocked
        }
        policyViolation(newPassword)?.let { return ChangeResult.PolicyViolation(it) }
        // #847 — a native verification fault THROWS SecretVerificationUnavailableException out of
        // here (503), before the counter, the cache invalidation and the audit row: it is no attempt.
        if (!secretHasher.verify(credential.passwordHash, currentPassword)) {
            // Counted and audited on the SAME counter as login (auth.md §5A.3). Before this,
            // the endpoint verified the current password with no lockout, no counting and no
            // audit on failure — an unmetered, silent guessing oracle sitting beside a login
            // path that was fully defended.
            val failure =
                userRepository.recordLocalLoginFailure(
                    userId,
                    authProperties.local.lockout.maxFailures,
                    authProperties.local.lockout.durationMinutes,
                )
            authCache.invalidateUser(userId)
            auditLogger.log(
                "auth.password.change_failed",
                userId = userId,
                details = mapOf("reason" to "bad_current_password"),
            )
            if (failure.lockedUntil != null) {
                auditLogger.log("auth.password.change_locked", userId = userId)
            }
            return ChangeResult.WrongCurrentPassword
        }
        return null
    }

    /**
     * Admin: create a local account with a random one-time password
     * (`must_change_password = TRUE`). Routes through the single §4.4 creation
     * path via [UserService.createLocalAccount] — the bootstrap grant semantics
     * are identical to every other creation path.
     *
     * The §5A.8 hook point: once the row, the credential and the audit row exist,
     * the welcome mail (the password) and the new-user notice (never the password)
     * are handed to [MailNotices]. [workspace] is the one the admin asked for in the
     * same act — the notice names it; the membership itself is the caller's.
     */
    fun createLocalUser(
        email: String,
        displayName: String,
        actorId: UUID,
        workspace: String? = null,
    ): CreateResult {
        val normalized = LoginEmailNormalizer.normalizeOrNull(email) ?: return CreateResult.EmailTaken
        val oneTime = generateOneTimePassword()
        val created =
            try {
                insertWithPassword(normalized, displayName, secretHasher.hash(oneTime), actorId) ?: return CreateResult.EmailTaken
            } catch (impaired: DirectoryUnavailableException) {
                // Not the address's fault: the caller must not tell the admin it is taken.
                log.warn("local account creation held by the shared login directory: reason={}", impaired.reasonCode)
                return CreateResult.DirectoryUnavailable
            }
        // Welcome and new-user notices run strictly AFTER commit (#1337 §A.2).
        mailNotices.welcome(created, oneTime)
        mailNotices.newUser(created, createdBy = actorLabel(actorId), workspace = workspace?.trim()?.takeIf { it.isNotEmpty() })
        return CreateResult.Success(created, oneTime)
    }

    /** Reservation, user row, password and audit row in one transaction; null when another writer took the address. */
    private fun insertWithPassword(
        email: String,
        displayName: String,
        passwordHash: String,
        actorId: UUID,
    ): User? {
        val createTx: () -> User = {
            val user = userService.createLocalAccount(email, displayName.trim().ifEmpty { email.substringBefore('@') })
            userRepository.setPassword(user.id, passwordHash, mustChange = true)
            auditLogger.log(
                "auth.user.created",
                userId = user.id,
                details = mapOf("actor" to actorId.toString(), "method" to "local"),
            )
            user
        }
        return try {
            tx?.execute { createTx() } ?: createTx()
        } catch (duplicate: DuplicateKeyException) {
            log.debug("local account creation lost the race (duplicate key)", duplicate)
            null
        } catch (impaired: DirectoryUnavailableException) {
            // A kind of refusal too, but not the address's fault: the caller answers it differently.
            throw impaired
        } catch (conflict: DirectoryReservationConflictException) {
            log.debug("local account creation refused by shared directory: reason={}", conflict.reasonCode)
            null
        }
    }

    /** The acting admin's email for the sys-ops notice; the id when the row is gone (never for a live actor). */
    private fun actorLabel(actorId: UUID): String = userRepository.findById(actorId)?.email ?: actorId.toString()

    /**
     * Admin: reset a password — a new random one-time credential,
     * `must_change_password = TRUE`, and the lockout cleared (the reset IS the
     * unlock path for an account that sprayed itself out, §5A.3).
     */
    fun resetPassword(
        userId: UUID,
        actorId: UUID,
    ): String? {
        val user = userRepository.findById(userId) ?: return null
        // auth.md §4.5/§4.7 (#215 A.6): the System account and a key's identity can never acquire
        // a credential. `null` is the same answer the caller already handles for "no such user" —
        // which is exactly what such a row is, as far as interactive login is concerned.
        if (!user.isHuman) return null
        val oneTime = generateOneTimePassword()
        userRepository.setPassword(userId, secretHasher.hash(oneTime), mustChange = true)
        authCache.invalidateUser(userId)
        auditLogger.log(
            "auth.password.reset",
            userId = userId,
            details = mapOf("actor" to actorId.toString(), "email" to user.email),
        )
        // §5A.8: a reset is its own act — two resets mint two credentials and two mails.
        mailNotices.passwordReset(user, oneTime, resetId = UUID.randomUUID())
        return oneTime
    }

    /** Admin: disable local access — the account becomes OIDC-only (§5A.1). */
    fun disableLocalAccess(
        userId: UUID,
        actorId: UUID,
    ): Boolean {
        val changed = userRepository.clearPassword(userId)
        if (changed) {
            authCache.invalidateUser(userId)
            auditLogger.log("auth.password.disabled", userId = userId, details = mapOf("actor" to actorId.toString()))
        }
        return changed
    }

    /** Admin: clear a lockout without touching the credential (§5A.3). */
    fun unlock(
        userId: UUID,
        actorId: UUID,
    ): Boolean {
        val changed = userRepository.clearLockout(userId)
        if (changed) {
            // `users.locked_until` rides the cached snapshot (the admin table's lock
            // indicator) — evict it, or a just-unlocked user renders locked for up to
            // the 60s TTL. Same rule as every other mutation above (T48a).
            authCache.invalidateUser(userId)
            auditLogger.log("auth.user.unlocked", userId = userId, details = mapOf("actor" to actorId.toString()))
        }
        return changed
    }

    private companion object {
        /**
         * The §5A.5 floor: 12 characters minimum, 128 maximum. Length is the factor
         * that resists offline cracking (NIST 800-63B — composition rules push users
         * to predictable patterns); the maximum bounds Argon2 input cost.
         */
        const val MIN_PASSWORD_LENGTH = 12
        const val MAX_PASSWORD_LENGTH = 128

        const val ONE_TIME_GROUPS = 3
        const val ONE_TIME_GROUP_LENGTH = 4
        const val BASE32 = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // no I/O/0/1 — read-out-loud safe

        val random = SecureRandom()

        fun policyViolation(password: String): String? =
            when {
                password.length < MIN_PASSWORD_LENGTH -> {
                    "Password must be at least $MIN_PASSWORD_LENGTH characters"
                }

                password.length > MAX_PASSWORD_LENGTH -> {
                    "Password must be at most $MAX_PASSWORD_LENGTH characters"
                }

                else -> {
                    null
                }
            }

        /** `xxxx-xxxx-xxxx` of unambiguous base32 — random, one-time, transcribable. */
        fun generateOneTimePassword(): String =
            (1..ONE_TIME_GROUPS)
                .map { (1..ONE_TIME_GROUP_LENGTH).map { BASE32[random.nextInt(BASE32.length)] }.joinToString("") }
                .joinToString("-")
    }
}
