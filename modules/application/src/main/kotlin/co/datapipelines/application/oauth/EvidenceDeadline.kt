package co.datapipelines.application.oauth

import co.datapipelines.authorization.VerifiedUpstreamIdentity
import java.time.Duration
import java.time.Instant

/**
 * The one end of a sign-in proof or its evidence (#1239 §A.2): the earliest thing it rests on. The provider's authentication
 * and its ID token always count; [others] are what the purpose adds. Writers and verifiers ask the same rule, on the
 * primary's clock. The end is exclusive: at that very instant nothing may be proven any more.
 */
internal class EvidenceDeadline(
    identity: VerifiedUpstreamIdentity,
    vararg others: Instant?,
) {
    val end: Instant =
        others.fold(earliestEnd(identity.authenticatedAt.plus(LIFE), identity.assertionExpiresAt)) { end, other -> earliestEnd(end, other) }

    fun usableAt(now: Instant): Boolean = now.isBefore(end)

    companion object {
        /** No proof outlives five minutes, counted from the authentication and from the moment it was written. */
        val LIFE: Duration = Duration.ofMinutes(5)
    }
}
