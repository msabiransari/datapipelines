package co.datapipelines.config

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * #1417 R1: when management sign-in may run without an authenticator, as the whole table of environment, posture,
 * base URL and setting. Each input carries its own expected reading, written here by hand rather than derived.
 */
class ManagementMfaRulesTest {
    private data class Env(
        val declared: String?,
        val alias: String?,
        val isLocal: Boolean,
    )

    private val envs =
        listOf(
            Env(declared = null, alias = null, isLocal = true),
            Env(declared = "local", alias = null, isLocal = true),
            Env(declared = "staging", alias = null, isLocal = false),
            // The old key still names the deployment while the new one sits on its default.
            Env(declared = "local", alias = "staging", isLocal = false),
        )

    /** posture → whether it is development when the environment is local. */
    private val postures = mapOf(null to true, "development" to true, "hardened" to false)

    /** base URL → whether its host is loopback. */
    private val baseUrls =
        mapOf(
            "http://localhost:8080" to true,
            "http://127.0.0.1" to true,
            "http://127.8.9.10:8080" to true,
            "http://[::1]:8080" to true,
            "https://localhost" to true,
            null to false,
            "" to false,
            "http://local host:8080" to false,
            "localhost:8080" to false,
            "http://localhost.example.com" to false,
            "http://127.example.com" to false,
            "http://127.0.0.256" to false,
            "http://[::2]:8080" to false,
            "http://0.0.0.0:8080" to false,
            "https://dp.example.com" to false,
            "http://user@localhost:8080" to false,
        )

    @Test
    fun `MFA is off only for a local development app on a loopback URL that does not ask for it`() {
        var notRequired = 0
        forEachRow { env, posture, baseUrl, localCase ->
            // Empty: derived. The local case runs without MFA, everything else with it, and both start.
            listOf(null, "", " ").forEach { empty ->
                val derived = judge(env, posture, baseUrl, setting = empty)
                derived.required shouldBe !localCase
                derived.violations.shouldBeEmpty()
                derived.warnings shouldHaveSize (if (localCase) 1 else 0)
                if (!derived.required) notRequired++
            }
            // true: required anywhere, silently.
            judge(env, posture, baseUrl, setting = "true") shouldBe Judged(true, emptyList(), emptyList())
            // false: accepted in the local case, one refusal naming the key anywhere else.
            val off = judge(env, posture, baseUrl, setting = "false")
            off.required shouldBe !localCase
            off.violations shouldHaveSize (if (localCase) 0 else 1)
            off.violations.forEach { refusal ->
                refusal shouldContain "datapipelines.auth.mfa.required"
                refusal shouldContain "datapipelines.posture"
                refusal shouldContain "datapipelines.auth.base-url"
            }
            // Anything else: refused everywhere, the local case included.
            listOf("no", "0", "off", "FALSE", "false,true").forEach { junk ->
                val refused = judge(env, posture, baseUrl, setting = junk)
                refused.required shouldBe true
                refused.violations.single() shouldContain "datapipelines.auth.mfa.required must be true, false or empty"
            }
        }
        // 2 local environments x 2 development postures x 5 loopback URLs x 3 spellings of empty.
        notRequired shouldBe 60
    }

    @Test
    fun `user info alone turns a loopback URL into one that requires MFA`() {
        val plain = ConfigSnapshots.valid().copy(authBaseUrl = "http://localhost:8080")
        val withUser = plain.copy(authBaseUrl = "http://user@localhost:8080")

        ManagementMfaRules.decide(plain).required shouldBe false
        ManagementMfaRules.decide(withUser).required shouldBe true
        ConfigValidator.validate(plain.copy(authMfaRequired = "false")).violations.shouldBeEmpty()
        ConfigValidator.validate(withUser.copy(authMfaRequired = "false")).violations.single() shouldContain
            "datapipelines.auth.mfa.required=false is accepted only when"
    }

    @Test
    fun `the startup line names the host of the base URL and nothing else of it`() {
        val snapshot = ConfigSnapshots.valid().copy(authBaseUrl = "http://localhost:8080/some-path?marker=shown")
        val line = ConfigValidator.validate(snapshot).warnings.single { "config.mfa_not_required" in it }

        line shouldContain "key=datapipelines.auth.mfa.required"
        line shouldContain "env=local"
        line shouldContain "posture=development"
        line shouldContain "base_url_host=localhost "
        line shouldNotContain "some-path"
        line shouldNotContain "marker"
        line shouldNotContain "8080"
    }

    private data class Judged(
        val required: Boolean,
        val violations: List<String>,
        val warnings: List<String>,
    )

    private fun judge(
        env: Env,
        posture: String?,
        baseUrl: String?,
        setting: String?,
    ): Judged {
        val snapshot =
            ConfigSnapshots.valid().copy(
                env = env.declared,
                deploymentName = env.alias,
                posture = posture,
                authBaseUrl = baseUrl,
                authMfaRequired = setting,
            )
        val violations = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        ManagementMfaRules.checkManagementMfaRequired(snapshot, violations, warnings)
        return Judged(ManagementMfaRules.decide(snapshot).required, violations, warnings)
    }

    private fun forEachRow(assert: (Env, String?, String?, Boolean) -> Unit) {
        envs.forEach { env ->
            postures.forEach { (posture, isDevelopment) ->
                baseUrls.forEach { (baseUrl, isLoopback) ->
                    withClue("env=$env posture=$posture baseUrl=$baseUrl") {
                        assert(env, posture, baseUrl, env.isLocal && isDevelopment && isLoopback)
                    }
                }
            }
        }
    }
}
