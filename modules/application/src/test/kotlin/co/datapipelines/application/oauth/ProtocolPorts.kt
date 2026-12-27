package co.datapipelines.application.oauth

import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthSideBackend
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import java.util.UUID

/** The management session of one request, and how often a flow read it. */
internal class CountingSession(
    private val answer: ManagementSession,
) : ManagementSessionReader {
    constructor(signIn: PresentedSignIn?) : this(signIn?.let(ManagementSession::Present) ?: ManagementSession.Absent)

    var reads = 0
        private set

    override fun read(): ManagementSession {
        reads++
        return answer
    }
}

/** A client's allowance that decides as scripted and remembers whom it was asked to charge. */
internal class CountingCharge(
    @Volatile var decision: Decision = Decision.Allowed,
) : ClientCharge {
    val charged = mutableListOf<UUID>()

    override fun charge(clientId: UUID): Decision {
        charged += clientId
        return decision
    }
}

/** A request of the browser that is signed in as [signIn], or not at all. */
internal fun OauthBackend.authorize(
    request: AuthorizeRequest,
    signIn: PresentedSignIn?,
): AuthorizeOutcome = authorize(request, CountingSession(signIn))

internal fun OauthBackend.resume(
    locator: String?,
    signIn: PresentedSignIn?,
): AuthorizeOutcome = resume(locator, CountingSession(signIn))

/** A revocation whose client has allowance left. */
internal fun OauthSideBackend.revoke(
    request: RevokeRequest,
    correlationId: String,
): RevokeOutcome = revoke(request, CountingCharge(), correlationId)
