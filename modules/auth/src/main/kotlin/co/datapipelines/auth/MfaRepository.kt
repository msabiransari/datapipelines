package co.datapipelines.auth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.util.UUID

/**
 * Primary-PostgreSQL repository for management MFA factors, challenges, and single-use enrollment
 * authorizations (#1237, dp-auth-spec §§4–5).
 *
 * Every table reference is schema-qualified (`public.*`) and every value is bound. All authority
 * reads bypass `AuthCache`.
 *
 * ## Canonical row-lock order (#1237 r2 C6, r9 D8b)
 * Every transaction that locks multiple MFA tables or multiple rows follows one order so
 * concurrent sign-ins, recoveries, key retirements and purges cannot form a deadlock cycle:
 * 1. `public.member_mfa_challenges` FIRST: multi-row updates ([invalidateOpenChallenges],
 *    [closeExpiredOldKeySetups]) acquire rows in ascending `id` order (`ORDER BY id FOR UPDATE`);
 *    single-row writers lock at most one row ([findChallengeForUpdate]); retention
 *    ([purgeExpiredChallengesBatch]) uses `FOR UPDATE SKIP LOCKED` and never waits.
 * 2. `public.member_authenticators` SECOND (one row per member).
 * 3. `public.member_mfa_enrollment_authorizations` THIRD.
 */
@Suppress("TooManyFunctions", "LargeClass") // one focused SQL statement per persistence operation
class MfaRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    /** What the session rule built on these rows demands ([LiveSessionAssurance], #1417); required by default. */
    val mode: ManagementMfaMode = ManagementMfaMode.REQUIRED,
) {
    /**
     * Uncached primary-PostgreSQL session authority check used by [JwtAuthenticationFilter] and
     * [OidcSignedInBounceFilter] on every management decision.
     *
     * `directory_login` is the use-time half of record §2.2 (#1337 D5): the account's System directory identity is ACTIVE at
     * exactly `users.email`, the same predicate sign-in completion checks at issuance. A disputed legacy human (no identity),
     * a disabled identity or an address the directory no longer maps to ends every session — password or provider — on the
     * next request on every replica.
     *
     * [ceremonyId] is the sign-in the session names (#1239): it must be LIVE, unexpired on this server's clock, of the same
     * member and recorded with the account the session presents, [factorEpoch] or [revocationEpoch], compared as stored. A
     * session that names none holds none. Whether the presented account is still good is not decided here.
     */
    fun readLiveSessionAuthority(
        userId: UUID,
        ceremonyId: UUID?,
        factorEpoch: Int?,
        revocationEpoch: Int?,
    ): LiveSessionAuthority? =
        jdbc
            .query(
                """
                SELECT u.id,
                       u.is_active,
                       u.is_admin,
                       u.kind,
                       a.status AS factor_status,
                       a.epoch  AS factor_epoch,
                       (a.reset_at IS NOT NULL) AS factor_ever_reset,
                       EXISTS (
                           SELECT 1
                             FROM public.auth_identities i
                            WHERE i.side = 'system'
                              AND i.local_account_id = u.id
                              AND i.state = 'ACTIVE'
                              AND i.normalized_email = u.email
                       ) AS directory_login,
                       EXISTS (
                           SELECT 1
                             FROM public.oauth_system_ceremonies c
                            WHERE c.id = CAST(:ceremonyId AS uuid)
                              AND c.member_id = u.id
                              AND c.state = 'LIVE'
                              AND c.expires_at > pg_catalog.clock_timestamp()
                              AND c.factor_epoch IS NOT DISTINCT FROM CAST(:factorEpoch AS integer)
                              AND c.revocation_epoch IS NOT DISTINCT FROM CAST(:revocationEpoch AS integer)
                       ) AS sign_in_live
                  FROM public.users u
                  LEFT JOIN public.member_authenticators a ON a.member_id = u.id
                 WHERE u.id = :userId
                """.trimIndent(),
                MapSqlParameterSource("userId", userId)
                    .addValue("ceremonyId", ceremonyId, Types.OTHER)
                    .addValue("factorEpoch", factorEpoch, Types.INTEGER)
                    .addValue("revocationEpoch", revocationEpoch, Types.INTEGER),
                AUTHORITY_MAPPER,
            ).firstOrNull()

    /**
     * [readLiveSessionAuthority] inside a writing transaction (#1293 round 2, R2-D7): the directory identity, the user row and
     * then the factor row are held `FOR SHARE` first, so a disable, a demotion or a factor change still in flight is waited for
     * and then read as committed. The identity comes first because every directory writer locks it before the account (#1337).
     * The sign-in comes last (#1239), so a logout still in flight is waited for too.
     */
    fun readLiveSessionAuthorityForShare(
        userId: UUID,
        ceremonyId: UUID?,
        factorEpoch: Int?,
        revocationEpoch: Int?,
    ): LiveSessionAuthority? {
        val params = MapSqlParameterSource("userId", userId).addValue("ceremonyId", ceremonyId, Types.OTHER)
        jdbc.queryForList(
            "SELECT id FROM public.auth_identities WHERE side = 'system' AND local_account_id = :userId ORDER BY id FOR SHARE",
            params,
            UUID::class.java,
        )
        jdbc.queryForList("SELECT id FROM public.users WHERE id = :userId FOR SHARE", params, UUID::class.java)
        jdbc.queryForList(
            "SELECT member_id FROM public.member_authenticators WHERE member_id = :userId FOR SHARE",
            params,
            UUID::class.java,
        )
        if (ceremonyId != null) {
            jdbc.queryForList("SELECT id FROM public.oauth_system_ceremonies WHERE id = :ceremonyId FOR SHARE", params, UUID::class.java)
        }
        return readLiveSessionAuthority(userId, ceremonyId, factorEpoch, revocationEpoch)
    }

    /** Clears the pending notice flag and returns true for exactly one completing sign-in. */
    fun takeNewUserNotice(memberId: UUID): Boolean =
        jdbc.update(
            """
            UPDATE public.users
               SET new_user_notice_pending = FALSE,
                   updated_at = NOW()
             WHERE id = :memberId AND new_user_notice_pending
            """.trimIndent(),
            MapSqlParameterSource("memberId", memberId),
        ) == 1

    fun findAuthenticator(memberId: UUID): MemberAuthenticator? =
        jdbc
            .query(
                """
                SELECT member_id, status, epoch, secret_sealed, encryption_key_version,
                       last_accepted_step, enrolled_at, reset_at, created_at, updated_at
                  FROM public.member_authenticators
                 WHERE member_id = :memberId
                """.trimIndent(),
                MapSqlParameterSource("memberId", memberId),
                AUTHENTICATOR_MAPPER,
            ).firstOrNull()

    /**
     * The factor row held `FOR SHARE`, for a sign-in that records the member's revocation epoch (#1239): a reset, bootstrap
     * or replacement of a member who has a row waits until that sign-in has committed, and then ends it.
     */
    fun findAuthenticatorForShare(memberId: UUID): MemberAuthenticator? =
        jdbc
            .query(
                """
                SELECT member_id, status, epoch, secret_sealed, encryption_key_version,
                       last_accepted_step, enrolled_at, reset_at, created_at, updated_at
                  FROM public.member_authenticators
                 WHERE member_id = :memberId
                   FOR SHARE
                """.trimIndent(),
                MapSqlParameterSource("memberId", memberId),
                AUTHENTICATOR_MAPPER,
            ).firstOrNull()

    fun findAuthenticatorForUpdate(memberId: UUID): MemberAuthenticator? =
        jdbc
            .query(
                """
                SELECT member_id, status, epoch, secret_sealed, encryption_key_version,
                       last_accepted_step, enrolled_at, reset_at, created_at, updated_at
                  FROM public.member_authenticators
                 WHERE member_id = :memberId
                   FOR UPDATE
                """.trimIndent(),
                MapSqlParameterSource("memberId", memberId),
                AUTHENTICATOR_MAPPER,
            ).firstOrNull()

    /**
     * Activates a newly enrolled factor atomically, recording [activatingStep] so the enrollment
     * code cannot be replayed. Refuses to overwrite an already-ACTIVE factor (returns null).
     */
    fun activateNewAuthenticator(
        memberId: UUID,
        secretSealed: ByteArray,
        encryptionKeyVersion: Int,
        activatingStep: Long,
        now: Instant,
    ): Int? {
        val ts = Timestamp.from(now)
        val params =
            MapSqlParameterSource()
                .addValue("memberId", memberId)
                .addValue("sealed", secretSealed)
                .addValue("keyVersion", encryptionKeyVersion)
                .addValue("step", activatingStep)
                .addValue("now", ts)
        val updated =
            jdbc.query(
                """
                INSERT INTO public.member_authenticators (
                    member_id, status, epoch, secret_sealed, encryption_key_version,
                    last_accepted_step, enrolled_at, reset_at, created_at, updated_at
                ) VALUES (
                    :memberId, 'ACTIVE', 1, :sealed, :keyVersion,
                    :step, :now, NULL, :now, :now
                )
                ON CONFLICT (member_id) DO UPDATE
                   SET status = 'ACTIVE',
                       secret_sealed = EXCLUDED.secret_sealed,
                       encryption_key_version = EXCLUDED.encryption_key_version,
                       last_accepted_step = EXCLUDED.last_accepted_step,
                       enrolled_at = EXCLUDED.enrolled_at,
                       updated_at = EXCLUDED.updated_at
                 WHERE public.member_authenticators.status = 'INACTIVE'
                RETURNING epoch
                """.trimIndent(),
                params,
            ) { rs, _ -> rs.getInt(1) }
        return updated.firstOrNull()
    }

    /**
     * Atomically replaces an ACTIVE authenticator's sealed seed only if its current `epoch` matches
     * [expectedEpoch], records [activatingStep] on the new factor, and increments `epoch`.
     * Returns the new epoch, or null if the factor is not currently ACTIVE at [expectedEpoch].
     */
    fun replaceActiveAuthenticator(
        memberId: UUID,
        expectedEpoch: Int,
        secretSealed: ByteArray,
        encryptionKeyVersion: Int,
        activatingStep: Long,
        now: Instant,
    ): Int? {
        val ts = Timestamp.from(now)
        val params =
            MapSqlParameterSource()
                .addValue("memberId", memberId)
                .addValue("expectedEpoch", expectedEpoch)
                .addValue("sealed", secretSealed)
                .addValue("keyVersion", encryptionKeyVersion)
                .addValue("step", activatingStep)
                .addValue("now", ts)
        return jdbc
            .query(
                """
                UPDATE public.member_authenticators
                   SET secret_sealed = :sealed,
                       encryption_key_version = :keyVersion,
                       last_accepted_step = :step,
                       epoch = epoch + 1,
                       enrolled_at = :now,
                       updated_at = :now
                 WHERE member_id = :memberId
                   AND status = 'ACTIVE'
                   AND epoch = :expectedEpoch
                RETURNING epoch
                """.trimIndent(),
                params,
            ) { rs, _ -> rs.getInt(1) }
            .firstOrNull()
    }

    /**
     * Monotonic cross-replica replay guard: advances `last_accepted_step` to [step] only when the
     * factor is ACTIVE and [step] is strictly greater than any previously accepted step.
     */
    fun advanceAcceptedStep(
        memberId: UUID,
        step: Long,
        now: Instant,
    ): Boolean {
        val rows =
            jdbc.update(
                """
                UPDATE public.member_authenticators
                   SET last_accepted_step = :step,
                       updated_at = :now
                 WHERE member_id = :memberId
                   AND status = 'ACTIVE'
                   AND (last_accepted_step IS NULL OR last_accepted_step < :step)
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("memberId", memberId)
                    .addValue("step", step)
                    .addValue("now", Timestamp.from(now)),
            )
        return rows == 1
    }

    /**
     * Atomically deactivates any active authenticator (or inserts an INACTIVE row at epoch 1),
     * increments `epoch` on conflict, clears the sealed seed, and returns the resulting epoch.
     */
    fun resetAuthenticator(
        memberId: UUID,
        now: Instant,
    ): Int {
        val ts = Timestamp.from(now)
        return jdbc
            .query(
                """
                INSERT INTO public.member_authenticators (
                    member_id, status, epoch, secret_sealed, encryption_key_version,
                    last_accepted_step, enrolled_at, reset_at, created_at, updated_at
                ) VALUES (
                    :memberId, 'INACTIVE', 1, NULL, NULL,
                    NULL, NULL, :now, :now, :now
                )
                ON CONFLICT (member_id) DO UPDATE
                   SET status = 'INACTIVE',
                       epoch = public.member_authenticators.epoch + 1,
                       secret_sealed = NULL,
                       encryption_key_version = NULL,
                       last_accepted_step = NULL,
                       reset_at = EXCLUDED.reset_at,
                       updated_at = EXCLUDED.updated_at
                RETURNING epoch
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("memberId", memberId)
                    .addValue("now", ts),
            ) { rs, _ -> rs.getInt(1) }
            .single()
    }

    /**
     * Invalidates every open challenge for [memberId] and wipes any pending sealed seed, locking
     * rows in ascending `id` order to match [closeExpiredOldKeySetups] (#1237 r9 D8b).
     */
    fun invalidateOpenChallenges(
        memberId: UUID,
        now: Instant,
    ): Int =
        jdbc.update(
            """
            UPDATE public.member_mfa_challenges
               SET consumed_at = :now,
                   pending_secret_sealed = NULL,
                   pending_encryption_key_version = NULL
             WHERE id IN (
                   SELECT id
                     FROM public.member_mfa_challenges
                    WHERE member_id = :memberId
                      AND consumed_at IS NULL
                    ORDER BY id
                      FOR UPDATE
             )
               AND member_id = :memberId
               AND consumed_at IS NULL
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("memberId", memberId)
                .addValue("now", Timestamp.from(now)),
        )

    /** Revokes every unused, unrevoked enrollment authorization for [memberId]. */
    fun revokeOpenEnrollmentAuthorizations(
        memberId: UUID,
        now: Instant,
    ): Int =
        jdbc.update(
            """
            UPDATE public.member_mfa_enrollment_authorizations
               SET revoked_at = :now
             WHERE member_id = :memberId
               AND consumed_at IS NULL
               AND revoked_at IS NULL
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("memberId", memberId)
                .addValue("now", Timestamp.from(now)),
        )

    fun insertEnrollmentAuthorization(
        id: UUID,
        tokenDigest: String,
        memberId: UUID,
        issuedBy: UUID?,
        issuedVia: String,
        createdAt: Instant,
        expiresAt: Instant,
    ) {
        jdbc.update(
            """
            INSERT INTO public.member_mfa_enrollment_authorizations (
                id, token_digest, member_id, issued_by, issued_via, expires_at, created_at
            ) VALUES (
                :id, :tokenDigest, :memberId, :issuedBy, :issuedVia, :expiresAt, :createdAt
            )
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("tokenDigest", tokenDigest)
                .addValue("memberId", memberId)
                .addValue("issuedBy", issuedBy)
                .addValue("issuedVia", issuedVia)
                .addValue("expiresAt", Timestamp.from(expiresAt))
                .addValue("createdAt", Timestamp.from(createdAt)),
        )
    }

    /**
     * Atomically consumes a matching, unexpired, unconsumed, unrevoked enrollment authorization
     * for [memberId]. Returns the consumed row or `null` if invalid/expired/reused/wrong member.
     */
    fun consumeEnrollmentAuthorization(
        memberId: UUID,
        tokenDigest: String,
        now: Instant,
    ): EnrollmentAuthorization? {
        val ts = Timestamp.from(now)
        return jdbc
            .query(
                """
                UPDATE public.member_mfa_enrollment_authorizations
                   SET consumed_at = :now
                 WHERE member_id = :memberId
                   AND token_digest = :tokenDigest
                   AND consumed_at IS NULL
                   AND revoked_at IS NULL
                   AND expires_at > :now
                RETURNING id, member_id, issued_by, issued_via, expires_at, consumed_at, revoked_at, created_at
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("memberId", memberId)
                    .addValue("tokenDigest", tokenDigest)
                    .addValue("now", ts),
                ENROLLMENT_AUTH_MAPPER,
            ).firstOrNull()
    }

    @Suppress("LongParameterList")
    fun insertChallenge(
        id: UUID,
        tokenDigest: String,
        memberId: UUID,
        purpose: MfaChallengePurpose,
        loginMethod: LoginMethod,
        provider: String,
        primaryAuthenticatedAt: Instant,
        returnTo: String,
        handoffId: UUID?,
        pendingSecretSealed: ByteArray?,
        pendingEncryptionKeyVersion: Int?,
        authorizedFactorEpoch: Int?,
        maxAttempts: Int,
        createdAt: Instant,
        expiresAt: Instant,
        providerPin: ProviderPin? = null,
        bindingPin: LoginBindingPin? = null,
        ceremonyId: UUID? = null,
    ) {
        jdbc.update(
            """
            INSERT INTO public.member_mfa_challenges (
                id, token_digest, member_id, purpose, login_method, provider,
                primary_authenticated_at, return_to, handoff_id,
                pending_secret_sealed, pending_encryption_key_version, authorized_factor_epoch,
                failed_attempts, max_attempts, expires_at, created_at,
                provider_id, provider_revision, auth_binding_id, auth_binding_revision, ceremony_id
            ) VALUES (
                :id, :tokenDigest, :memberId, :purpose, :loginMethod, :provider,
                :primaryAt, :returnTo, :handoffId,
                :pendingSealed, :pendingKeyVersion, :authorizedFactorEpoch,
                0, :maxAttempts, :expiresAt, :createdAt,
                :providerId, :providerRevision, :authBindingId, :authBindingRevision, :ceremonyId
            )
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("tokenDigest", tokenDigest)
                .addValue("memberId", memberId)
                .addValue("purpose", purpose.wire)
                .addValue("loginMethod", loginMethod.amr)
                .addValue("provider", provider)
                .addValue("primaryAt", Timestamp.from(primaryAuthenticatedAt))
                .addValue("returnTo", returnTo)
                .addValue("handoffId", handoffId)
                .addValue("pendingSealed", pendingSecretSealed)
                .addValue("pendingKeyVersion", pendingEncryptionKeyVersion)
                .addValue("authorizedFactorEpoch", authorizedFactorEpoch)
                .addValue("maxAttempts", maxAttempts)
                .addValue("expiresAt", Timestamp.from(expiresAt))
                .addValue("createdAt", Timestamp.from(createdAt))
                .addValue("providerId", providerPin?.id)
                .addValue("providerRevision", providerPin?.revision)
                .addValue("authBindingId", bindingPin?.id)
                .addValue("authBindingRevision", bindingPin?.revision)
                .addValue("ceremonyId", ceremonyId, Types.OTHER),
        )
    }

    fun findChallengeByDigest(tokenDigest: String): MfaChallenge? =
        jdbc
            .query(
                """
                SELECT id, member_id, purpose, login_method, provider,
                       primary_authenticated_at, return_to, handoff_id, enrollment_auth_id,
                       pending_secret_sealed, pending_encryption_key_version, authorized_factor_epoch,
                       failed_attempts, max_attempts, expires_at, consumed_at, created_at,
                       provider_id, provider_revision, auth_binding_id, auth_binding_revision, ceremony_id
                  FROM public.member_mfa_challenges
                 WHERE token_digest = :tokenDigest
                """.trimIndent(),
                MapSqlParameterSource("tokenDigest", tokenDigest),
                CHALLENGE_MAPPER,
            ).firstOrNull()

    fun findChallengeForUpdate(tokenDigest: String): MfaChallenge? =
        jdbc
            .query(
                """
                SELECT id, member_id, purpose, login_method, provider,
                       primary_authenticated_at, return_to, handoff_id, enrollment_auth_id,
                       pending_secret_sealed, pending_encryption_key_version, authorized_factor_epoch,
                       failed_attempts, max_attempts, expires_at, consumed_at, created_at,
                       provider_id, provider_revision, auth_binding_id, auth_binding_revision, ceremony_id
                  FROM public.member_mfa_challenges
                 WHERE token_digest = :tokenDigest
                   FOR UPDATE
                """.trimIndent(),
                MapSqlParameterSource("tokenDigest", tokenDigest),
                CHALLENGE_MAPPER,
            ).firstOrNull()

    fun bindPendingEnrollmentSeed(
        challengeId: UUID,
        enrollmentAuthId: UUID,
        pendingSecretSealed: ByteArray,
        pendingEncryptionKeyVersion: Int,
        newExpiresAt: Instant,
    ): Boolean =
        jdbc.update(
            """
            UPDATE public.member_mfa_challenges
               SET enrollment_auth_id = :authId,
                   pending_secret_sealed = :sealed,
                   pending_encryption_key_version = :keyVersion,
                   expires_at = :expiresAt
             WHERE id = :id
               AND consumed_at IS NULL
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", challengeId)
                .addValue("authId", enrollmentAuthId)
                .addValue("sealed", pendingSecretSealed)
                .addValue("keyVersion", pendingEncryptionKeyVersion)
                .addValue("expiresAt", Timestamp.from(newExpiresAt)),
        ) == 1

    /** Atomically increments `failed_attempts` and returns the new attempt count. */
    fun incrementChallengeFailures(challengeId: UUID): Int =
        jdbc
            .query(
                """
                UPDATE public.member_mfa_challenges
                   SET failed_attempts = failed_attempts + 1
                 WHERE id = :id
                   AND consumed_at IS NULL
                RETURNING failed_attempts
                """.trimIndent(),
                MapSqlParameterSource("id", challengeId),
            ) { rs, _ -> rs.getInt(1) }
            .firstOrNull() ?: Int.MAX_VALUE

    /** Atomically consumes the challenge and wipes any pending sealed seed. */
    fun consumeChallenge(
        challengeId: UUID,
        now: Instant,
    ): Boolean =
        jdbc.update(
            """
            UPDATE public.member_mfa_challenges
               SET consumed_at = :now,
                   pending_secret_sealed = NULL,
                   pending_encryption_key_version = NULL
             WHERE id = :id
               AND consumed_at IS NULL
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", challengeId)
                .addValue("now", Timestamp.from(now)),
        ) == 1

    /**
     * Locks the next active authenticator, in `member_id` order after [afterMemberId] (null = from the
     * start), whose stored key version differs from [currentVersion] — the keyset step of the per-row
     * rewrap walk (#1237 r2 C4). `FOR UPDATE` re-evaluates the `WHERE` on the locked row version, so a
     * row reset or rewrapped meanwhile is not returned. A row another transaction holds is skipped.
     */
    fun lockNextActiveFactorForRewrap(
        currentVersion: Int,
        afterMemberId: UUID?,
    ): MemberAuthenticator? {
        val after = if (afterMemberId == null) "" else "AND member_id > :after"
        return jdbc
            .query(
                """
                SELECT member_id, status, epoch, secret_sealed, encryption_key_version,
                       last_accepted_step, enrolled_at, reset_at, created_at, updated_at
                  FROM public.member_authenticators
                 WHERE status = 'ACTIVE'
                   AND encryption_key_version <> :currentVersion
                   $after
                 ORDER BY member_id
                 LIMIT 1
                   FOR UPDATE SKIP LOCKED
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("currentVersion", currentVersion)
                    .addValue("after", afterMemberId),
                AUTHENTICATOR_MAPPER,
            ).firstOrNull()
    }

    fun updateRewrappedSeed(
        memberId: UUID,
        secretSealed: ByteArray,
        encryptionKeyVersion: Int,
        now: Instant,
    ): Boolean =
        jdbc.update(
            """
            UPDATE public.member_authenticators
               SET secret_sealed = :sealed,
                   encryption_key_version = :keyVersion,
                   updated_at = :now
             WHERE member_id = :memberId
               AND status = 'ACTIVE'
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("memberId", memberId)
                .addValue("sealed", secretSealed)
                .addValue("keyVersion", encryptionKeyVersion)
                .addValue("now", Timestamp.from(now)),
        ) == 1

    /**
     * Closes every setup that is still open on an older key version and ended more than
     * [PENDING_SETUP_CLOCK_SKEW_SECONDS] before [now] (#1237 r8 D2), as [consumeChallenge] does:
     * `consumed_at` is set and the pending seed and its version are cleared. ONE statement; the
     * caller runs it in its own transaction BEFORE the rewrap walk and the count. Returns how many
     * rows it closed.
     *
     * Why this makes a zero count safe without reading any clock (r8 D3). Every completion
     * (`verifyEnrollmentTx`, `verifyReplacementTx`) locks its transaction row FIRST, through
     * [findChallengeForUpdate], and holds that lock until it commits; those two are the only
     * writers of a pending seed into an authenticator. This statement locks the rows it closes
     * (in `id` order, transaction rows only, so the lock order transaction row → authenticator →
     * authorization is never inverted) and WAITS for a row another transaction holds — no
     * `SKIP LOCKED`, no `NOWAIT`. After the wait PostgreSQL re-reads the row and re-checks the
     * conditions, so a setup that completed meanwhile is left alone. Hence, for any setup on an
     * older key, when [countSeedsNeedingRewrap] runs afterwards exactly one of these holds:
     * - the completion committed before it: its authenticator is on the older key and is counted
     *   in `active_remaining` (or the walk, which runs after this step, has rewrapped it);
     * - the completion is still open: its row is unconsumed in committed state and is counted in
     *   `pending_setups`. This statement did not close it, because it would have waited for it;
     * - this statement closed the row first: the completion takes the lock afterwards, re-reads a
     *   consumed row and answers `MissingOrExpired` without writing an authenticator.
     * No case leaves both counts at zero with an older-key authenticator still to come.
     *
     * Fixed schema-qualified identifiers and bound values only; nothing is decrypted, and no
     * authenticator or authorization row is touched.
     */
    fun closeExpiredOldKeySetups(
        currentVersion: Int,
        now: Instant,
    ): Int =
        jdbc.update(
            """
            UPDATE public.member_mfa_challenges
               SET consumed_at = :now,
                   pending_secret_sealed = NULL,
                   pending_encryption_key_version = NULL
             WHERE id IN (
                   SELECT id
                     FROM public.member_mfa_challenges
                    WHERE consumed_at IS NULL
                      AND pending_secret_sealed IS NOT NULL
                      AND pending_encryption_key_version IS NOT NULL
                      AND pending_encryption_key_version <> :currentVersion
                      AND expires_at <= :closeCutoff
                    ORDER BY id
                      FOR UPDATE
             )
               AND consumed_at IS NULL
               AND pending_secret_sealed IS NOT NULL
               AND pending_encryption_key_version IS NOT NULL
               AND pending_encryption_key_version <> :currentVersion
               AND expires_at <= :closeCutoff
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("currentVersion", currentVersion)
                .addValue("closeCutoff", Timestamp.from(now.minusSeconds(PENDING_SETUP_CLOCK_SKEW_SECONDS))),
        )

    /**
     * Returns both key-retirement counts from ONE SQL statement so PostgreSQL reads both tables
     * under a single MVCC snapshot (#1237 r7 D1/D2). An activation transaction moves a pending
     * seed from `member_mfa_challenges` to `member_authenticators` atomically; two separate count
     * statements could miss it between reads and both report zero.
     *
     * `pending_setups` is EVERY unconsumed row carrying a pending seed on an older key version,
     * with no time line (#1237 r8 D1): a setup leaves this count only by completing (its
     * authenticator is then in `active_remaining`) or by being closed under its row lock by
     * [closeExpiredOldKeySetups], which the rewrap run calls first.
     */
    fun countSeedsNeedingRewrap(currentVersion: Int): RewrapCounts =
        jdbc
            .query(
                """
                SELECT
                    (SELECT COUNT(*)
                       FROM public.member_authenticators
                      WHERE status = 'ACTIVE'
                        AND encryption_key_version <> :currentVersion) AS active_remaining,
                    (SELECT COUNT(*)
                       FROM public.member_mfa_challenges
                      WHERE consumed_at IS NULL
                        AND pending_secret_sealed IS NOT NULL
                        AND pending_encryption_key_version IS NOT NULL
                        AND pending_encryption_key_version <> :currentVersion) AS pending_setups
                """.trimIndent(),
                MapSqlParameterSource("currentVersion", currentVersion),
            ) { rs, _ ->
                RewrapCounts(
                    activeRemaining = rs.getInt("active_remaining"),
                    pendingSetups = rs.getInt("pending_setups"),
                )
            }.single()

    /**
     * Bounded purge of expired challenges ONLY (`expires_at <= :cutoff`), retaining consumed
     * replay markers through their original validity window. Uses `FOR UPDATE SKIP LOCKED` so a
     * row held by an in-flight renewal or verification is skipped without waiting (#1237 r9 D8a).
     */
    fun purgeExpiredChallengesBatch(
        cutoff: Instant,
        limit: Int,
    ): Int =
        jdbc.update(
            """
            DELETE FROM public.member_mfa_challenges
             WHERE id IN (
                   SELECT id
                     FROM public.member_mfa_challenges
                    WHERE expires_at <= :cutoff
                    ORDER BY expires_at, id
                    LIMIT :limit
                      FOR UPDATE SKIP LOCKED
             )
               AND expires_at <= :cutoff
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("cutoff", Timestamp.from(cutoff))
                .addValue("limit", limit),
        )

    /**
     * Bounded purge of expired enrollment authorizations ONLY (`expires_at <= :cutoff`) that are
     * no longer referenced by any challenge row, retaining replay state through expiry.
     */
    fun purgeExpiredAuthorizationsBatch(
        cutoff: Instant,
        limit: Int,
    ): Int =
        jdbc.update(
            """
            DELETE FROM public.member_mfa_enrollment_authorizations
             WHERE id IN (
                   SELECT a.id
                     FROM public.member_mfa_enrollment_authorizations a
                    WHERE a.expires_at <= :cutoff
                      AND NOT EXISTS (
                          SELECT 1
                            FROM public.member_mfa_challenges c
                           WHERE c.enrollment_auth_id = a.id
                      )
                    ORDER BY a.expires_at
                    LIMIT :limit
             )
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("cutoff", Timestamp.from(cutoff))
                .addValue("limit", limit),
        )

    /**
     * Eligibility check for `dp-admin mfa-bootstrap --member <uuid>`:
     * true iff the row is an active `human` user who is either a super admin (`is_admin = TRUE`),
     * a member of at least one active workspace, or has a pending invitation to an active workspace.
     */
    fun isEligibleBootstrapMember(memberId: UUID): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1
                  FROM public.users u
                 WHERE u.id = :memberId
                   AND u.kind = 'human'
                   AND u.is_active = TRUE
                   AND (
                       u.is_admin = TRUE
                       OR EXISTS (
                           SELECT 1
                             FROM public.workspace_members wm
                             JOIN public.workspaces w ON w.id = wm.workspace_id
                            WHERE wm.user_id = u.id
                              AND w.deactivated_at IS NULL
                       )
                       OR EXISTS (
                           SELECT 1
                             FROM public.workspace_invitations wi
                             JOIN public.workspaces w ON w.id = wi.workspace_id
                            WHERE wi.email = u.email
                              AND w.deactivated_at IS NULL
                       )
                   )
            )
            """.trimIndent(),
            MapSqlParameterSource("memberId", memberId),
            Boolean::class.java,
        ) == true

    /**
     * Exact case-normalized email lookup for `dp-admin mfa-bootstrap --bootstrap-admin`.
     * Returns all matching rows so the caller can refuse absent, ambiguous, non-human, inactive,
     * or non-admin matches without ever creating or elevating a user.
     */
    fun findUsersByNormalizedEmail(normalizedEmail: String): List<BootstrapCandidate> =
        jdbc.query(
            """
            SELECT id, email, kind, is_active, is_admin
              FROM public.users
             WHERE LOWER(email) = :email
            """.trimIndent(),
            MapSqlParameterSource("email", normalizedEmail),
        ) { rs, _ ->
            BootstrapCandidate(
                id = rs.getObject("id", UUID::class.java),
                email = rs.getString("email"),
                kind = UserKind.fromWire(rs.getString("kind")),
                isActive = rs.getBoolean("is_active"),
                isAdmin = rs.getBoolean("is_admin"),
            )
        }

    data class RewrapCounts(
        val activeRemaining: Int,
        val pendingSetups: Int,
    )

    data class BootstrapCandidate(
        val id: UUID,
        val email: String,
        val kind: UserKind,
        val isActive: Boolean,
        val isAdmin: Boolean,
    ) {
        val isHuman: Boolean get() = kind == UserKind.HUMAN
    }

    companion object {
        /**
         * How long after a setup's `expires_at` the rewrap run waits before
         * [closeExpiredOldKeySetups] closes it, so a replica whose clock trails the operator's is
         * not cut off mid-setup (#1237 r8 D4). Safety of a zero count does NOT rest on this value:
         * the close takes the row lock a completion holds, and the count reads no clock.
         */
        const val PENDING_SETUP_CLOCK_SKEW_SECONDS = 60L

        private val AUTHORITY_MAPPER =
            RowMapper<LiveSessionAuthority> { rs, _ ->
                LiveSessionAuthority(
                    userId = rs.getObject("id", UUID::class.java),
                    isActive = rs.getBoolean("is_active"),
                    isAdmin = rs.getBoolean("is_admin"),
                    kind = UserKind.fromWire(rs.getString("kind")),
                    factorStatus = rs.getString("factor_status")?.let(MfaFactorStatus::fromWire),
                    factorEpoch = rs.getObject("factor_epoch")?.let { (it as Number).toInt() },
                    holdsDirectoryLogin = rs.getBoolean("directory_login"),
                    holdsSignIn = rs.getBoolean("sign_in_live"),
                    factorEverReset = rs.getBoolean("factor_ever_reset"),
                )
            }

        private val AUTHENTICATOR_MAPPER =
            RowMapper<MemberAuthenticator> { rs, _ ->
                MemberAuthenticator(
                    memberId = rs.getObject("member_id", UUID::class.java),
                    status = MfaFactorStatus.fromWire(rs.getString("status")),
                    epoch = rs.getInt("epoch"),
                    secretSealed = rs.getBytes("secret_sealed"),
                    encryptionKeyVersion = rs.getObject("encryption_key_version")?.let { (it as Number).toInt() },
                    lastAcceptedStep = rs.getObject("last_accepted_step")?.let { (it as Number).toLong() },
                    enrolledAt = rs.getTimestamp("enrolled_at")?.toInstant(),
                    resetAt = rs.getTimestamp("reset_at")?.toInstant(),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    updatedAt = rs.getTimestamp("updated_at").toInstant(),
                )
            }

        private val ENROLLMENT_AUTH_MAPPER =
            RowMapper<EnrollmentAuthorization> { rs, _ ->
                EnrollmentAuthorization(
                    id = rs.getObject("id", UUID::class.java),
                    memberId = rs.getObject("member_id", UUID::class.java),
                    issuedBy = rs.getObject("issued_by", UUID::class.java),
                    issuedVia = rs.getString("issued_via"),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                    consumedAt = rs.getTimestamp("consumed_at")?.toInstant(),
                    revokedAt = rs.getTimestamp("revoked_at")?.toInstant(),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                )
            }

        private val CHALLENGE_MAPPER =
            RowMapper<MfaChallenge> { rs: ResultSet, _ ->
                MfaChallenge(
                    id = rs.getObject("id", UUID::class.java),
                    memberId = rs.getObject("member_id", UUID::class.java),
                    purpose = MfaChallengePurpose.fromWire(rs.getString("purpose")),
                    loginMethod = LoginMethod.fromAmr(rs.getString("login_method")) ?: LoginMethod.PWD,
                    provider = rs.getString("provider"),
                    primaryAuthenticatedAt = rs.getTimestamp("primary_authenticated_at").toInstant(),
                    returnTo = rs.getString("return_to"),
                    handoffId = rs.getObject("handoff_id", UUID::class.java),
                    enrollmentAuthId = rs.getObject("enrollment_auth_id", UUID::class.java),
                    pendingSecretSealed = rs.getBytes("pending_secret_sealed"),
                    pendingEncryptionKeyVersion = rs.getObject("pending_encryption_key_version")?.let { (it as Number).toInt() },
                    authorizedFactorEpoch = rs.getObject("authorized_factor_epoch")?.let { (it as Number).toInt() },
                    failedAttempts = rs.getInt("failed_attempts"),
                    maxAttempts = rs.getInt("max_attempts"),
                    expiresAt = rs.getTimestamp("expires_at").toInstant(),
                    consumedAt = rs.getTimestamp("consumed_at")?.toInstant(),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    providerPin =
                        ProviderPin.of(rs.getObject("provider_id", UUID::class.java), rs.getObject("provider_revision") as Number?),
                    bindingPin =
                        LoginBindingPin.of(
                            rs.getObject("auth_binding_id", UUID::class.java),
                            rs.getObject("auth_binding_revision") as Number?,
                        ),
                    ceremonyId = rs.getObject("ceremony_id", UUID::class.java),
                )
            }
    }
}
