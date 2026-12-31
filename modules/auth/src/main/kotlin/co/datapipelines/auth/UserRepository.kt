package co.datapipelines.auth

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * The `users` fields the local login path needs (auth.md §5A, metadata-db §4.1),
 * including the Argon2id [passwordHash] — deliberately NOT part of [User], so the
 * secret exists only between this query and the `SecretHasher.verify` call.
 */
data class LocalCredential(
    val userId: UUID,
    val passwordHash: String,
    val failedLoginCount: Int,
    val lockedUntil: Instant?,
)

/** Post-update state of one failed local-login attempt (auth.md §5A.3). */
data class LocalLoginFailure(
    val failedLoginCount: Int,
    val lockedUntil: Instant?,
)

/**
 * `users` persistence (metadata-db §4.1) via `NamedParameterJdbcTemplate` — no JPA
 * (auth.md §12.3). Every UPDATE sets `updated_at = NOW()` in its own SET clause
 * (metadata-db §2: "an UPDATE that forgets updated_at is a bug in the repository").
 *
 * Email is stored and matched **lowercase** (auth.md §4.2). Normalization is the
 * caller's contract ([UserService]); this repository additionally lowercases on the
 * lookup path so a stray mixed-case argument cannot miss an existing row.
 */
@Suppress("TooManyFunctions")
class UserRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun findByEmail(email: String): User? =
        jdbc
            .query(
                "SELECT * FROM users WHERE email = :email",
                MapSqlParameterSource("email", email.trim().lowercase()),
                ::map,
            ).firstOrNull()

    /**
     * The active System human that the shared login directory maps [normalizedEmail] to, or null (#1337 D6). The person is
     * resolved through `public.auth_identities`, never by stored spelling alone: the identity must be ACTIVE on the System
     * side with `normalized_email = users.email`, the predicate session use and sign-in completion check. A disputed legacy
     * person has no identity and is never chosen. Inside a transaction the identity and then the account are held
     * `FOR SHARE` (the order every directory writer locks them), so a disable in flight is waited for and read as committed.
     */
    fun findDirectoryHumanForShare(normalizedEmail: String): User? {
        val owner =
            jdbc
                .queryForList(
                    """
                    SELECT local_account_id
                      FROM public.auth_identities
                     WHERE normalized_email = :email
                       AND side = 'system'
                       AND state = 'ACTIVE'
                       FOR SHARE
                    """.trimIndent(),
                    MapSqlParameterSource("email", normalizedEmail),
                    UUID::class.java,
                ).singleOrNull() ?: return null
        return jdbc
            .query(
                """
                SELECT *
                  FROM public.users
                 WHERE id = :id
                   AND email = :email
                   AND kind = 'human'
                   AND is_active
                   FOR SHARE
                """.trimIndent(),
                MapSqlParameterSource(mapOf("id" to owner, "email" to normalizedEmail)),
                ::map,
            ).firstOrNull()
    }

    /**
     * The account a PREVIOUS boot seeded the first admin credential onto (075 §G, auth.md
     * §5A.2): the one row [UserService.provisionBootstrapActor] creates, found by its
     * `provider` placeholder. Ordered by creation so a database that somehow holds two
     * returns the original, and the mismatch message names the account that actually works.
     *
     * Why this query exists: seeding is idempotent BY DESIGN — it fires only when the
     * configured `bootstrap-admin-email` has no row — so changing the variable later is
     * carried by the container and never reaches the database. Without this read, the
     * deployment silently runs a login nobody has been told about (the owner's stack, found
     * 2026-09-05: the environment said one address, `users` held `demo-admin@demo.local`).
     */
    fun findSeededBootstrapActor(): User? =
        jdbc
            .query(
                "SELECT * FROM users WHERE provider = :provider ORDER BY created_at",
                MapSqlParameterSource("provider", UserService.BOOTSTRAP_PROVIDER),
                ::map,
            ).firstOrNull { UserService.isPlaceholderLogin(it.provider, it.providerSubject, it.email) }

    fun findById(id: UUID): User? =
        jdbc
            .query(
                "SELECT * FROM users WHERE id = :id",
                MapSqlParameterSource("id", id),
                ::map,
            ).firstOrNull()

    fun findByIdForUpdate(id: UUID): User? =
        jdbc
            .query(
                "SELECT * FROM users WHERE id = :id FOR UPDATE",
                MapSqlParameterSource("id", id),
                ::map,
            ).firstOrNull()

    /** Just the liveness flag — the hot per-request read (metadata-db §4.1 note). */
    fun isActive(id: UUID): Boolean? =
        jdbc
            .query(
                "SELECT is_active FROM users WHERE id = :id",
                MapSqlParameterSource("id", id),
            ) { rs, _ -> rs.getBoolean("is_active") }
            .firstOrNull()

    /** Count of active human super admins who have a local password credential (#1293 last-viable-admin check). */
    fun countActiveLocalAdmins(): Long =
        requireNotNull(
            jdbc.queryForObject(
                """
                SELECT count(*)
                  FROM public.users
                 WHERE kind = 'human'
                   AND is_active = TRUE
                   AND is_admin = TRUE
                   AND password_hash IS NOT NULL
                """.trimIndent(),
                emptyMap<String, Any>(),
                Long::class.java,
            ),
        )

    /**
     * The one INSERT into `users` ([UserService]'s create path). [kind] is what the row IS (V34):
     * a person, a key's identity, or the System actor — decided by the caller, never defaulted
     * past a person, so a service or system row cannot be created by forgetting to say so.
     * Only a fresh social sign-in sets [newUserNoticePending].
     */
    @Suppress("LongParameterList") // one row, spelled out
    fun insert(
        email: String,
        displayName: String,
        profilePictureUrl: String?,
        provider: String,
        providerSubject: String,
        isAdmin: Boolean,
        kind: UserKind = UserKind.HUMAN,
        newUserNoticePending: Boolean = false,
        id: UUID? = null,
        authIdentityId: UUID? = null,
        authIdentitySide: String? = null,
    ): User =
        requireNotNull(
            insertUser(
                NewUser(
                    email = email,
                    displayName = displayName,
                    profilePictureUrl = profilePictureUrl,
                    provider = provider,
                    providerSubject = providerSubject,
                    isAdmin = isAdmin,
                    kind = kind,
                    newUserNoticePending = newUserNoticePending,
                    id = id,
                    authIdentityId = authIdentityId,
                    authIdentitySide = authIdentitySide,
                ),
                ignoreEmailConflict = false,
            ),
        )

    /** An email race returns no row and leaves the caller's transaction usable. Other unique violations still propagate. */
    @Suppress("LongParameterList")
    fun insertFirstLogin(
        email: String,
        displayName: String,
        profilePictureUrl: String?,
        provider: String,
        providerSubject: String,
        isAdmin: Boolean,
        id: UUID? = null,
        authIdentityId: UUID? = null,
        authIdentitySide: String? = null,
    ): User? =
        insertUser(
            NewUser(
                email = email,
                displayName = displayName,
                profilePictureUrl = profilePictureUrl,
                provider = provider,
                providerSubject = providerSubject,
                isAdmin = isAdmin,
                kind = UserKind.HUMAN,
                newUserNoticePending = true,
                id = id,
                authIdentityId = authIdentityId,
                authIdentitySide = authIdentitySide,
            ),
            ignoreEmailConflict = true,
        )

    private data class NewUser(
        val email: String,
        val displayName: String,
        val profilePictureUrl: String?,
        val provider: String,
        val providerSubject: String,
        val isAdmin: Boolean,
        val kind: UserKind,
        val newUserNoticePending: Boolean,
        val id: UUID? = null,
        val authIdentityId: UUID? = null,
        val authIdentitySide: String? = null,
    )

    private fun insertUser(
        user: NewUser,
        ignoreEmailConflict: Boolean,
    ): User? {
        val params =
            MapSqlParameterSource()
                .addValue("email", user.email.trim().lowercase())
                .addValue("display_name", user.displayName)
                .addValue("profile_picture_url", user.profilePictureUrl)
                .addValue("provider", user.provider)
                .addValue("provider_subject", user.providerSubject)
                .addValue("is_admin", user.isAdmin)
                .addValue("kind", user.kind.wire)
                .addValue("newUserNoticePending", user.newUserNoticePending)
                .addValue("auth_identity_id", user.authIdentityId)
                .addValue("auth_identity_side", user.authIdentitySide)
        val conflictClause = if (ignoreEmailConflict) "ON CONFLICT (email) DO NOTHING" else ""
        val sql =
            if (user.id != null) {
                params.addValue("id", user.id)
                """
                INSERT INTO public.users (
                    id, email, display_name, profile_picture_url, provider, provider_subject, is_admin, kind,
                    new_user_notice_pending, auth_identity_id, auth_identity_side
                )
                VALUES (
                    :id, :email, :display_name, :profile_picture_url, :provider, :provider_subject, :is_admin, :kind,
                    :newUserNoticePending, :auth_identity_id, :auth_identity_side
                )
                $conflictClause
                RETURNING *
                """.trimIndent()
            } else {
                """
                INSERT INTO public.users (
                    email, display_name, profile_picture_url, provider, provider_subject, is_admin, kind,
                    new_user_notice_pending, auth_identity_id, auth_identity_side
                )
                VALUES (
                    :email, :display_name, :profile_picture_url, :provider, :provider_subject, :is_admin, :kind,
                    :newUserNoticePending, :auth_identity_id, :auth_identity_side
                )
                $conflictClause
                RETURNING *
                """.trimIndent()
            }
        return jdbc.query(sql, params, ::map).firstOrNull()
    }

    /** Refreshes display profile on a returning verified credential without changing canonical email or provider link. */
    fun updateDisplayProfile(
        id: UUID,
        displayName: String?,
        profilePictureUrl: String?,
    ) {
        jdbc.update(
            """
            UPDATE users
               SET display_name = :display_name,
                   profile_picture_url = :profile_picture_url,
                   updated_at = NOW()
             WHERE id = :id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("display_name", displayName)
                .addValue("profile_picture_url", profilePictureUrl),
        )
    }

    /**
     * Links an existing account to a (possibly new) OIDC identity on re-login (§4.2).
     *
     * [displayName] refreshes on every login from the ID token's `name` claim — the
     * long-standing behavior, owner-ratified 2026-08-28 (021 Deviation 3): no profile-edit
     * feature exists, so there is no user-chosen name to protect; the §6.1 bootstrap
     * placeholder is replaced by this same refresh at the first real sign-in.
     */
    fun updateIdentity(
        id: UUID,
        displayName: String?,
        profilePictureUrl: String?,
        provider: String,
        providerSubject: String,
    ) {
        jdbc.update(
            """
            UPDATE users
               SET display_name = :display_name,
                   profile_picture_url = :profile_picture_url,
                   provider = :provider,
                   provider_subject = :provider_subject,
                   updated_at = NOW()
             WHERE id = :id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("display_name", displayName)
                .addValue("profile_picture_url", profilePictureUrl)
                .addValue("provider", provider)
                .addValue("provider_subject", providerSubject),
        )
    }

    /**
     * Idempotently grants admin (§4.4 / §10.1). Returns true if it flipped. A `human` row only —
     * in SQL as well as in the service (#215 A3): an identity made super admin would make its key
     * one, and a key is never a super admin (B1).
     */
    fun grantAdmin(id: UUID): Boolean =
        jdbc.update(
            "UPDATE users SET is_admin = TRUE, updated_at = NOW() WHERE id = :id AND is_admin = FALSE AND kind = 'human'",
            MapSqlParameterSource("id", id),
        ) > 0

    /**
     * Idempotently revokes admin (§10.1 `auth.user.admin_revoked`). Returns true if it
     * flipped. Once revoked, the §4.4 bootstrap path never re-grants — that path fires
     * only at row creation.
     */
    fun revokeAdmin(id: UUID): Boolean =
        jdbc.update(
            "UPDATE users SET is_admin = FALSE, updated_at = NOW() WHERE id = :id AND is_admin = TRUE",
            MapSqlParameterSource("id", id),
        ) > 0

    /**
     * Resets a user's identity to the bootstrap placeholder (#187, §4.2): `provider =
     * 'bootstrap'`, `provider_subject` = the row's own (already normalized) email — exactly
     * the shape [UserService.provisionBootstrapActor] seeds, so the next OIDC sign-in with
     * that email claims the row through §4.2's link step. Returns true on a real transition
     * (a row already on the placeholder is not an event — §10.1). Nothing else on the row
     * changes: not liveness, not the admin flag, not the local credential.
     */
    fun resetIdentityToBootstrap(id: UUID): Boolean =
        jdbc.update(
            """
            UPDATE users
               SET provider = :provider,
                   provider_subject = email,
                   updated_at = NOW()
             WHERE id = :id
               AND kind = 'human'
               AND (provider <> :provider OR provider_subject <> email)
            """.trimIndent(),
            MapSqlParameterSource().addValue("id", id).addValue("provider", UserService.BOOTSTRAP_PROVIDER),
        ) > 0

    /**
     * Activates / deactivates a user (§4.2, §10.1). Returns true if the flag changed,
     * so the caller only audits and invalidates on a real transition.
     */
    fun setActive(
        id: UUID,
        active: Boolean,
    ): Boolean =
        jdbc.update(
            "UPDATE users SET is_active = :active, updated_at = NOW() WHERE id = :id AND is_active <> :active",
            MapSqlParameterSource().addValue("id", id).addValue("active", active),
        ) > 0

    /**
     * User-administration search (§7.6 `user.manage`). Case-insensitive substring match over
     * email and display name; a blank [query] lists every PERSON — `human` rows only (#215 A3: a
     * key identity and the System actor are managed through their key, or not at all). Paged by
     * [offset]/[limit] with a stable ordering so pages do not overlap.
     *
     * The term's own `%` and `_` are matched LITERALLY: the trimmed, lowercased term is escaped
     * ([escapeLike]) and both LIKEs carry an explicit `ESCAPE '\'` (the house form), so a search
     * for `100%` finds `100%` instead of scanning every row. The term stays a bound parameter.
     */
    fun search(
        query: String,
        offset: Int,
        limit: Int,
    ): List<User> {
        val term = query.trim().lowercase()
        return jdbc.query(
            """
            SELECT * FROM users
             WHERE kind = 'human'
               AND (:term = ''
                    OR LOWER(email) LIKE :pattern ESCAPE '\'
                    OR LOWER(display_name) LIKE :pattern ESCAPE '\')
             ORDER BY email
             OFFSET :offset LIMIT :limit
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("term", term)
                .addValue("pattern", "%${escapeLike(term)}%")
                .addValue("offset", offset)
                .addValue("limit", limit),
            ::map,
        )
    }

    /**
     * Escapes `\`, `%` and `_` so a search term is matched **literally** by
     * `LIKE … ESCAPE '\'` — the house form (TemplateRepository carries the same private
     * helper; #504b consolidates the copies). Without it a `q` of `%`
     * matches every row and a `q` of `_` matches every row with at least one character — a
     * search box that silently becomes a wildcard scan. The backslash is escaped FIRST so the
     * escapes introduced for `%`/`_` are not doubled.
     */
    private fun escapeLike(term: String): String =
        term
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")

    /**
     * The local-login credential fields (auth.md §5A, metadata-db §4.1) — the ONLY
     * read path that surfaces `password_hash`, kept off [User] so the secret cannot
     * leak through a serialized principal. Returns null when no such row exists OR
     * the account is OIDC-only (`password_hash IS NULL`): the login service collapses
     * both to the same "bad credentials" outcome, so the two are indistinguishable
     * to a caller (and to an attacker probing for valid emails).
     *
     * #1337 r3 D1: a person whose legacy address is disputed has no directory reference, and PostgreSQL refuses every
     * update of that row until the repair. Such a row reads as no credential, so the login is refused generically
     * before any write to it.
     */
    fun findLocalCredential(email: String): LocalCredential? =
        jdbc
            .query(
                """
                SELECT id, password_hash, failed_login_count, locked_until
                  FROM users
                 WHERE email = :email AND password_hash IS NOT NULL AND kind = 'human' AND auth_identity_id IS NOT NULL
                """.trimIndent(),
                MapSqlParameterSource("email", email.trim().lowercase()),
            ) { rs, _ ->
                LocalCredential(
                    userId = rs.getObject("id", UUID::class.java),
                    passwordHash = rs.getString("password_hash"),
                    failedLoginCount = rs.getInt("failed_login_count"),
                    lockedUntil = rs.getTimestamp("locked_until")?.toInstant(),
                )
            }.firstOrNull()

    /**
     * Sets (or replaces) the local password: stores the Argon2id [hash], stamps
     * `password_changed_at`, sets `must_change_password` per [mustChange] (TRUE for
     * every seed and admin reset — the credential was chosen by someone other than
     * its user), and clears any lockout so the new credential is immediately usable.
     */
    fun setPassword(
        id: UUID,
        hash: String,
        mustChange: Boolean,
    ) {
        jdbc.update(
            """
            UPDATE users
               SET password_hash = :hash,
                   password_changed_at = NOW(),
                   must_change_password = :must_change,
                   failed_login_count = 0,
                   locked_until = NULL,
                   updated_at = NOW()
             WHERE id = :id
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", id)
                .addValue("hash", hash)
                .addValue("must_change", mustChange),
        )
    }

    /**
     * Removes local access (auth.md §5A): the account becomes OIDC-only again.
     * Returns true only on a real transition (a hash was present), so the caller
     * audits what changed, not every click (§10.1).
     */
    fun clearPassword(id: UUID): Boolean =
        jdbc.update(
            """
            UPDATE users
               SET password_hash = NULL,
                   password_changed_at = NULL,
                   must_change_password = FALSE,
                   failed_login_count = 0,
                   locked_until = NULL,
                   updated_at = NOW()
             WHERE id = :id AND password_hash IS NOT NULL
            """.trimIndent(),
            MapSqlParameterSource("id", id),
        ) > 0

    /** Successful local login: clears the lockout counters and stamps last_login_at. */
    fun recordLocalLoginSuccess(id: UUID) {
        jdbc.update(
            """
            UPDATE users
               SET failed_login_count = 0,
                   locked_until = NULL,
                   last_login_at = NOW(),
                   updated_at = NOW()
             WHERE id = :id
            """.trimIndent(),
            MapSqlParameterSource("id", id),
        )
    }

    /**
     * One failed local-login attempt (auth.md §5A.3), atomically: increments
     * `failed_login_count` and, when the count reaches [maxFailures], sets
     * `locked_until` [lockMinutes] into the future. Atomic in a single
     * UPDATE...RETURNING so concurrent sprays cannot lose increments and slide
     * under the lockout threshold.
     *
     * An EXPIRED lock resets the count to 1 (the attempt happening now): the lock
     * did its time, so the account gets a fresh [maxFailures] budget instead of
     * re-locking on the very next mistake forever.
     */
    fun recordLocalLoginFailure(
        id: UUID,
        maxFailures: Int,
        lockMinutes: Long,
    ): LocalLoginFailure =
        jdbc
            .query(
                """
                UPDATE users
                   SET failed_login_count = CASE
                           WHEN locked_until IS NOT NULL AND locked_until <= NOW() THEN 1
                           ELSE failed_login_count + 1 END,
                       locked_until = CASE
                           WHEN (CASE
                               WHEN locked_until IS NOT NULL AND locked_until <= NOW() THEN 1
                               ELSE failed_login_count + 1 END) >= :max_failures
                           THEN NOW() + (:lock_minutes * INTERVAL '1 minute')
                           ELSE NULL END,
                       updated_at = NOW()
                 WHERE id = :id
                RETURNING failed_login_count, locked_until
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("id", id)
                    .addValue("max_failures", maxFailures)
                    .addValue("lock_minutes", lockMinutes),
            ) { rs, _ ->
                LocalLoginFailure(
                    failedLoginCount = rs.getInt("failed_login_count"),
                    lockedUntil = rs.getTimestamp("locked_until")?.toInstant(),
                )
            }.first()

    /** Admin unlock (auth.md §5A.3). Returns true only when something was locked/failed. */
    fun clearLockout(id: UUID): Boolean =
        jdbc.update(
            """
            UPDATE users
               SET failed_login_count = 0, locked_until = NULL, updated_at = NOW()
             WHERE id = :id AND (failed_login_count > 0 OR locked_until IS NOT NULL)
            """.trimIndent(),
            MapSqlParameterSource("id", id),
        ) > 0

    fun updateLastLogin(id: UUID) {
        jdbc.update(
            "UPDATE users SET last_login_at = NOW(), updated_at = NOW() WHERE id = :id",
            MapSqlParameterSource("id", id),
        )
    }

    /**
     * Sets the stored theme preference (metadata-db §4.1, ui-screens §4.11).
     * `null` clears it back to "follow the deployment default".
     */
    fun setThemePreference(
        id: UUID,
        theme: String?,
    ) {
        jdbc.update(
            "UPDATE users SET theme_preference = :theme, updated_at = NOW() WHERE id = :id",
            MapSqlParameterSource().addValue("id", id).addValue("theme", theme),
        )
    }

    private fun map(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") rowNum: Int,
    ): User =
        User(
            id = rs.getObject("id", UUID::class.java),
            email = rs.getString("email"),
            displayName = rs.getString("display_name"),
            profilePictureUrl = rs.getString("profile_picture_url"),
            provider = rs.getString("provider"),
            providerSubject = rs.getString("provider_subject"),
            isActive = rs.getBoolean("is_active"),
            isAdmin = rs.getBoolean("is_admin"),
            createdAt = rs.getTimestamp("created_at").toInstant(),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
            lastLoginAt = rs.getTimestamp("last_login_at")?.toInstant(),
            themePreference = rs.getString("theme_preference"),
            mustChangePassword = rs.getBoolean("must_change_password"),
            hasLocalPassword = rs.getString("password_hash") != null,
            lockedUntil = rs.getTimestamp("locked_until")?.toInstant(),
            kind = UserKind.fromWire(rs.getString("kind")),
        )
}
