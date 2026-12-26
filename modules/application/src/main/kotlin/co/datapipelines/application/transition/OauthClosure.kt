package co.datapipelines.application.transition

import co.datapipelines.auth.oauth.OauthOrigin
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import java.util.UUID

/**
 * The fence identities of the OAuth facts one side closes (#1239 §A.4). A write names these fences at admission, so a
 * closure that advances them stops every later commit under the closed fact.
 */
internal object OauthFences {
    const val ISSUER_KEY = "issuer-signing-key"

    fun codeChild(
        namespace: String,
        familyId: UUID,
    ): ClosureScope.Authority = grant(namespace, "oauth-family:$familyId")

    fun consent(
        namespace: String,
        familyId: UUID,
    ): ClosureScope.Authority = grant(namespace, "oauth-consent:$familyId")

    fun service(
        namespace: String,
        familyId: UUID,
    ): ClosureScope.Authority = grant(namespace, "oauth-service:$familyId")

    fun originatingAction(
        namespace: String,
        authorityId: UUID,
    ): ClosureScope.Authority = grant(namespace, "oauth-action:$authorityId")

    fun signingKey(
        namespace: String,
        jwtType: String,
        kid: String,
    ): ClosureScope.Authority = ClosureScope.Authority.binding(namespace, ISSUER_KEY, jwtType, kid)

    private fun grant(
        namespace: String,
        id: String,
    ) = ClosureScope.Authority(namespace, AuthorityKind.GRANT, id)
}

/** One exact thing a closure closes, at the revision its command pinned. */
internal data class OauthClosureTarget(
    val kind: OauthTargetKind,
    val id: String,
    val revision: Long,
) {
    init {
        require(revision >= 1) { "a closure target pins a positive revision" }
        if (kind != OauthTargetKind.SIGNING_KEY) UUID.fromString(id)
    }

    val action: TransitionAction
        get() = if (kind == OauthTargetKind.SIGNING_KEY) TransitionAction.AUTHORITY_INVALIDATION else TransitionAction.GRANT_REMOVAL

    fun authority(
        namespace: String,
        side: OauthSide,
    ): ClosureScope.Authority =
        when (kind) {
            OauthTargetKind.CODE_CHILD -> OauthFences.codeChild(namespace, UUID.fromString(id))
            OauthTargetKind.CONSENT -> OauthFences.consent(namespace, UUID.fromString(id))
            OauthTargetKind.SERVICE -> OauthFences.service(namespace, UUID.fromString(id))
            OauthTargetKind.ORIGIN_AUTHORITY -> OauthFences.originatingAction(namespace, UUID.fromString(id))
            OauthTargetKind.SIGNING_KEY -> OauthFences.signingKey(namespace, side.jwtType, id)
        }
}

/**
 * A private closure command. It exists only inside DP: no route, port or public transition carries it, and its caller
 * already authenticated the client, member or host [origin] names. [commandKey] identifies the command: the same key with
 * another [originDigest] conflicts, and an exact retry joins the same receipt. A set larger than [MAX_TARGETS] is closed in
 * batches under one key; only the batch with [finalBatch] completes the receipt, which cannot settle before.
 */
internal data class OauthClosureCommand(
    val side: OauthSide,
    val namespace: String,
    val trigger: OauthTrigger,
    val commandKey: Digest32,
    val originDigest: Digest32,
    val origin: OauthOrigin,
    val correlationId: String,
    val targets: List<OauthClosureTarget>,
    val finalBatch: Boolean = true,
) {
    init {
        require(targets.isNotEmpty() && targets.size <= MAX_TARGETS) { "a closure names 1 to $MAX_TARGETS targets" }
        require(targets.distinctBy { it.kind to it.id }.size == targets.size) { "a closure names each target once" }
        require((side == OauthSide.SYSTEM) == (namespace == TransitionAuthorityRules.SYSTEM_NAMESPACE)) {
            "a closure stays in the namespace of its side"
        }
        require(namespace != TransitionAuthorityRules.SHARED_NAMESPACE) { "no OAuth fact is shared" }
    }

    /** The receipt's stable id: the same command always opens the same receipt. */
    val receiptId: UUID get() = receiptId(commandKey)

    companion object {
        /** One transaction closes at most this many targets; a larger set is closed in batches under one receipt. */
        const val MAX_TARGETS = 50

        fun receiptId(commandKey: Digest32): UUID {
            val bytes = java.nio.ByteBuffer.wrap(commandKey.bytes())
            return UUID(bytes.long, bytes.long)
        }
    }
}

/** Recognizes the private closure's own transitions; nothing a caller supplies can make a public one look like it. */
internal object OauthClosureIdentity {
    const val TARGET_PREFIX = "oauth:"

    fun executor(side: OauthSide): String =
        when (side) {
            OauthSide.SYSTEM -> "oauth-closure-system"
            OauthSide.BUSINESS -> "oauth-closure-business"
        }

    fun scope(side: OauthSide): WriteScopeKind =
        when (side) {
            OauthSide.SYSTEM -> WriteScopeKind.SYSTEM
            OauthSide.BUSINESS -> WriteScopeKind.BUSINESS
        }

    fun owns(transition: TransitionView): Boolean =
        transition.callerKind == WriteCallerKind.MAINTENANCE &&
            transition.targetRef.startsWith(TARGET_PREFIX) &&
            OauthSide.entries.any { executor(it) == transition.callerId }
}

/** What the durable ledger says about a closure, asked before the fences are locked and again under their locks. */
internal sealed interface OauthLedgerVerdict {
    data object Allowed : OauthLedgerVerdict

    /** The command contradicts a stored receipt, or a target is missing, foreign or moved. Nothing changes. */
    data class Refused(
        val reason: String,
    ) : OauthLedgerVerdict
}

/** The receipts and rows of a closure. Every call joins the closing metadata transaction. */
internal interface OauthClosureLedger {
    fun verify(
        command: OauthClosureCommand,
        fresh: List<OauthClosureTarget>,
    ): OauthLedgerVerdict

    /** Opens or joins the receipt and tombstones [fresh], after every fence they name is locked. */
    fun open(
        command: OauthClosureCommand,
        fresh: List<OauthClosureTarget>,
    ): OauthLedgerVerdict

    fun attach(
        command: OauthClosureCommand,
        target: OauthClosureTarget,
        transitionId: UUID,
    )

    /** Records that every target of the receipt is attached; it may settle from here on. */
    fun seal(command: OauthClosureCommand)

    /** Settles what is terminal; true once the whole receipt is settled. */
    fun reconcile(command: OauthClosureCommand): Boolean
}

/** What a private closure did. [Closed] means the fences are advanced and committed, whether or not writes still settle. */
internal sealed interface OauthClosureOutcome {
    data class Closed(
        val receiptId: UUID,
        val transitionIds: List<UUID>,
        val settled: Boolean,
    ) : OauthClosureOutcome

    data class Refused(
        val reason: String,
    ) : OauthClosureOutcome

    data class Unavailable(
        val reason: String,
    ) : OauthClosureOutcome
}
