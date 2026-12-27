package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.IssuerKeyAction
import co.datapipelines.auth.oauth.OauthSide
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * One request of a host operator to change an issuer signing key (#1239 §A.4, R5-1). [commandId] is its retry identity:
 * the same id with the same content is the same request, and with other content it is refused.
 */
sealed interface IssuerKeyCommand {
    val commandId: UUID

    /** The deployment the operator's host is enrolled for; a command for another one is never accepted here. */
    val deploymentId: UUID
    val side: OauthSide
    val targetKid: String
    val expectedKeyRevision: Long
    val reasonCode: String
    val action: IssuerKeyAction

    /** Replaces the current signer; what it signed stays valid until it expires. */
    data class Rotate(
        override val commandId: UUID,
        override val deploymentId: UUID,
        override val side: OauthSide,
        override val targetKid: String,
        override val expectedKeyRevision: Long,
        override val reasonCode: String,
    ) : IssuerKeyCommand {
        override val action get() = IssuerKeyAction.ROTATE

        init {
            requireBounded()
        }
    }

    /** Refuses everything the signer or one retained verifier signed, from the commit that applies it. */
    data class Revoke(
        override val commandId: UUID,
        override val deploymentId: UUID,
        override val side: OauthSide,
        override val targetKid: String,
        override val expectedKeyRevision: Long,
        override val reasonCode: String,
    ) : IssuerKeyCommand {
        override val action get() = IssuerKeyAction.REVOKE

        init {
            requireBounded()
        }
    }

    /** The canonical digest the host evidence is bound to: SHA-256 over length-prefixed UTF-8 fields. */
    fun digest(): ByteArray =
        IssuerKeyDigests.of(
            listOf(
                "issuer-key-command-v1",
                commandId.toString(),
                deploymentId.toString(),
                side.jwtType,
                action.wire,
                targetKid,
                expectedKeyRevision.toString(),
                reasonCode,
            ),
        )
}

private fun IssuerKeyCommand.requireBounded() {
    require(expectedKeyRevision >= 1) { "a key command pins a positive key revision" }
    require(REASON.matches(reasonCode)) { "a key command carries a bounded reason code" }
    require(targetKid.startsWith(side.kidPrefix) && targetKid.length <= MAX_KID) { "a key command names a key of its own side" }
}

private val REASON = Regex("[a-z][a-z0-9_]{0,63}")
private const val MAX_KID = 64

internal object IssuerKeyDigests {
    fun of(fields: List<String>): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest()
    }
}

/** What the host caller presents. It is opaque here, never stored and never printed; only #1328's verifier reads it. */
class IssuerKeyAuthority(
    val presented: String,
) {
    override fun toString(): String = "IssuerKeyAuthority(redacted)"
}

/** The host operator a verifier recognized, and the exact command its evidence covers. */
@Suppress("LongParameterList") // one verified command, one field per checked claim
class VerifiedHostOperator(
    val operatorRef: String,
    val deploymentId: UUID,
    val side: OauthSide,
    val action: IssuerKeyAction,
    val targetKid: String,
    val expectedKeyRevision: Long,
    val commandDigest: ByteArray,
    val evidenceDigest: ByteArray,
    val validFrom: Instant,
    val validUntil: Instant,
)

/**
 * Verifies host-operator evidence for one command (#1328 supplies it). Null means the evidence proves nothing. It must be
 * a pure check: it runs inside the metadata transaction that accepts the command.
 */
fun interface IssuerKeyAuthorityVerifier {
    fun verify(
        authority: IssuerKeyAuthority,
        command: IssuerKeyCommand,
        now: Instant,
    ): VerifiedHostOperator?
}

/** What a host caller learns about its command: public key ids and revisions, never key material or authority. */
sealed interface IssuerKeyOutcome {
    /** Accepted and durable; [keyDenied] once a revoked key is refused although the command is not finished. */
    data class Pending(
        val commandId: UUID,
        val targetKid: String,
        val keyDenied: Boolean,
        val replacementKid: String?,
        val receiptId: UUID?,
    ) : IssuerKeyOutcome

    data class Applied(
        val commandId: UUID,
        val targetKid: String,
        val keyRevision: Long,
        val replacementKid: String?,
        val receiptId: UUID?,
    ) : IssuerKeyOutcome

    /** The command ended without its effect, or contradicts the stored one with its id. */
    data class Conflict(
        val commandId: UUID,
        val reason: String,
        val receiptId: UUID? = null,
    ) : IssuerKeyOutcome

    data class Denied(
        val reason: String,
    ) : IssuerKeyOutcome

    data class Unavailable(
        val reason: String,
    ) : IssuerKeyOutcome
}

/** What one maintenance turn did with the accepted commands. */
data class IssuerKeyReport(
    val applied: Int = 0,
    val conflicts: Int = 0,
    val waiting: Int = 0,
    val failed: Int = 0,
) {
    operator fun plus(other: IssuerKeyReport) =
        IssuerKeyReport(applied + other.applied, conflicts + other.conflicts, waiting + other.waiting, failed + other.failed)
}

/** Bounds of one maintenance turn. Code constants, like the recovery tick's: a knob nobody should turn. */
data class IssuerKeyLimits(
    val commandsPerRun: Int = 4,
    /** No further command starts after this; it is part of the recovery tick's own budget. */
    val budget: Duration = Duration.ofSeconds(2),
) {
    init {
        require(commandsPerRun >= 1 && budget.toMillis() >= 1) { "Limits must be positive" }
    }
}
