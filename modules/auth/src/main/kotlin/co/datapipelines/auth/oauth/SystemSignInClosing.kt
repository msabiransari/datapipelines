package co.datapipelines.auth.oauth

import org.slf4j.MDC
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/** Who changed a member's factor; [wire] is the origin the durable receipt records. */
enum class FactorChangeOrigin(
    val wire: String,
    internal val cause: CeremonyCloseCause,
) {
    MEMBER("member", CeremonyCloseCause.FACTOR_REPLACED),
    ADMINISTRATOR("administrator", CeremonyCloseCause.FACTOR_RESET),
    HOST("host", CeremonyCloseCause.FACTOR_RESET),
}

/**
 * Ends System sign-ins and leaves the durable receipt of what derived from them (#1239 §A.4).
 *
 * Runs inside the caller's transaction with JDBC only, so the web application and the host CLI share it. It takes no write
 * fence: a sign-in with derived families or authorities leaves a PENDING receipt the application's closure worker completes,
 * and one with none settles its receipt here.
 */
class SystemSignInClosing(
    private val ceremonies: SystemCeremonyRepository,
    private val revocations: OauthRevocationRepository,
) {
    init {
        require(revocations.side == OauthSide.SYSTEM) { "a System sign-in closes System receipts" }
    }

    /** Ends the live, locked [ceremony] by logout and returns its receipt. */
    fun signOut(ceremony: SystemCeremony): UUID {
        val command =
            SignInCommand(
                OauthTrigger.SIGN_IN_CLOSURE,
                OauthOrigin("member", subjectId = ceremony.memberId, ceremonyId = ceremony.id),
                listOf(ceremony.id.toString(), ceremony.memberId.toString()),
            )
        val receipt = open(command)
        check(ceremonies.close(ceremony.id, CeremonyCloseCause.LOGOUT, receipt)) { "a locked live sign-in closes once" }
        ceremonies.retirePending(listOf(ceremony.id))
        if (!ceremonies.hasLineage(ceremony.id)) revocations.settleEmpty(receipt)
        return receipt
    }

    /**
     * Ends every sign-in of [memberId] at an epoch before [newEpoch] under one receipt, and returns it. A database without the
     * sign-in tables never recorded one, so there is nothing to end and no receipt.
     */
    fun factorChanged(
        memberId: UUID,
        newEpoch: Int,
        origin: FactorChangeOrigin,
    ): UUID? {
        if (!ceremonies.isInstalled()) return null
        val superseded = ceremonies.lockSupersededOf(memberId, newEpoch)
        val command =
            SignInCommand(
                OauthTrigger.FACTOR_RESET,
                OauthOrigin(origin.wire, subjectId = memberId, retiredFactorEpoch = newEpoch - 1),
                listOf(memberId.toString(), newEpoch.toString()),
            )
        val receipt = open(command)
        superseded.forEach { ceremonies.close(it.id, origin.cause, receipt) }
        ceremonies.retirePending(superseded.map { it.id })
        if (!ceremonies.hasLineageBefore(memberId, newEpoch)) revocations.settleEmpty(receipt)
        return receipt
    }

    private class SignInCommand(
        val trigger: OauthTrigger,
        val origin: OauthOrigin,
        val cause: List<String>,
    )

    private fun open(command: SignInCommand): UUID {
        val key = digest("dp-oauth-sign-in-key-v1", listOf(command.trigger.wire) + command.cause)
        val content = digest("dp-oauth-sign-in-origin-v1", listOf(command.trigger.wire, command.origin.kind) + command.cause)
        val stored =
            revocations.openOrLock(
                NewOauthReceipt(
                    id = OauthReceiptIds.of(key),
                    trigger = command.trigger,
                    commandKey = key,
                    commandDigest = content,
                    origin = command.origin,
                    correlationId = MDC.get(CORRELATION_KEY)?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                ),
            )
        check(stored.commandDigest.contentEquals(content)) { "a sign-in receipt keeps the origin that opened it" }
        return stored.id
    }

    /**
     * Unkeyed on purpose: the input is server-generated ids and never a secret, and the host CLI has no digest key. The
     * length prefix keeps two field lists from meeting.
     */
    private fun digest(
        domain: String,
        fields: List<String>,
    ): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        (listOf(domain) + fields).forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            sha.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            sha.update(bytes)
        }
        return sha.digest()
    }

    private companion object {
        const val CORRELATION_KEY = "correlation_id"
    }
}

/** A receipt's id is the head of its command key, so the same command always names the same receipt. */
object OauthReceiptIds {
    fun of(commandKey: ByteArray): UUID {
        require(commandKey.size == KEY_BYTES) { "a command key is $KEY_BYTES bytes" }
        val bytes = ByteBuffer.wrap(commandKey)
        return UUID(bytes.long, bytes.long)
    }

    private const val KEY_BYTES = 32
}
