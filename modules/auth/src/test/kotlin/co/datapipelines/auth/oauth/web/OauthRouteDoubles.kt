package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.AuthAdmissionLimiter.Decision
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientCharge
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.ManagementSessionReader
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.verify
import org.springframework.dao.QueryTimeoutException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Records what reaches it and answers as scripted. */
class ScriptedBackend : OauthBackend {
    val calls = CopyOnWriteArrayList<Any>()

    /** How often a request had its payer looked up. */
    val payerReads = AtomicInteger()

    @Volatile lateinit var payer: ClientBudget

    @Volatile lateinit var onAuthorize: (AuthorizeRequest, ManagementSessionReader) -> AuthorizeOutcome

    @Volatile lateinit var onResume: (String?, ManagementSessionReader) -> AuthorizeOutcome

    @Volatile lateinit var onToken: (TokenRequest) -> TokenOutcome

    @Volatile lateinit var onRevoke: (ClientCharge) -> RevokeOutcome

    init {
        reset()
    }

    fun reset() {
        calls.clear()
        payerReads.set(0)
        payer = ClientBudget.Unknown
        onAuthorize = { _, _ -> AuthorizeOutcome.Local(OauthError.INVALID_REQUEST) }
        onResume = { _, _ -> AuthorizeOutcome.NothingToResume }
        onToken = { TokenOutcome.Issued(CLIENT, "header.claims.signature", 900, "workspace") }
        onRevoke = { RevokeOutcome.Done }
    }

    override fun clientBudget(
        clientId: UUID?,
        assertion: String?,
        endpoint: ClientEndpoint,
    ): ClientBudget = payer.also { payerReads.incrementAndGet() }

    override fun authorize(
        request: AuthorizeRequest,
        session: ManagementSessionReader,
    ): AuthorizeOutcome {
        calls += request
        return onAuthorize(request, session)
    }

    override fun resume(
        locator: String?,
        session: ManagementSessionReader,
    ): AuthorizeOutcome = onResume(locator, session)

    override fun token(
        request: TokenRequest,
        correlationId: String,
    ): TokenOutcome {
        calls += request
        return onToken(request)
    }

    override fun revoke(
        request: RevokeRequest,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome {
        calls += request
        return onRevoke(charge)
    }

    companion object {
        val CLIENT: UUID = UUID.fromString("5f0c1c1e-52a5-4c0f-9a51-0c6d2f6b7a11")
    }
}

/** Records each charge by bucket and limit, and decides as scripted. */
class ScriptedLimiter : AuthAdmissionLimiter {
    val charged = CopyOnWriteArrayList<Pair<String, Int>>()

    @Volatile var decide: (String) -> Decision = { Decision.Allowed }

    fun reset() {
        charged.clear()
        decide = { Decision.Allowed }
    }

    override fun tryAcquire(
        bucket: String,
        key: String,
        limitPerMinute: Int,
    ): Decision {
        charged += bucket to limitPerMinute
        return decide(bucket)
    }
}

/** A management cookie the server signed, over a spied store that says what became of its sign-in. */
class ScriptedSessions(
    private val store: MfaRepository,
    jwt: JwtService,
) {
    private val member = UUID.randomUUID()
    val signIn: UUID = UUID.randomUUID()
    val cookie: String

    init {
        val now = Instant.now()
        val person = User(member, "routes@example.test", "Routes", null, "local", "routes", true, false, now, now, null)
        val value =
            jwt.issue(
                person,
                mfaAtEpochSeconds = now.epochSecond,
                mfaEpoch = 1,
                primaryAtEpochSeconds = now.epochSecond,
                ceremonyId = signIn,
            )
        cookie = "${OidcSuccessHandler.SESSION_COOKIE}=$value"
    }

    fun live() = answer { authority(holdsSignIn = true) }

    fun over() = answer { authority(holdsSignIn = false) }

    fun impaired() = answer { throw QueryTimeoutException("select secret_column") }

    private fun answer(read: () -> LiveSessionAuthority) {
        clearMocks(store)
        every { store.readLiveSessionAuthority(member, signIn, any(), any()) } answers { read() }
    }

    /** How often the store was asked about the sign-in since it was scripted. */
    fun verifyReads(times: Int) = verify(exactly = times) { store.readLiveSessionAuthority(any(), any(), any(), any()) }

    private fun authority(holdsSignIn: Boolean) =
        LiveSessionAuthority(
            userId = member,
            isActive = true,
            isAdmin = false,
            kind = UserKind.HUMAN,
            factorStatus = MfaFactorStatus.ACTIVE,
            factorEpoch = 1,
            holdsDirectoryLogin = true,
            holdsSignIn = holdsSignIn,
        )
}
