package co.datapipelines.config

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * Unit tests for [AuthOAuthRules] (#1237, dp-auth-spec §4): MFA per-account rate-limit validation
 * and `datapipelines.auth.oauth.enabled` origin gate.
 */
class AuthOAuthRulesTest {
    @Test
    fun `refuses non-positive or out-of-range mfa-per-account whether oauth is enabled or disabled`() {
        listOf("0", "-1", "abc", "10001").forEach { bad ->
            val report = ConfigValidator.validate(ConfigSnapshots.valid().copy(oauthMfaPerAccount = bad))
            report.violations.shouldHaveSize(1)
            report.violations.single() shouldContain "datapipelines.auth.oauth.mfa-per-account"
        }

        ConfigValidator.validate(ConfigSnapshots.valid().copy(oauthMfaPerAccount = "5")).violations.shouldBeEmpty()
    }

    @Test
    fun `oauth disabled imposes no base-url HTTPS requirement while oauth enabled requires explicit https origin`() {
        val disabled = ConfigSnapshots.valid().copy(oauthEnabled = false, authBaseUrl = null)
        ConfigValidator.validate(disabled).violations.shouldBeEmpty()

        val missingOrigin = ConfigSnapshots.valid().copy(oauthEnabled = true, authBaseUrl = null)
        ConfigValidator.validate(missingOrigin).violations.single() shouldContain "datapipelines.auth.oauth.enabled=true"

        val httpOrigin = ConfigSnapshots.valid().copy(oauthEnabled = true, authBaseUrl = "http://localhost:8080")
        ConfigValidator.validate(httpOrigin).violations.single() shouldContain "https://"

        val pathOrigin = ConfigSnapshots.valid().copy(oauthEnabled = true, authBaseUrl = "https://app.example.com/sub")
        ConfigValidator.validate(pathOrigin).violations.single() shouldContain "no path"

        val validHttps = ConfigSnapshots.valid().copy(oauthEnabled = true, authBaseUrl = "https://app.example.com")
        ConfigValidator.validate(validHttps).violations.shouldBeEmpty()
    }
}
