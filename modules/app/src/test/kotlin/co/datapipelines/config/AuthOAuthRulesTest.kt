package co.datapipelines.config

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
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
    fun `each protocol lifetime and budget accepts its inclusive bounds and refuses the values beyond them`() {
        val bounds =
            mapOf(
                "transaction-ttl-seconds" to (60 to 900),
                "code-ttl-seconds" to (30 to 600),
                "authorize-per-ip" to (1 to 10_000),
                "token-per-client" to (1 to 10_000),
            )
        for ((suffix, range) in bounds) {
            for (oauthEnabled in listOf(false, true)) {
                val base = ConfigSnapshots.valid().copy(oauthEnabled = oauthEnabled, authBaseUrl = "https://app.example.com")
                listOf(range.first, range.second).forEach { good ->
                    val snapshot = base.copy(oauthProtocolBounds = mapOf(suffix to good.toString()))
                    ConfigValidator.validate(snapshot).violations.shouldBeEmpty()
                }
                listOf((range.first - 1).toString(), (range.second + 1).toString(), "-1", "ten", "1.5").forEach { bad ->
                    val report = ConfigValidator.validate(base.copy(oauthProtocolBounds = mapOf(suffix to bad)))
                    report.violations.single() shouldContain "datapipelines.auth.oauth.$suffix is '$bad'"
                }
            }
        }
    }

    @Test
    fun `the protocol keys are read from the environment by their full names and an unset key is not judged`() {
        val environment = mapOf("datapipelines.auth.oauth.code-ttl-seconds" to "5")
        val read = AuthOAuthRules.readProtocolBounds(environment::get)
        read shouldBe mapOf("code-ttl-seconds" to "5")
        ConfigValidator.validate(ConfigSnapshots.valid().copy(oauthProtocolBounds = read)).violations.shouldHaveSize(1)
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
