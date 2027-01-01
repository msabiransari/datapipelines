package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.LinkBegin
import co.datapipelines.authorization.LinkIntent
import co.datapipelines.authorization.LinkIntentReader
import co.datapipelines.authorization.LinkIntentReading
import co.datapipelines.authorization.LinkStart
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SignInProofBinding
import co.datapipelines.authorization.SignInProofIssue
import co.datapipelines.authorization.SignInProofPurpose
import co.datapipelines.authorization.SignInProofVerdict
import co.datapipelines.authorization.VerifiedBusinessSession
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The link intents #1254 will own: written by its protected start, spent by its completion. */
internal class ScriptedIntents : LinkIntentReader {
    private val written = ConcurrentHashMap<UUID, LinkIntent>()

    /** What a read answers, given what the intent's owner has stored. */
    @Volatile var answer: (LinkIntentReading) -> LinkIntentReading = { it }

    fun write(intent: LinkIntent): LinkIntent = intent.also { written[it.intentId] = it }

    /** True exactly once per intent. */
    fun spend(intentId: UUID): Boolean = written.remove(intentId) != null

    override fun current(intentId: UUID): LinkIntentReading =
        answer(written[intentId]?.let { LinkIntentReading.Live(it) } ?: LinkIntentReading.Denied("spent_or_unknown"))
}

/** One link sign-in between its steps: the session that asked for it, its intent and the browser that went to the provider. */
internal class LinkSignIn(
    val session: VerifiedBusinessSession,
    val intent: LinkIntent,
    val browser: Browser,
)

/** The link sign-ins of one world, over the real begin, callback, issue and consume. #1254's own part is [ScriptedIntents]. */
internal class LinkSignInDesk(
    private val world: BusinessPeopleWorld,
) {
    private val owner = TransactionTemplate(world.rig.bed.transactionManager)

    /** What a browser's session is after the real verifier read it. */
    fun verified(opened: BusinessOpenOutcome.Opened): VerifiedBusinessSession =
        world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session

    fun session(person: LinkedPerson): VerifiedBusinessSession = verified(world.session(person))

    fun intend(
        session: VerifiedBusinessSession,
        expiresAt: Instant = Instant.now().plusSeconds(INTENT_SECONDS),
        change: LinkIntent.() -> LinkIntent = { this },
    ): LinkIntent =
        world.intents.write(
            LinkIntent(
                intentId = UUID.randomUUID(),
                principalId = requireNotNull(session.subjectPrincipalId),
                sessionId = session.sid,
                sessionRevision = session.sessionRevision,
                clientId = session.clientId,
                origin = requireNotNull(session.origin),
                providerId = world.entries.provider.id,
                expiresAt = expiresAt,
            ).change(),
        )

    fun begin(
        session: VerifiedBusinessSession,
        intentId: UUID,
        replica: BusinessIssuerReplica = world.replicaA,
        redirect: String = world.app.redirect,
    ): LinkBegin = replica.issuer.proofIssuer.begin(session, LinkStart(intentId, redirect, STATE))

    fun begun(
        session: VerifiedBusinessSession,
        intent: LinkIntent = intend(session),
    ): LinkSignIn {
        val sent = begin(session, intent.intentId).shouldBeInstanceOf<LinkBegin.Redirect>()
        return LinkSignIn(session, intent, Browser(sent.attemptLocator, sent.location.substringAfter("state=")))
    }

    /** The provider answers at the other replica, as another person than the session's. */
    fun callback(
        signIn: LinkSignIn,
        code: String = world.upstream.signsIn(world.issuer, SECOND),
    ): AuthorizeOutcome = world.callback(signIn.browser, code)

    fun completed(
        session: VerifiedBusinessSession,
        intent: LinkIntent = intend(session),
        code: String = world.upstream.signsIn(world.issuer, SECOND),
    ): LinkSignIn = begun(session, intent).also { callback(it, code).shouldBeInstanceOf<AuthorizeOutcome.LinkCompleted>() }

    fun binding(browser: Browser) =
        SignInProofBinding(RegistrySide.BUSINESS, world.app.clientId, requireNotNull(world.app.origin), browser.attempt)

    /** Joins the owner's transaction, so it belongs inside [committed] or [rolledBack]. */
    fun issue(
        signIn: LinkSignIn,
        replica: BusinessIssuerReplica = world.replicaA,
        session: VerifiedBusinessSession = signIn.session,
    ): SignInProofIssue = replica.issuer.proofIssuer.issue(session, signIn.intent.intentId, binding(signIn.browser))

    fun consume(
        proof: String,
        signIn: LinkSignIn,
        replica: BusinessIssuerReplica = world.replicaB,
    ): SignInProofVerdict = replica.issuer.proofVerifier.consume(proof, SignInProofPurpose.IDENTITY_LINK, binding(signIn.browser))

    /** The value of a proof that was issued and not spent, which only a completion that commits halfway could leave. */
    fun issued(signIn: LinkSignIn): String =
        committed { issue(signIn) }
            .shouldBeInstanceOf<SignInProofIssue.Issued>()
            .proof.value

    /** What #1254's completion does with one sign-in: issue, consume, and its own intent spent once. */
    fun complete(
        signIn: LinkSignIn,
        replica: BusinessIssuerReplica = world.replicaA,
    ): SignInProofVerdict =
        when (val issue = issue(signIn, replica)) {
            is SignInProofIssue.Issued -> {
                consume(issue.proof.value, signIn, replica).also {
                    if (it is SignInProofVerdict.Verified) check(world.intents.spend(signIn.intent.intentId)) { "an intent is spent once" }
                }
            }

            is SignInProofIssue.Denied -> {
                SignInProofVerdict.Denied(issue.reason)
            }

            is SignInProofIssue.Unavailable -> {
                SignInProofVerdict.Unavailable(issue.reason)
            }
        }

    /** One transaction of the owner on primary, committed. */
    fun <T : Any> committed(work: () -> T): T = owner.execute { work() }.shouldNotBeNull()

    /** One transaction of the owner on primary, rolled back after [work]. */
    fun <T : Any> rolledBack(work: () -> T): T =
        owner
            .execute { status ->
                work().also { status.setRollbackOnly() }
            }.shouldNotBeNull()

    companion object {
        const val STATE = "link-state"

        /** The subject the provider verifies in a link sign-in. */
        const val SECOND = "second-identity"
        private const val INTENT_SECONDS = 600L
    }
}

/** Every row a sign-in opens something with. */
internal fun openedSignIns(world: BusinessPeopleWorld): List<Long> =
    listOf("oauth_codes", "opening_grants", "sessions", "oauth_families", "session_bearers", "page_proofs").map { world.count(it) }

/** An answer at the application's registered return. */
internal fun atReturn(
    world: BusinessPeopleWorld,
    error: OauthError,
    state: String = LinkSignInDesk.STATE,
) = AuthorizeOutcome.Return(world.app.redirect, error, state)
