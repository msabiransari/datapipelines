package co.datapipelines.browser

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.microsoft.playwright.options.Cookie
import com.microsoft.playwright.options.SameSiteAttribute
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.net.URLEncoder
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Instant
import java.util.Base64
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

    @Test
    fun `redacted page assertion failure omits the guarded markup`() {
        val sentinel = "SYNTHETIC-GUARDED-MARKUP"
        val failure =
            shouldThrow<AssertionError> {
                assertRedactedPageContains("<p>$sentinel</p>", "public marker", "synthetic page")
            }
        failure.message.orEmpty().contains(sentinel) shouldBe false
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

        // #1237 r8 D12: what a browser holds four and a half minutes after sign-in — the same
        // cookie with 30 s left. A successful start renews it for the server's five minutes.
        val heldTx = ageTransactionCookie(secondsLeft = 30L)
        page.fill("input[name='enrollmentToken']", enrollToken)
        page.click("form[action='/auth/mfa/enroll'] button[type=submit]")
        page.locator("#mfa-manual-secret").waitFor()
        assertTransactionCookieRenewed(heldTx)
        val secret = page.locator("#mfa-manual-secret").innerText().replace(Regex("\\s+"), "")
        assertDisplayedQr(email, secret)

        // Wrong code retry screen never re-displays the secret or QR.
        assertBrowserCodePattern(page, "#mfa-enroll-code")
        page.fill("#mfa-enroll-code", codeRejectedAt(Instant.now().epochSecond / 30L, secret))
        page.click("form[action='/auth/mfa/enroll'] button[type=submit]")
        page.locator("[role='alert']").waitFor()
        page.locator("#mfa-manual-secret").count() shouldBe 0
        page.locator(".app-mfa-qr").count() shouldBe 0

        assertBrowserCodePattern(page, "#mfa-enroll-retry-code")
        val enrollStep = Instant.now().epochSecond / 30L - 1L
        page.fill("#mfa-enroll-retry-code", totpCode(secret, enrollStep))
        page.click("form[action='/auth/mfa/enroll'] button[type=submit]")
        landOnDashboard()
        return secret
    }

    /** Rewrites the browser's `dp_mfa_tx` with the same value and attributes and [secondsLeft] to live; returns its value. */
    private fun ageTransactionCookie(secondsLeft: Long): String {
        val context = page.context()
        val held = context.cookies(mfaEnrollUrl()).single { it.name == MFA_TX_COOKIE }
        context.addCookies(
            listOf(
                Cookie(MFA_TX_COOKIE, held.value)
                    .setDomain(held.domain)
                    .setPath(held.path)
                    .setHttpOnly(held.httpOnly)
                    .setSecure(held.secure)
                    .setSameSite(held.sameSite)
                    .setExpires((Instant.now().epochSecond + secondsLeft).toDouble()),
            ),
        )
        val aged = context.cookies(mfaEnrollUrl()).single { it.name == MFA_TX_COOKIE }
        (aged.expires <= Instant.now().epochSecond + secondsLeft.toDouble()) shouldBe true
        return held.value
    }

    private fun assertTransactionCookieRenewed(heldValue: String) {
        val renewed = page.context().cookies(mfaEnrollUrl()).single { it.name == MFA_TX_COOKIE }
        withClue("dp_mfa_tx after a successful start (value never printed)") {
            (renewed.value == heldValue) shouldBe true
            (renewed.expires >= Instant.now().epochSecond + RENEWED_AT_LEAST_SECONDS.toDouble()) shouldBe true
            renewed.httpOnly shouldBe true
            renewed.sameSite shouldBe SameSiteAttribute.LAX
            renewed.path shouldBe "/auth/mfa"
        }
    }

    private fun mfaEnrollUrl(): String = "$baseUrl/auth/mfa/enroll"

    private fun performVoluntaryReplacement(
        email: String,
        password: String,
        oldSecret: String,
    ): String {
        // C6 + C13: start replacement, click Cancel to land on /settings, then start again,
        // hit the retry screen with one derived wrong code, and complete.
        page.navigate("$baseUrl/settings")
        page.locator("a[href='/auth/mfa/replace']").click()
        page.waitForURL("**/auth/mfa/replace")
        assertBrowserCodePattern(page, "#mfa-replace-current-code")
        val nowStep = Instant.now().epochSecond / 30L
        page.fill("input[name='currentPassword']", password)
        page.fill("input[name='currentCode']", totpCode(oldSecret, nowStep))
        page.click("form[action='/auth/mfa/replace'] button[type=submit]")
        page.locator("#mfa-manual-secret").waitFor()
        page.click("form.app-mfa-cancel-form button[type=submit]")
        page.waitForURL("**/settings")

        page.locator("a[href='/auth/mfa/replace']").click()
        page.waitForURL("**/auth/mfa/replace")
        page.fill("input[name='currentPassword']", password)
        page.fill("input[name='currentCode']", totpCode(oldSecret, nowStep + 1L))
        page.click("form[action='/auth/mfa/replace'] button[type=submit]")
        page.locator("#mfa-manual-secret").waitFor()
        val newSecret = page.locator("#mfa-manual-secret").innerText().replace(Regex("\\s+"), "")
        (newSecret != oldSecret) shouldBe true
        assertDisplayedQr(email, newSecret)
        assertBrowserCodePattern(page, "#mfa-replace-new-code")

        page.fill("#mfa-replace-new-code", codeRejectedAt(nowStep, newSecret))
        page.click("form[action='/auth/mfa/replace'] button.ds-button-primary")
        page.locator("[role='alert']").waitFor()
        assertBrowserCodePattern(page, "#mfa-replace-retry-code")
        page.locator("form.app-mfa-cancel-form input[name='stage'][value='cancel']").count() shouldBe 1

        page.fill("#mfa-replace-retry-code", totpCode(newSecret, nowStep))
        page.click("form[action='/auth/mfa/replace'] button.ds-button-primary")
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
            throw AssertionError("QR payload does not match the displayed authenticator setup URI (values redacted)")
        }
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
            assertBrowserCodePattern(fresh.page, "#mfa-challenge-code")
            val oldCode = oldFactorCodeRejectedByNew(step, oldSecret, newSecret)
            fresh.page.fill("#mfa-challenge-code", oldCode)
            fresh.page.click("form[action='/auth/mfa/challenge'] button[type=submit]")
            fresh.page.locator("[role='alert']").waitFor()
            assertRedactedPageContains(fresh.page.content(), "Invalid verification code", "old-factor challenge response")

            fresh.page.fill("#mfa-challenge-code", totpCode(newSecret, step))
            fresh.page.click("form[action='/auth/mfa/challenge'] button[type=submit]")
            landOnDashboard(fresh.page)
        } finally {
            fresh.close()
        }
    }

    /** #1237 r9 C13: verifies browser v-flag compilation and native constraint validity for one code input. */
    private fun assertBrowserCodePattern(
        targetPage: com.microsoft.playwright.Page,
        selector: String,
    ) {
        val report =
            targetPage.evaluate(
                """
                (sel) => {
                  const input = document.querySelector(sel);
                  if (!input) return { found: false };
                  let vFlagOk = true;
                  try { new RegExp(input.pattern, 'v'); } catch (e) { vFlagOk = false; }
                  const prev = input.value;
                  const check = (val) => {
                    input.value = val;
                    return { valid: input.validity.valid, patternMismatch: input.validity.patternMismatch };
                  };
                  const results = {
                    found: true,
                    vFlagOk,
                    okPlain: check('123456'),
                    okSpace: check('123 456'),
                    badAlpha: check('12345a'),
                    badDash: check('12-3456'),
                    badSeven: check('1234567'),
                  };
                  input.value = prev;
                  return results;
                }
                """.trimIndent(),
                selector,
            ) as Map<*, *>
        withClue("browser pattern validation for $selector") {
            report["found"] shouldBe true
            report["vFlagOk"] shouldBe true
            (report["okPlain"] as Map<*, *>)["valid"] shouldBe true
            (report["okSpace"] as Map<*, *>)["valid"] shouldBe true
            (report["badAlpha"] as Map<*, *>)["patternMismatch"] shouldBe true
            (report["badDash"] as Map<*, *>)["patternMismatch"] shouldBe true
            (report["badSeven"] as Map<*, *>)["patternMismatch"] shouldBe true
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
        private const val MFA_TX_COOKIE = "dp_mfa_tx"

        /** Five minutes from the start, less a margin for the page round trip. */
        private const val RENEWED_AT_LEAST_SECONDS = 240L
        private val VIEW_BOX = Regex("""viewBox="0 0 (\d+) \1"""")
    }
}
