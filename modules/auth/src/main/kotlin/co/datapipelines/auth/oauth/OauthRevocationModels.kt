package co.datapipelines.auth.oauth

import java.time.Instant
import java.util.UUID

/** Why a receipt exists; [closeCause] is what a family it closes records, null when it closes no family. */
enum class OauthTrigger(
    val wire: String,
    private val systemCause: String?,
    private val businessCause: String?,
) {
    TOKEN_REVOKE("token_revoke", "token_revoked", "token_revoked"),
    CODE_REPLAY("code_replay", "code_replayed", "code_replayed"),
    FACTOR_RESET("factor_reset", "factor_changed", null),
    SIGNING_KEY_RETIREMENT("signing_key_retirement", null, null),
    CONSENT_WITHDRAWAL("consent_withdrawal", "member_withdrawal", "member_withdrawal"),
    ACTION_WITHDRAWAL("action_withdrawal", "action_withdrawal", null),
    SIGN_IN_CLOSURE("sign_in_closure", "sign_in_closed", null),
    ;

    fun closeCause(side: OauthSide): String? =
        when (side) {
            OauthSide.SYSTEM -> systemCause
            OauthSide.BUSINESS -> businessCause
        }

    companion object {
        fun fromWire(wire: String): OauthTrigger = entries.first { it.wire == wire }
    }
}

/** What one receipt target names. */
enum class OauthTargetKind(
    val wire: String,
    val isFamily: Boolean,
) {
    CODE_CHILD("code_child", true),
    CONSENT("consent", true),
    SERVICE("service", true),
    ORIGIN_AUTHORITY("origin_authority", false),
    SIGNING_KEY("signing_key", false),
    ;

    companion object {
        fun fromWire(wire: String): OauthTargetKind = entries.first { it.wire == wire }
    }
}

/** Who caused a receipt. The database constrains which fields each trigger carries. */
data class OauthOrigin(
    val kind: String,
    val clientId: UUID? = null,
    val operatorRef: String? = null,
    val subjectId: UUID? = null,
    val retiredFactorEpoch: Int? = null,
    val ceremonyId: UUID? = null,
    val authorityId: UUID? = null,
)

/** A receipt to open. [commandKey] identifies the command and [commandDigest] pins its content; both are 32 bytes. */
class NewOauthReceipt(
    val id: UUID,
    val trigger: OauthTrigger,
    val commandKey: ByteArray,
    val commandDigest: ByteArray,
    val origin: OauthOrigin,
    val correlationId: String,
)

/** A stored receipt; a [sealed] one names its complete target set and accepts no further target. */
class OauthReceiptRow(
    val id: UUID,
    val trigger: OauthTrigger,
    val commandKey: ByteArray,
    val commandDigest: ByteArray,
    val origin: OauthOrigin,
    val state: String,
    val sealed: Boolean,
    val correlationId: String,
)

data class OauthReceiptTargetRow(
    val kind: OauthTargetKind,
    val targetId: String,
    val revision: Long,
    val transitionId: UUID?,
    val settled: Boolean,
)

/** One row a receipt still has to close, at the revision it was read. */
data class OauthPendingTarget(
    val kind: OauthTargetKind,
    val id: String,
    val revision: Long,
)

/** A family, originating authority or signing key as a closure reads it: its live revision and whether it is still open. */
data class OauthClosableRow(
    val revision: Long,
    val open: Boolean,
    val subjectId: UUID?,
    val clientId: UUID?,
)

/** One leased receipt of the worker. */
data class OauthReceiptLease(
    val receiptId: UUID,
    val leaseId: UUID,
    val until: Instant,
)
