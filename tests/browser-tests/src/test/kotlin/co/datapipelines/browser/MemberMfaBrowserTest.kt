package co.datapipelines.browser

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.net.URLEncoder
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.imageio.ImageIO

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
        walkCeremony(uniqueEmail("mfa-journey"))
    }

    @Test
    fun `enrollment and replacement render a scannable QR for a 177-character address`() {
        val email =
            uniqueEmail("mfa-long").substringBefore('@').padEnd(60, 'a') +
                "@" + "b".repeat(55) + "." + "c".repeat(55) + ".test"
        email.length shouldBe 177
        walkCeremony(email)
    }

    private fun walkCeremony(email: String) {
        // Tracing this ceremony would save the one-time setup material to disk.
        val password = generatedPassword("mfa")
        seedLocalUser(email, password, mustChange = false, seedAuthenticator = false)
        val enrollToken = insertEnrollmentAuthorization(email)

        val enrolledSecret = performFirstEnrollment(email, password, enrollToken)
        val replacedSecret = performVoluntaryReplacement(email, password, enrolledSecret)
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
        val secret = page.locator("#mfa-manual-secret").innerText().replace(Regex("\\s+"), "")
        assertDisplayedQr(email, secret)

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
        email: String,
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
        assertDisplayedQr(email, newSecret)
        page.fill("input[name='code']", totpCode(newSecret, nowStep))
        page.click("form[action='/auth/mfa/replace'] button[type=submit]")
        page.waitForURL("**/settings?ok=mfa_replaced")
        return newSecret
    }

    private fun assertDisplayedQr(
        email: String,
        key: String,
    ) {
        val qr = page.locator(".app-mfa-qr")
        val source = checkNotNull(qr.getAttribute("src")) { "Setup QR has no image source" }
        source.startsWith(DATA_PREFIX) shouldBe true
        val svg = Base64.getDecoder().decode(source.removePrefix(DATA_PREFIX)).toString(Charsets.UTF_8)
        val dimension = checkNotNull(VIEW_BOX.find(svg)) { "QR SVG has no viewBox" }.groupValues[1].toInt()
        val width = checkNotNull(qr.boundingBox()) { "Setup QR has no rendered box" }.width
        check(width / dimension >= 3) { "Setup QR width $width px for $dimension modules" }

        val image = checkNotNull(ImageIO.read(qr.screenshot().inputStream())) { "Unreadable QR screenshot" }
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width, image.height, pixels)))
        val decoded =
            try {
                QRCodeReader().decode(bitmap).text
            } catch (_: ReaderException) {
                null
            }
        val encodedEmail = URLEncoder.encode(email, Charsets.UTF_8).replace("+", "%20")
        val expected =
            "otpauth://totp/Datapipelines:$encodedEmail?secret=$key" +
                "&issuer=Datapipelines&algorithm=SHA1&digits=6&period=30"
        assertPayload(expected, decoded)
        assertPayload(page.locator("#mfa-otpauth-uri").innerText(), decoded)
    }

    private fun assertPayload(
        expected: String,
        decoded: String?,
    ) {
        if (expected != decoded) {
            throw AssertionError("QR payload mismatch: expected ${fingerprint(expected)}, decoded ${fingerprint(decoded)}")
        }
    }

    private fun fingerprint(text: String?): String {
        if (text == null) return "no symbol"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return "${bytes.size} bytes, SHA-256 $digest"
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

    companion object {
        private const val DATA_PREFIX = "data:image/svg+xml;base64,"
        private val VIEW_BOX = Regex("""viewBox="0 0 (\d+) \1"""")
    }
}
