package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthClosureCommand
import co.datapipelines.application.transition.OauthClosureCoordinator
import co.datapipelines.application.transition.OauthClosureDigests
import co.datapipelines.application.transition.OauthClosureOutcome
import co.datapipelines.application.transition.OauthClosureTarget
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OauthOrigin
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.auth.oauth.SystemFamilyRow
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SideClearance
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.SystemClientAccess
import co.datapipelines.authorization.SystemMintDecision
import java.util.UUID

/** How far a client's own closure got. */
internal enum class ClosureAnswer { SETTLED, PENDING, REFUSED, UNAVAILABLE }

/** Closes one minted family for the two protocol causes a client can prove (#1239 §A.4). */
internal class SystemGrantClosures(
    private val coordinator: OauthClosureCoordinator,
    private val digests: OauthClosureDigests,
) {
    /**
     * Closes [family] because of [cause], the stable id of what the client presented: the grant it revoked, or the spent
     * code it replayed. A retry carries the same cause and joins the first receipt. A family's revision moves only when it
     * closes, so the retry still names the revision the family was open at.
     */
    fun close(
        trigger: OauthTrigger,
        cause: UUID,
        family: SystemFamilyRow,
        correlationId: String,
    ): ClosureAnswer {
        val clientId = family.clientId.toString()
        val target = OauthClosureTarget(family.kind, family.id.toString(), if (family.open) family.revision else family.revision - 1)
        val outcome =
            coordinator.begin(
                OauthClosureCommand(
                    side = OauthSide.SYSTEM,
                    namespace = OauthSide.SYSTEM.namespace,
                    trigger = trigger,
                    commandKey = digests.receiptKey(OauthSide.SYSTEM, trigger, listOf(cause.toString())),
                    originDigest = digests.originDigest(listOf(CLIENT_ORIGIN, clientId, family.subjectUserId.toString(), target.id)),
                    origin = OauthOrigin(kind = CLIENT_ORIGIN, clientId = family.clientId, subjectId = family.subjectUserId),
                    correlationId = correlationId,
                    targets = listOf(target),
                ),
            )
        return when (outcome) {
            is OauthClosureOutcome.Closed -> if (outcome.settled) ClosureAnswer.SETTLED else ClosureAnswer.PENDING
            is OauthClosureOutcome.Refused -> ClosureAnswer.REFUSED
            is OauthClosureOutcome.Unavailable -> ClosureAnswer.UNAVAILABLE
        }
    }

    private companion object {
        const val CLIENT_ORIGIN = "client"
    }
}

/**
 * What System issuance needs beyond its own tables: the client projection, Recovery's clearance, the owner generations and
 * the closure of what it issued (#1239 §A.4). #1327 builds one through `WriteRecoveryAssembly.systemOauthActivation` once
 * every part is delivered. Without one the issuer answers `temporarily_unavailable` before it writes anything.
 */
class SystemOauthActivation internal constructor(
    internal val access: SystemClientAccess,
    private val sideAccess: ClientSideAccess,
    private val clearance: SideClearanceSource,
    internal val ownerEpochs: OwnerEpochReader,
    internal val closures: SystemGrantClosures,
) {
    /** The clearance this operation runs under; asked again by every operation and never kept. */
    internal fun requireOpen(): SideClearance {
        val current = clearance.current(RegistrySide.SYSTEM) ?: unavailable("side_clearance_unproven")
        return when (val verdict = sideAccess.requireOpen(current.installation, RegistrySide.SYSTEM, current.scope, current.epoch)) {
            ClientSideVerdict.Open -> current
            is ClientSideVerdict.Closed -> unavailable(verdict.reason)
            is ClientSideVerdict.Stale -> unavailable(verdict.reason)
            is ClientSideVerdict.Unavailable -> unavailable(verdict.reason)
        }
    }
}

/** An allowed mint, or the refusal that [denied] names; an unavailable projection stays an outage. */
internal fun SystemMintDecision.orStop(denied: OauthError) =
    when (this) {
        is SystemMintDecision.Allowed -> authority
        is SystemMintDecision.Denied -> refuse(denied, reason)
        is SystemMintDecision.Stale -> refuse(denied, reason)
        is SystemMintDecision.Unavailable -> unavailable(reason)
    }
