package co.datapipelines.auth.oauth

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** What an authorization request is for. The two never substitute for each other, at issue or at redemption. */
enum class OauthPurpose(
    val wire: String,
) {
    ORDINARY("ordinary"),
    SYSTEM_DELEGATION_PICKUP("system_delegation_pickup"),
    ;

    companion object {
        fun fromWire(value: String): OauthPurpose =
            requireNotNull(entries.singleOrNull { it.wire == value }) { "Unsupported OAuth purpose: $value" }
    }
}

/**
 * The member, the sign-in and what that sign-in proved, which an attempt, a code, a family and a grant carry (#1239). The
 * account is copied from the sign-in's record and never recomputed: [factorEpoch] for a verified authenticator (>= 1), or
 * [revocationEpoch] where none was verified because MFA is not required (#1417, >= 0). Exactly one is set, and neither is
 * ever read as the other.
 */
data class SignInPin(
    val memberId: UUID,
    val ceremonyId: UUID,
    val factorEpoch: Int?,
    val revocationEpoch: Int?,
) {
    /** A sign-in that verified an authenticator at [factorEpoch]. */
    constructor(memberId: UUID, ceremonyId: UUID, factorEpoch: Int) : this(memberId, ceremonyId, factorEpoch, null)

    init {
        require(SignInAccount.isValid(factorEpoch, revocationEpoch)) { "A sign-in proved exactly one of a factor or a revocation epoch" }
    }

    companion object {
        /** The pin a row stores in `factor_epoch` and `revocation_epoch` beside [member] and [ceremony]. */
        fun read(
            rs: ResultSet,
            member: String,
            ceremony: String,
        ): SignInPin =
            SignInPin(
                rs.getObject(member, UUID::class.java),
                rs.getObject(ceremony, UUID::class.java),
                SignInAccount.factorEpoch(rs),
                SignInAccount.revocationEpoch(rs),
            )
    }
}

/** The two columns every V81 row that pins a human sign-in stores its account in (#1239). */
object SignInAccount {
    /** Exactly one is set: a verified factor epoch of at least 1, or a revocation epoch of at least 0. */
    fun isValid(
        factorEpoch: Int?,
        revocationEpoch: Int?,
    ): Boolean =
        (factorEpoch == null) != (revocationEpoch == null) &&
            (factorEpoch == null || factorEpoch >= 1) &&
            (revocationEpoch == null || revocationEpoch >= 0)

    fun factorEpoch(rs: ResultSet): Int? = rs.getObject("factor_epoch", Int::class.javaObjectType)

    fun revocationEpoch(rs: ResultSet): Int? = rs.getObject("revocation_epoch", Int::class.javaObjectType)
}

/** What a pickup attempt is bound to beside its request: the member's sign-in and the public selectors it asked for. */
class PickupBinding(
    val signIn: SignInPin,
    val selectorsJson: String,
)

/** The verified request an attempt carries through the login. [toString] keeps the sealed state out of logs. */
@Suppress("LongParameterList") // one stored row, read whole
class NewSystemAttempt(
    val id: UUID,
    val purpose: OauthPurpose,
    val locatorDigest: ByteArray,
    val clientId: UUID,
    val clientIncarnation: Long,
    val resource: String,
    val redirectUri: String,
    val origin: String?,
    val stateSealed: ByteArray,
    val encryptionKeyVersion: Int,
    val codeChallenge: String,
    val providerId: UUID,
    val entryId: UUID,
    val workspaceId: UUID?,
    val pinsJson: String,
    val authorizationEpoch: Long,
    val createdAt: Instant,
    val expiresAt: Instant,
    /** A pickup is bound to the live sign-in that asks for it from its first moment; an ordinary attempt waits for one. */
    val pickup: PickupBinding? = null,
) {
    init {
        require((purpose == OauthPurpose.SYSTEM_DELEGATION_PICKUP) == (pickup != null)) { "Only a pickup names a confirmation" }
    }

    override fun toString(): String = "NewSystemAttempt(id=$id, purpose=${purpose.wire}, client=$clientId)"
}

/** One stored attempt. [pending] already compares the expiry on the primary's clock. */
@Suppress("LongParameterList") // one stored row, read whole
class SystemAttempt(
    val id: UUID,
    val purpose: OauthPurpose,
    val clientId: UUID,
    val clientIncarnation: Long,
    val resource: String,
    val redirectUri: String,
    val origin: String?,
    val stateSealed: ByteArray,
    val codeChallenge: String,
    val providerId: UUID,
    val entryId: UUID,
    val workspaceId: UUID?,
    val pinsJson: String,
    val signIn: SignInPin?,
    val authorizationEpoch: Long,
    val pending: Boolean,
) {
    override fun toString(): String = "SystemAttempt(id=$id, purpose=${purpose.wire}, client=$clientId, pending=$pending)"
}

/**
 * The System authorization attempts on primary (#1239 §A.1, V81). An attempt is found only by the digest of the locator its
 * browser holds, and it carries a member only after that same login completed its MFA.
 */
class SystemAttemptRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** The primary's clock: the only source of an issuance or expiry instant. */
    fun primaryNow(): Instant =
        requireNotNull(
            jdbc.queryForObject("SELECT pg_catalog.clock_timestamp()", emptyMap<String, Any>(), OffsetDateTime::class.java),
        ) { "the primary has a clock" }.toInstant()

    fun insert(attempt: NewSystemAttempt) {
        jdbc.update(
            """
            INSERT INTO public.oauth_attempts (
                id, purpose, locator_digest, client_id, client_incarnation, resource, redirect_uri, origin, state_sealed,
                encryption_key_version, code_challenge, provider_id, entry_id, workspace_id, pins_json,
                selectors_json, member_id, ceremony_id, factor_epoch, revocation_epoch, authorization_epoch, created_at, expires_at)
            VALUES (
                :id, :purpose, :locator, :client, :incarnation, :resource, :redirect, :origin, :stateSealed,
                :keyVersion, :challenge, :provider, :entry, :workspace, CAST(:pins AS jsonb),
                CAST(:selectors AS jsonb), :member, :ceremony, :epoch, :revocationEpoch, :authorizationEpoch, :createdAt, :expiresAt)
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("id", attempt.id)
                .addValue("purpose", attempt.purpose.wire)
                .addValue("locator", attempt.locatorDigest)
                .addValue("client", attempt.clientId)
                .addValue("incarnation", attempt.clientIncarnation)
                .addValue("resource", attempt.resource)
                .addValue("redirect", attempt.redirectUri)
                .addValue("origin", attempt.origin)
                .addValue("stateSealed", attempt.stateSealed)
                .addValue("keyVersion", attempt.encryptionKeyVersion)
                .addValue("challenge", attempt.codeChallenge)
                .addValue("provider", attempt.providerId)
                .addValue("entry", attempt.entryId)
                .addValue("workspace", attempt.workspaceId, Types.OTHER)
                .addValue("pins", attempt.pinsJson)
                .addValue("selectors", attempt.pickup?.selectorsJson, Types.VARCHAR)
                .addValue("member", attempt.pickup?.signIn?.memberId, Types.OTHER)
                .addValue("ceremony", attempt.pickup?.signIn?.ceremonyId, Types.OTHER)
                .addValue("epoch", attempt.pickup?.signIn?.factorEpoch, Types.INTEGER)
                .addValue("revocationEpoch", attempt.pickup?.signIn?.revocationEpoch, Types.INTEGER)
                .addValue("authorizationEpoch", attempt.authorizationEpoch)
                .addValue("createdAt", Timestamp.from(attempt.createdAt))
                .addValue("expiresAt", Timestamp.from(attempt.expiresAt)),
        )
    }

    fun findByLocator(locatorDigest: ByteArray): SystemAttempt? =
        jdbc
            .query("SELECT $COLUMNS FROM public.oauth_attempts WHERE locator_digest = :key", mapOf("key" to locatorDigest), MAPPER)
            .singleOrNull()

    /**
     * Binds a pending attempt to the login pre-session that the same browser just started. A repeated login replaces the
     * binding, since the browser still proves the locator; an attempt that already has its member never moves.
     */
    fun bindLogin(
        locatorDigest: ByteArray,
        challengeId: UUID,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_attempts SET challenge_id = :challenge, revision = revision + 1 " +
                "WHERE locator_digest = :locator AND member_id IS NULL AND purpose = 'ordinary' AND $PENDING",
            mapOf("challenge" to challengeId, "locator" to locatorDigest),
        ) == 1

    /** The login's pre-session [from] continues as [to]; the attempt that waited for the one waits for the other. */
    fun moveLogin(
        from: UUID,
        to: UUID,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_attempts SET challenge_id = :to, revision = revision + 1 " +
                "WHERE challenge_id = :from AND member_id IS NULL AND $PENDING",
            mapOf("from" to from, "to" to to),
        ) == 1

    /** Gives the attempt waiting for [challengeId] its verified member and sign-in; false when none waits any more. */
    fun completeLogin(
        challengeId: UUID,
        signIn: SignInPin,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_attempts SET member_id = :member, ceremony_id = :ceremony, factor_epoch = :epoch, " +
                "revocation_epoch = :revocationEpoch, revision = revision + 1 " +
                "WHERE challenge_id = :challenge AND member_id IS NULL AND $PENDING",
            MapSqlParameterSource()
                .addValue("member", signIn.memberId)
                .addValue("ceremony", signIn.ceremonyId)
                .addValue("epoch", signIn.factorEpoch, Types.INTEGER)
                .addValue("revocationEpoch", signIn.revocationEpoch, Types.INTEGER)
                .addValue("challenge", challengeId),
        ) == 1

    /** Spends the attempt once and never after its expiry; the loser of a race sees false. */
    fun settle(
        id: UUID,
        consumed: Boolean,
    ): Boolean =
        jdbc.update(
            "UPDATE public.oauth_attempts SET state = :state, consumed_at = pg_catalog.clock_timestamp(), " +
                "revision = revision + 1 WHERE id = :id AND $PENDING",
            mapOf("id" to id, "state" to if (consumed) "CONSUMED" else "REFUSED"),
        ) == 1

    private companion object {
        const val PENDING = "state = 'PENDING' AND expires_at > pg_catalog.clock_timestamp()"
        const val COLUMNS =
            "id, purpose, client_id, client_incarnation, resource, redirect_uri, origin, state_sealed, code_challenge, " +
                "provider_id, entry_id, workspace_id, pins_json::text AS pins, member_id, ceremony_id, factor_epoch, revocation_epoch, " +
                "authorization_epoch, ($PENDING) AS pending"

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                SystemAttempt(
                    id = rs.getObject("id", UUID::class.java),
                    purpose = OauthPurpose.fromWire(rs.getString("purpose")),
                    clientId = rs.getObject("client_id", UUID::class.java),
                    clientIncarnation = rs.getLong("client_incarnation"),
                    resource = rs.getString("resource"),
                    redirectUri = rs.getString("redirect_uri"),
                    origin = rs.getString("origin"),
                    stateSealed = rs.getBytes("state_sealed"),
                    codeChallenge = rs.getString("code_challenge"),
                    providerId = rs.getObject("provider_id", UUID::class.java),
                    entryId = rs.getObject("entry_id", UUID::class.java),
                    workspaceId = rs.getObject("workspace_id", UUID::class.java),
                    pinsJson = rs.getString("pins"),
                    signIn = rs.getObject("member_id", UUID::class.java)?.let { SignInPin.read(rs, "member_id", "ceremony_id") },
                    authorizationEpoch = rs.getLong("authorization_epoch"),
                    pending = rs.getBoolean("pending"),
                )
            }
    }
}
