package co.datapipelines.browser

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Browser acceptance suite for management member MFA (#1237, dp-auth-spec §§4, 8):
 * 1. First-time enrollment: blank GET (no secret/QR) -> authorized start (SVG data-URI QR + manual key) ->
 *    wrong code hides secret on retry -> verified TOTP activates factor and opens `/dashboard`
 * 2. Challenge sign-in on a fresh browser context -> verified TOTP opens `/dashboard`
 * 3. Voluntary replacement from `/settings` -> `/auth/mfa/replace` -> new QR/manual key -> verified new TOTP ->
 *    old factor rejected and new factor accepted on subsequent sign-in
 * Zero CSP violations across every MFA page are automatically enforced by [BrowserSuite.closePage].
 */
class MemberMfaBrowserTest : BrowserSuite() {
    @Test
    fun `first enrollment, challenge sign-in, and voluntary replacement work end to end in Chromium with zero CSP violations`() {
        startTrace()
        val email = uniqueEmail("mfa-journey")
        val password = generatedPassword("mfa")
        seedLocalUser(email, password, mustChange = false, seedAuthenticator = false)
        val enrollToken = insertEnrollmentAuthorization(email)

        val enrolledSecret = performFirstEnrollment(email, password, enrollToken)
        val replacedSecret = performVoluntaryReplacement(password, enrolledSecret)
        verifyReplacedFactorOnFreshSignIn(email, password, enrolledSecret, replacedSecret)
    }

    private fun performFirstEnrollment(
        email: String,
        password: String,
        enrollToken: String,
    ): String {
        page.navigate("$baseUrl/login")
        page.fill("#login-email", email)
        page.fill("#login-password", password)
        page.click("form button[type=submit]")
        page.waitForURL("**/auth/mfa/enroll")
        page.locator("#mfa-manual-secret").count() shouldBe 0
        page.locator(".app-mfa-qr").count() shouldBe 0

        page.fill("input[name='enrollmentToken']", enrollToken)
        page.click("form[action='/auth/mfa/enroll'] button[type=submit]")
        page.locator("#mfa-manual-secret").waitFor()
        val qrSrc = page.locator(".app-mfa-qr").getAttribute("src") ?: ""
        qrSrc shouldStartWith "data:image/svg+xml;base64,"
        val secret = page.locator("#mfa-manual-secret").innerText().replace(Regex("\\s+"), "")

        // Wrong code retry screen never re-displays the secret or QR.
        page.fill("#mfa-enroll-code", "000000")
        page.click("form[action='/auth/mfa/enroll'] button[type=submit]")
        page.locator("[role='alert']").waitFor()
        page.locator("#mfa-manual-secret").count() shouldBe 0
        page.locator(".app-mfa-qr").count() shouldBe 0

        val enrollStep = Instant.now().epochSecond / 30L
        page.fill("#mfa-enroll-retry-code", totpCode(secret, enrollStep))
        page.click("form[action='/auth/mfa/enroll'] button[type=submit]")
        landOnDashboard()
        return secret
    }

    private fun performVoluntaryReplacement(
        password: String,
        oldSecret: String,
    ): String {
        page.navigate("$baseUrl/settings")
        page.locator("a[href='/auth/mfa/replace']").click()
        page.waitForURL("**/auth/mfa/replace")
        val nowStep = Instant.now().epochSecond / 30L
        page.fill("input[name='currentPassword']", password)
        page.fill("input[name='currentCode']", totpCode(oldSecret, nowStep + 1L))
        page.click("form[action='/auth/mfa/replace'] button[type=submit]")
        page.locator("#mfa-manual-secret").waitFor()
        val newSecret = page.locator("#mfa-manual-secret").innerText().replace(Regex("\\s+"), "")
        (newSecret != oldSecret) shouldBe true
        page.fill("input[name='code']", totpCode(newSecret, nowStep))
        page.click("form[action='/auth/mfa/replace'] button[type=submit]")
        page.waitForURL("**/settings?ok=mfa_replaced")
        return newSecret
    }

    private fun verifyReplacedFactorOnFreshSignIn(
        email: String,
        password: String,
        oldSecret: String,
        newSecret: String,
    ) {
        val fresh = newSession()
        try {
            fresh.page.navigate("$baseUrl/login")
            fresh.page.fill("#login-email", email)
            fresh.page.fill("#login-password", password)
            fresh.page.click("form button[type=submit]")
            fresh.page.waitForURL("**/auth/mfa/challenge")

            val step = Instant.now().epochSecond / 30L + 1L
            fresh.page.fill("#mfa-challenge-code", totpCode(oldSecret, step))
            fresh.page.click("form[action='/auth/mfa/challenge'] button[type=submit]")
            fresh.page.locator("[role='alert']").waitFor()
            fresh.page.content() shouldContain "Invalid verification code"

            fresh.page.fill("#mfa-challenge-code", totpCode(newSecret, step))
            fresh.page.click("form[action='/auth/mfa/challenge'] button[type=submit]")
            landOnDashboard(fresh.page)
        } finally {
            fresh.close()
        }
    }

    private fun insertEnrollmentAuthorization(email: String): String {
        val raw = Base64.getUrlEncoder().withoutPadding().encodeToString(UUID.randomUUID().toString().toByteArray(Charsets.UTF_8))
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        DriverManager
            .getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)
            .use { connection ->
                connection
                    .prepareStatement(
                        """
                        INSERT INTO public.member_mfa_enrollment_authorizations (
                            id, token_digest, member_id, issued_by, issued_via, expires_at
                        )
                        SELECT ?, ?, id, NULL, 'host_bootstrap', NOW() + INTERVAL '15 minutes'
                        FROM public.users
                        WHERE email = ?
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setObject(1, UUID.randomUUID())
                        ps.setString(2, digest)
                        ps.setString(3, email.lowercase())
                        ps.executeUpdate()
                    }
            }
        return raw
    }
}
