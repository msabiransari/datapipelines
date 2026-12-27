package co.datapipelines.application.oauth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthException
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaChallengePurpose
import co.datapipelines.auth.MfaLoginCompletion
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.SessionInvalidException
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SystemSignOut
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.SystemGrantVerdict
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * #1239 round 3, A1, A2, A4 and A5 on PostgreSQL: a management sign-in that verified no code, where an authenticator is not
 * required, is recorded with its own account (its revocation epoch, never a factor epoch), is usable for everything a
 * sign-in allows, is refused by an application that requires an authenticator with each caller's existing answer, ends at a
 * logout or a reset as a sign-in with MFA does, and is refused at completion when a reset committed after its primary step.
 * Every cross-mode step runs in the same order: the local application admits the input, the requiring one refuses it and
 * the rows read back unchanged, the local one then completes with the same input.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalSignInRecordIntegrationTest {
    private val apps = LocalSignInApps()
    private val world = apps.world
    private val checks = LocalSignInChecks(apps)
    private val refusals = ListAppender<ILoggingEvent>().also { it.start() }

    init {
        (LoggerFactory.getLogger(SystemOauthParts::class.java) as Logger).addAppender(refusals)
    }

    @AfterAll
    fun close() {
        (LoggerFactory.getLogger(SystemOauthParts::class.java) as Logger).detachAppender(refusals)
        apps.close()
    }

    /**
     * The three members of A1: an active authenticator at epoch 3 never challenged, no authenticator row, and one reset earlier.
     * The active one comes first: its revocation epoch is also a valid factor epoch, so it is the member a relabelling of the
     * account would pass for, and the first a relabelling must fail for.
     */
    private fun members(): Map<String, Pair<UUID, Int>> {
        val active = apps.member().also { apps.factor(it, epoch = ACTIVE_EPOCH) }
        val none = apps.member()
        val reset = apps.member().also { apps.factor(it, epoch = RESET_EPOCH, reset = true, active = false) }
        return mapOf(
            "active authenticator" to (active to ACTIVE_EPOCH),
            "no authenticator" to (none to 0),
            "reset" to (reset to RESET_EPOCH),
        )
    }

    @Test
    fun `a sign-in without a code is recorded with its revocation epoch and admitted only by the local application`() {
        val sibling = checks.Sibling()
        members().forEach { (label, member) ->
            withClue(label) { signInWithoutCode(member.first, member.second, sibling) }
        }
    }

    private fun signInWithoutCode(
        member: UUID,
        r: Int,
        sibling: LocalSignInChecks.Sibling,
    ) {
        apps.requiring.signInWithoutCode(member).shouldBeNull()
        val session = apps.local.signInWithoutCode(member).shouldNotBeNull()
        val claims = apps.jwt.validate(session.jwt)
        val record = requireNotNull(JwtService.signInOf(claims))
        claims[JwtService.MFA_EPOCH_CLAIM].shouldBeNull()
        (claims[JwtService.REVOCATION_EPOCH_CLAIM] as Number).toInt() shouldBe r
        apps.record(record).let {
            it["member_id"] shouldBe member
            it["factor_epoch"].shouldBeNull()
            it["revocation_epoch"] shouldBe r
            it["state"] shouldBe "LIVE"
        }
        world.count("oauth_system_ceremonies", "member_id = '$member'") shouldBe 1
        verifiedDetails(member) shouldBe listOf("false")

        val presented = apps.local.presented(session.jwt).shouldNotBeNull()
        presented.pin shouldBe SignInPin(member, record, null, r)
        val first = checks.code(apps.local, presented)
        val second = checks.code(apps.local, presented)
        val grant =
            world.bearer(
                apps.local.replica.backend
                    .token(world.codeRequest(first), CORRELATION),
            )
        checks.verify(apps.local, grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        world.count("oauth_grants", "subject_user_id = '$member' AND factor_epoch IS NULL AND revocation_epoch = $r") shouldBe 1

        val judged = apps.requiring.judge(session.jwt)
        judged.session shouldBe ManagementSession.Absent
        (judged.error as AuthException).code shouldBe AuthErrorCodes.MFA_REQUIRED
        judged.cleared shouldBe true
        val attempts = world.count("oauth_attempts", "member_id IS NULL")
        apps.requiring.replica.backend
            .authorize(world.authorizeRequest(), null)
            .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
        world.count("oauth_attempts", "member_id IS NULL") shouldBe attempts + 1

        val families = world.count("oauth_families", "subject_user_id = '$member'")
        apps.requiring.replica.backend
            .token(world.codeRequest(second), CORRELATION) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        lastRefusalReason() shouldBe "sign_in_not_live"
        world.count("oauth_codes", "member_id = '$member' AND state = 'ISSUED'") shouldBe 1
        world.count("oauth_families", "subject_user_id = '$member'") shouldBe families
        world.count("oauth_revocations", "subject_user_id = '$member'") shouldBe 0
        checks.verify(apps.requiring, grant) shouldBe SystemGrantVerdict.Refused("sign_in_not_live")
        sibling.admittedByBoth()

        world.bearer(
            apps.local.replica.backend
                .token(world.codeRequest(second), CORRELATION),
        )
        checks.verify(apps.local, grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()
    }

    @Test
    fun `a first enrolment ends nothing - the record at revocation epoch 0 and its grant stay live at the local application`() {
        val member = apps.member()
        val session = apps.local.signInWithoutCode(member).shouldNotBeNull()
        val presented = apps.local.presented(session.jwt).shouldNotBeNull()
        val grant =
            world.bearer(
                apps.local.replica.backend
                    .token(world.codeRequest(checks.code(apps.local, presented)), CORRELATION),
            )

        apps.factor(member, epoch = 1)

        apps.local.presented(session.jwt) shouldBe presented
        checks.verify(apps.local, grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        apps.record(presented.pin.ceremonyId)["state"] shouldBe "LIVE"
    }

    @Test
    fun `a waiting application request resumes after a sign-in without a code, and the requiring application leaves it waiting`() {
        val member = apps.member()
        val waiting =
            apps.local.replica.backend
                .authorize(world.authorizeRequest(), null)
                .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
        val session = apps.local.signInWithoutCode(member, waiting.locator).shouldNotBeNull()
        val presented = apps.local.presented(session.jwt).shouldNotBeNull()
        checks.attemptState(waiting.locator) shouldBe "PENDING"

        apps.requiring.replica.backend
            .resume(waiting.locator, apps.requiring.presented(session.jwt)) shouldBe
            AuthorizeOutcome.NothingToResume
        checks.attemptState(waiting.locator) shouldBe "PENDING"
        world.count("oauth_codes", "member_id = '$member'") shouldBe 0

        apps.local.replica.backend
            .resume(waiting.locator, presented)
            .shouldBeInstanceOf<AuthorizeOutcome.Code>()
        apps.local.replica.backend
            .resume(waiting.locator, presented) shouldBe AuthorizeOutcome.NothingToResume
        world.count("oauth_codes", "member_id = '$member' AND revocation_epoch = 0") shouldBe 1
    }

    @Test
    fun `a waiting request resumes after a forced password change completed without a code`() {
        val changed = apps.member().also(apps::owesPasswordChange)
        val forChange = waiting()
        apps.local.mfa
            .primaryOnlyLogin(apps.user(changed), LoginMethod.PWD, "local", attemptLocator = forChange)
            .shouldBeNull()
        val started = apps.local.mfa.beginPrimaryLogin(apps.user(changed), LoginMethod.PWD, "local", attemptLocator = forChange)
        started.purpose shouldBe MfaChallengePurpose.LOGIN_PASSWORD
        val after =
            apps.local.mfa
                .changePasswordPreSession(started.rawToken, "old", "new-password-1", "new-password-1")
                .shouldBeInstanceOf<MfaService.PasswordStepResult.PrimaryOnly>()
        resumesOnce(
            forChange,
            apps.local.mfa
                .completePrimaryOnly(after.login, null, null)
                .jwt,
            changed,
        )
    }

    private fun waiting(): String =
        apps.local.replica.backend
            .authorize(world.authorizeRequest(), null)
            .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
            .locator

    /** The request [locator] names waits for the sign-in [cookie] presents, and resumes with it exactly once. */
    private fun resumesOnce(
        locator: String,
        cookie: String,
        member: UUID,
    ) {
        val presented = apps.local.presented(cookie).shouldNotBeNull()
        presented.pin.factorEpoch.shouldBeNull()
        presented.pin.revocationEpoch shouldBe 0
        checks.attemptState(locator) shouldBe "PENDING"
        apps.local.replica.backend
            .resume(locator, presented)
            .shouldBeInstanceOf<AuthorizeOutcome.Code>()
        apps.local.replica.backend
            .resume(locator, presented) shouldBe AuthorizeOutcome.NothingToResume
        world.count("oauth_codes", "member_id = '$member' AND revocation_epoch = 0") shouldBe 1
    }

    @Test
    fun `a logout at either application closes the record under one receipt, and a repeat joins it`() {
        apps.both.forEach { at ->
            withClue(at.mode) {
                val member = apps.member()
                val session = apps.local.signInWithoutCode(member).shouldNotBeNull()
                val presented = apps.local.presented(session.jwt).shouldNotBeNull()
                val grant =
                    world.bearer(
                        apps.local.replica.backend
                            .token(world.codeRequest(checks.code(apps.local, presented)), CORRELATION),
                    )
                checks.verify(apps.local, grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()

                val ended = at.logout(session.jwt).shouldBeInstanceOf<SystemSignOut.Outcome.Ended>()
                at.logout(session.jwt) shouldBe SystemSignOut.Outcome.Joined(ended.receiptId)

                apps.record(presented.pin.ceremonyId).let {
                    it["state"] shouldBe "CLOSED"
                    it["close_cause"] shouldBe "logout"
                    it["receipt_id"] shouldBe ended.receiptId
                }
                world.count("audit_log", "event = 'auth.logout' AND user_id = '$member'") shouldBe 1
                apps.both.forEach { app ->
                    app.presented(session.jwt).shouldBeNull()
                    checks.verify(app, grant).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
                }
            }
        }
    }

    @Test
    fun `a recovery from either application and a host bootstrap end every record of the member, with or without a factor row`() {
        val sibling = checks.Sibling()
        val endings =
            apps.both.map { by -> "recovery at ${by.mode}" to { m: UUID -> by.mfa.recoverMember(m, sibling.member, ADMIN) } } +
                ("host bootstrap" to { m: UUID -> apps.local.mfa.recoverMember(m, null, MfaService.ISSUED_VIA_HOST_BOOTSTRAP) })
        listOf(0, ACTIVE_EPOCH).forEach { r ->
            endings.forEach { (label, end) ->
                withClue("r = $r, $label") {
                    val member = apps.member().also { if (r > 0) apps.factor(it, epoch = r) }
                    val held = checks.holdings(member)
                    checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()

                    end(member).shouldNotBeNull()

                    checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
                    checks.settle()
                    held.ended(retired = r)
                    sibling.admittedByBoth()
                }
            }
        }
    }

    @Test
    fun `a sign-in whose primary step preceded a committed reset is refused at completion - no session, no record`() {
        listOf(0, ACTIVE_EPOCH).forEach { r ->
            withClue("r = $r") {
                val member = apps.member().also { if (r > 0) apps.factor(it, epoch = r) }
                val primary =
                    apps.local.mfa
                        .primaryOnlyLogin(apps.user(member), LoginMethod.PWD, "local", attemptLocator = null)
                        .shouldNotBeNull()
                apps.local.mfa
                    .recoverMember(member, null, ADMIN)
                    .shouldNotBeNull()

                shouldThrow<SessionInvalidException> { apps.local.mfa.completePrimaryOnly(primary, null, null) }
                world.count("oauth_system_ceremonies", "member_id = '$member'") shouldBe 0
                world.count("audit_log", "event = 'auth.login.success' AND user_id = '$member'") shouldBe 0
            }
        }
    }

    private fun verifiedDetails(member: UUID): List<String?> =
        world.owner.queryForList(
            "SELECT details_json ->> '${MfaLoginCompletion.AUTHENTICATOR_VERIFIED_DETAIL}' FROM public.audit_log " +
                "WHERE event = 'auth.login.success' AND user_id = ?",
            String::class.java,
            member,
        )

    private fun lastRefusalReason(): String? =
        refusals.list
            .lastOrNull()
            ?.formattedMessage
            ?.substringAfter("reason=", "")

    private companion object {
        const val ACTIVE_EPOCH = 3
        const val RESET_EPOCH = 2
        const val CORRELATION = LocalSignInChecks.CORRELATION
        const val ADMIN = MfaService.ISSUED_VIA_ADMIN_RECOVERY
    }
}
