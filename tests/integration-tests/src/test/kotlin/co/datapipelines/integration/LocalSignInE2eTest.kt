package co.datapipelines.integration

import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_FOUND
import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_OK
import co.datapipelines.integration.LocalMfaApp.Companion.PRE_SESSION
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.sql.Timestamp

/**
 * #1417: password sign-in on a local development app, beside a second app on the same database and signing key that
 * requires an authenticator. Every sign-in is asserted on the raw answer of `POST /login`, so a step that was asked for
 * and then completed by a helper cannot pass for a step that was not asked for.
 */
class LocalSignInE2eTest {
    /** R3. */
    @Test
    fun `a password sign-in on a local app answers with a session that claims no MFA`() {
        val member = apps.member()

        val answer = local.signIn(member.email)

        answer.statusCode shouldBe HTTP_FOUND
        answer.location() shouldBe "/dashboard"
        answer.preSession().shouldBeNull()
        val session = answer.issuedSession()
        val claims = claimsOf(session)
        withClue("claims of the issued session") {
            listOf("mfa_at", "mfa_epoch").filter(claims::has) shouldBe emptyList()
            claims["revocation_epoch"].intValue() shouldBe 0
            claims["amr"].textValue() shouldBe "pwd"
        }
        local.page(session).statusCode shouldBe HTTP_OK
        local.read(session).statusCode shouldBe HTTP_OK
        apps.signInDetails(member).map { it["authenticator_verified"].booleanValue() } shouldBe listOf(false)
        apps.factorEvents(member) shouldBe emptyMap()
        apps.factorRow(member).shouldBeNull()
        apps.ofUser(member, "last_login_at", Timestamp::class.java).shouldNotBeNull()
    }

    /** R3 controls: the account checks before the authenticator step are the same ones. */
    @Test
    fun `an inactive account and a locked account are refused as before`() {
        val inactive = apps.member(active = false)
        val locked = apps.member()
        apps.jdbc.update("UPDATE public.users SET locked_until = now() + interval '10 minutes' WHERE id = ?", locked.id)

        for ((member, error) in listOf(inactive to "inactive", locked to "locked")) {
            withClue(error) {
                val answer = local.signIn(member.email)
                answer.location() shouldBe "/login?error=$error"
                answer.session().shouldBeNull()
                apps.signInDetails(member) shouldBe emptyList()
            }
        }
    }

    /** R4: the step after the password change is chosen by the app that performs it, not by the one that opened the sign-in. */
    @Test
    fun `a sign-in opened on the local app and continued on the requiring app goes to enrollment`() {
        val member = apps.member(mustChangePassword = true)

        val primary = local.signIn(member.email)

        primary.location() shouldBe "/auth/mfa/password"
        primary.session().shouldBeNull()
        apps.ofUser(member, "must_change_password", Boolean::class.javaObjectType) shouldBe true
        apps.signInDetails(member) shouldBe emptyList()

        val opened = mapOf(PRE_SESSION to checkNotNull(primary.preSession()))
        val changed = requiring.mfaStep("password", opened, *passwordChange())
        changed.statusCode shouldBe HTTP_FOUND
        changed.location() shouldBe "/auth/mfa/enroll"
        changed.session().shouldBeNull()
        apps.ofUser(member, "must_change_password", Boolean::class.javaObjectType) shouldBe false
        apps.signInDetails(member) shouldBe emptyList()

        withClue("the pre-session changes the password once") {
            val again = local.mfaStep("password", opened, *passwordChange(from = NEW_PASSWORD, to = "$NEW_PASSWORD-2"))
            again.session().shouldBeNull()
            local.signIn(member.email, NEW_PASSWORD).issuedSession()
        }
    }

    /** R4 control. */
    @Test
    fun `on the local app the session follows a successful password change and nothing earlier`() {
        val member = apps.member(mustChangePassword = true)
        val primary = local.signIn(member.email)
        primary.session().shouldBeNull()
        val opened = mapOf(PRE_SESSION to checkNotNull(primary.preSession()))

        val refused = local.mfaStep("password", opened, *passwordChange(from = "not-the-password"))
        refused.session().shouldBeNull()
        apps.signInDetails(member) shouldBe emptyList()

        val changed = local.mfaStep("password", opened, *passwordChange())
        changed.location() shouldBe "/dashboard"
        local.read(changed.issuedSession()).statusCode shouldBe HTTP_OK
        apps.signInDetails(member).map { it["authenticator_verified"].booleanValue() } shouldBe listOf(false)
    }

    /** R6. */
    @Test
    fun `an enrolled member is challenged only by the app that requires an authenticator`() {
        val member = apps.member()
        val seed = apps.enroll(member)
        val factor = apps.factorRow(member)

        val direct = local.signIn(member.email)
        direct.location() shouldBe "/dashboard"
        claimsOf(direct.issuedSession())["revocation_epoch"].intValue() shouldBe 1
        apps.signInDetails(member).map { it["authenticator_verified"].booleanValue() } shouldBe listOf(false)
        apps.factorEvents(member) shouldBe emptyMap()
        apps.factorRow(member) shouldBe factor

        val primary = requiring.signIn(member.email)
        primary.location() shouldBe "/auth/mfa/challenge"
        primary.session().shouldBeNull()
        val opened = mapOf(PRE_SESSION to checkNotNull(primary.preSession()))
        val answered = requiring.mfaStep("challenge", opened, "code" to E2eMfa.totpCode(seed, E2eMfa.currentStep()))
        answered.location() shouldBe "/dashboard"
        val claims = claimsOf(answered.issuedSession())
        claims["mfa_epoch"].intValue() shouldBe 1
        claims.has("revocation_epoch") shouldBe false
        apps.signInDetails(member).map { it["authenticator_verified"].booleanValue() }.sorted() shouldBe listOf(false, true)
        apps.factorEvents(member) shouldBe mapOf("auth.factor.verified" to 1)
    }

    /** R8, the setting turned on. */
    @Test
    fun `an app that requires an authenticator refuses and clears a session issued without one`() {
        val member = apps.member()
        val session = local.signIn(member.email).issuedSession()
        local.read(session).statusCode shouldBe HTTP_OK

        requiring.read(session).shouldRequireMfa()
        val page = requiring.page(session)
        page.statusCode shouldBe HTTP_FOUND
        checkNotNull(page.location()).substringBefore('?') shouldBe "/login"
        page.session().shouldBeNull()
        withClue("the refusal is about the mode: the session itself is still good where it was issued") {
            local.read(session).statusCode shouldBe HTTP_OK
        }
    }

    /** R8, the setting turned off: MFA sessions, which is what every upgraded installation holds. */
    @Test
    fun `the local app admits a live MFA session and refuses one whose member was recovered before the switch`() {
        val admin = apps.member(admin = true).also(apps::enroll)
        val kept = apps.member().also(apps::enroll)
        val recovered = apps.member().also(apps::enroll)
        val sessions = listOf(kept, recovered).map(apps::mfaSession)
        sessions.forEach { requiring.read(it).statusCode shouldBe HTTP_OK }

        requiring.recover(apps.mfaSession(admin), recovered).statusCode shouldBe HTTP_OK

        local.read(sessions.first()).statusCode shouldBe HTTP_OK
        local.read(sessions.last()).shouldRequireMfa()
    }

    /** R9. */
    @Test
    fun `a workspace switch copies the absence of MFA and reissues nothing for an ended session`() {
        val member = apps.member()
        val workspace = apps.workspaceWith(member to "author")
        val session = local.signIn(member.email).issuedSession()
        val before = claimsOf(session)

        val switched = local.switchTo(session, workspace)
        switched.location() shouldBe "/dashboard"
        val after = claimsOf(switched.issuedSession())
        after["active_workspace"].textValue() shouldBe workspace
        listOf("mfa_at", "mfa_epoch").filter(after::has) shouldBe emptyList()
        after["revocation_epoch"] shouldBe before["revocation_epoch"]
        after["exp"] shouldBe before["exp"]
        requiring.read(switched.issuedSession()).shouldRequireMfa()

        val admin = apps.member(admin = true)
        local.recover(local.signIn(admin.email).issuedSession(), member).statusCode shouldBe HTTP_OK
        listOf(session, switched.issuedSession()).forEach { ended -> local.switchTo(ended, workspace).session().shouldBeNull() }
    }

    /**
     * R10, required mode: a replacement leaves the member's other pending sign-ins open, and the one that then finishes
     * proves the new authenticator. The full session from before the replacement stays refused.
     */
    @Test
    fun `a challenge opened before a replacement finishes with a later code of the new authenticator`() {
        val member = apps.member()
        val seed = apps.enroll(member)
        val pending = requiring.signIn(member.email)
        pending.location() shouldBe "/auth/mfa/challenge"
        val before = apps.mfaSession(member)

        val (replaced, newSeed) = requiring.replaceAuthenticator(before, seed)

        claimsOf(replaced.issuedSession())["mfa_epoch"].intValue() shouldBe 2
        val opened = mapOf(PRE_SESSION to checkNotNull(pending.preSession()))
        val later = checkNotNull(apps.factorRow(member))["last_accepted_step"] as Long + 1
        val finished = requiring.mfaStep("challenge", opened, "code" to E2eMfa.totpCode(newSeed, later))
        finished.location() shouldBe "/dashboard"
        requiring.read(finished.issuedSession()).statusCode shouldBe HTTP_OK
        requiring.read(before).shouldRequireMfa()
    }

    private fun passwordChange(
        from: String = LocalMfaApps.PASSWORD,
        to: String = NEW_PASSWORD,
    ) = arrayOf("currentPassword" to from, "newPassword" to to, "confirmPassword" to to)

    companion object {
        private const val NEW_PASSWORD = "Changed-Sign-In-Password-1417!"

        private lateinit var apps: LocalMfaApps
        private lateinit var local: LocalMfaApp
        private lateinit var requiring: LocalMfaApp

        @JvmStatic
        @BeforeAll
        fun boot() {
            apps = LocalMfaApps(SharedE2e.scratchDatabase("local_sign_in_1417"))
            local = apps.start(DERIVED)
            requiring = apps.start("true")
        }

        @JvmStatic
        @AfterAll
        fun stop() = apps.close()
    }
}
