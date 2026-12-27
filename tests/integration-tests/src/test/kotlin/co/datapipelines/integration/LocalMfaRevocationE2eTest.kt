package co.datapipelines.integration

import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_FORBIDDEN
import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_OK
import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_UNAUTHORIZED
import co.datapipelines.integration.LocalMfaApps.Member
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/**
 * #1417, row R10: on two local development apps that share a database, a recovery, a host bootstrap and a replacement end
 * every session the member held before, whether or not it claims MFA. The first app performs the change; the second, which
 * learns of it only from the database, refuses the session and cuts its open stream.
 */
class LocalMfaRevocationE2eTest {
    @Test
    fun `an assisted recovery by an administrator without MFA ends the member's sessions and streams on the other server`() {
        targets().forEach { target ->
            endsSessionsOf(target) { first.recover(adminSession, target.member).statusCode shouldBe HTTP_OK }
        }
    }

    @Test
    fun `dp-admin mfa-bootstrap ends the member's sessions and streams`() {
        targets().forEach { target ->
            endsSessionsOf(target) {
                val run =
                    DpAdminCli.run(
                        args = arrayOf("mfa-bootstrap", "--member", target.member.id.toString()),
                        db = db,
                        extraProps = mapOf("datapipelines.db.encryption-key" to apps.encryptionKey),
                    )
                run.exitCode shouldBe 0
            }
        }
    }

    @Test
    fun `a replacement ends the session it was made with and reissues one that claims MFA at the new epoch`() {
        listOf(false, true).forEach { claimsMfa ->
            withClue("session claims MFA: $claimsMfa") {
                val member = apps.member()
                val seed = apps.enroll(member)
                val before = if (claimsMfa) apps.mfaSession(member) else first.signIn(member.email).issuedSession()
                second.read(before).statusCode shouldBe HTTP_OK

                val (replaced, _) = first.replaceAuthenticator(before, seed)

                second.read(before).shouldRequireMfa()
                val claims = claimsOf(replaced.issuedSession())
                claims["mfa_epoch"].intValue() shouldBe 2
                claims.has("mfa_at") shouldBe true
                claims.has("revocation_epoch") shouldBe false
                second.read(replaced.issuedSession()).statusCode shouldBe HTTP_OK
            }
        }
    }

    @Test
    fun `a member without an authenticator cannot replace one, and a viewer cannot recover anyone`() {
        val member = apps.member()
        val workspace = apps.workspaceWith(member to "viewer")
        val session = first.switchTo(first.signIn(member.email).issuedSession(), workspace).issuedSession()

        val replacement =
            first.mfaStep(
                "replace",
                mapOf(E2eSession.COOKIE to session),
                "stage" to "start",
                "currentPassword" to LocalMfaApps.PASSWORD,
                "currentCode" to "000000",
            )
        replacement.location() shouldBe "/login?error=mfa_required"
        apps.factorRow(member).shouldBeNull()

        val target = apps.member()
        val refused = first.recover(session, target)
        refused.statusCode shouldBe HTTP_FORBIDDEN
        refused.jsonPath().getString("error.code") shouldBe "auth.role_required"
        apps.factorRow(target).shouldBeNull()
    }

    private class Target(
        val label: String,
        val member: Member,
        val session: String,
        val workspace: String,
    )

    /** One member who signed in without MFA, and one who holds a session that claims it. */
    private fun targets(): List<Target> {
        val plain = apps.member()
        val enrolled = apps.member().also(apps::enroll)
        val workspace = apps.workspaceWith(admin to "workspace_admin", plain to "author", enrolled to "author")
        return listOf(
            Target("without MFA", plain, first.switchTo(first.signIn(plain.email).issuedSession(), workspace).issuedSession(), workspace),
            Target("with MFA claims", enrolled, apps.mfaSession(enrolled, workspace), workspace),
        )
    }

    private fun endsSessionsOf(
        target: Target,
        revoke: () -> Unit,
    ) = withClue("a session ${target.label}") {
        val owner = second.switchTo(adminSession, target.workspace).issuedSession()
        SlowPipeline(second, owner, target.workspace).streamedTo(target.session) { stream ->
            second.read(target.session).statusCode shouldBe HTTP_OK
            stream.heartbeat() shouldBe true

            revoke()

            assertSoftly {
                withClue("the open stream's next heartbeat") { stream.heartbeat() shouldBe false }
                withClue("the old cookie") { second.read(target.session).statusCode shouldBe HTTP_UNAUTHORIZED }
            }
            stream.shouldEndRevoked()
        }
        second.read(target.session).shouldRequireMfa()
        second.switchTo(target.session, target.workspace).session().shouldBeNull()

        val again = second.signIn(target.member.email)
        again.location() shouldBe "/dashboard"
        second.read(again.issuedSession()).statusCode shouldBe HTTP_OK
    }

    companion object {
        private val db = SharedE2e.scratchDatabase("local_mfa_revocation_1417")
        private lateinit var apps: LocalMfaApps
        private lateinit var first: LocalMfaApp
        private lateinit var second: LocalMfaApp
        private lateinit var admin: Member
        private lateinit var adminSession: String

        @JvmStatic
        @BeforeAll
        fun boot() {
            apps = LocalMfaApps(db)
            first = apps.start(DERIVED)
            second = apps.start(DERIVED)
            admin = apps.member(admin = true)
            // The administrator signs in without MFA too, so the recovery is authorized by such a session.
            adminSession = first.signIn(admin.email).issuedSession()
        }

        @JvmStatic
        @AfterAll
        fun stop() = apps.close()
    }
}
