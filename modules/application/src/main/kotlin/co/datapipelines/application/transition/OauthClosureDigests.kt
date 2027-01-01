package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.authorization.Digest32

/** Keyed digests of the private OAuth closure, under their own domains so none equals a public transition's digest. */
internal class OauthClosureDigests(
    private val digests: WriteAdmissionDigests,
) {
    /** Identifies one receipt: the side, what triggered it and the fields that make the cause unique. */
    fun receiptKey(
        side: OauthSide,
        trigger: OauthTrigger,
        cause: List<String>,
    ): Digest32 = digests.namespacedDigest(RECEIPT_DOMAIN, listOf(side.name, trigger.wire) + cause)

    /** Pins the authenticated origin and content of a command. */
    fun originDigest(fields: List<String?>): Digest32 = digests.namespacedDigest(ORIGIN_DOMAIN, fields)

    fun transitionCommandId(
        command: OauthClosureCommand,
        target: OauthClosureTarget,
    ): Digest32 =
        digests.namespacedDigest(COMMAND_ID_DOMAIN, listOf(command.side.name, command.commandKey.hex(), target.kind.wire, target.id))

    /**
     * Pins everything about one target's closure except its revision: a family or authority may move between a command and
     * its retry, and an exact retry must still find its transition.
     */
    fun transitionCommandDigest(
        commandId: Digest32,
        command: OauthClosureCommand,
        target: OauthClosureTarget,
        sortedFenceKeys: List<Digest32>,
    ): Digest32 =
        digests.namespacedDigest(
            COMMAND_DIGEST_DOMAIN,
            listOf(commandId.hex(), command.namespace, command.trigger.wire, command.originDigest.hex(), target.action.wire) +
                sortedFenceKeys.map { it.hex() },
        )

    private companion object {
        const val RECEIPT_DOMAIN = "transition-oauth-receipt-key-v1"
        const val ORIGIN_DOMAIN = "transition-oauth-origin-v1"
        const val COMMAND_ID_DOMAIN = "transition-oauth-command-id-v1"
        const val COMMAND_DIGEST_DOMAIN = "transition-oauth-command-v1"
    }
}
