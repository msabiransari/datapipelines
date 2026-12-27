package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

/** #1417, rows R2 and R11: the authenticator setting through the application's real start. */
@ExtendWith(OutputCaptureExtension::class)
internal class LocalMfaStartupTest : ProviderUpgradeStartupBed() {
    @Test
    fun `turning MFA off outside the local case refuses the start and names the key and the three conditions`() {
        val url = SharedPostgres.scratchDatabase("local_mfa_refused")
        MetadataLogins.provision(url, postgres.username, postgres.password)

        val failure = shouldThrow<Exception> { mode(url, "$KEY=false", "datapipelines.env=staging", "datapipelines.posture=development") }

        val messages = generateSequence<Throwable>(failure) { it.cause }.joinToString { it.message.orEmpty() }
        messages shouldContain
            "$KEY=false is accepted only when datapipelines.env is 'local', datapipelines.posture is 'development' and " +
            "datapipelines.auth.base-url is a loopback URL"
    }

    @Test
    fun `the derived default starts without MFA, says so once and survives a stored configuration older than the key`(
        output: CapturedOutput,
    ) {
        val url = SharedPostgres.scratchDatabase("local_mfa_derived")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        val derived = arrayOf("$KEY=", "datapipelines.auth.base-url=http://localhost:8080/$PATH_CANARY?q=$QUERY_CANARY")

        mode(url, *derived) shouldBe "NOT_REQUIRED"

        val warning = output.all.lines().single { EVENT in it }
        warning shouldContain "key=$KEY env=local posture=development base_url_host=localhost "
        warning shouldNotContain PATH_CANARY
        warning shouldNotContain QUERY_CANARY

        forgetTheKey(url)
        mode(url, *derived) shouldBe "NOT_REQUIRED"
        storedSteps(url) shouldBe 1L
        output.all.lines().count { EVENT in it } shouldBe 2
    }

    @Test
    fun `a local app that requires MFA starts and logs nothing about it`(output: CapturedOutput) {
        val url = SharedPostgres.scratchDatabase("local_mfa_required")
        MetadataLogins.provision(url, postgres.username, postgres.password)

        mode(url, "$KEY=true") shouldBe "REQUIRED"

        output.all shouldNotContain EVENT
    }

    /** Boots the application with [overrides] on top of the bed's settings, reads the mode it runs in, and stops it. */
    private fun mode(
        url: String,
        vararg overrides: String,
    ): String {
        val replaced = overrides.map { "--${it.substringBefore('=')}=" }
        val kept = settings(url, business = false).filter { setting -> replaced.none { setting.startsWith(it) } }
        val args = (kept + overrides.map { "--$it" }).toTypedArray()
        return SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*args).use { it.getBean("managementMfaMode").toString() }
    }

    /** Leaves the stored configuration as a build without the key wrote it. */
    private fun forgetTheKey(url: String) {
        owner(url).update("DELETE FROM public.system_config_settings WHERE key = ?", KEY) shouldBe 1
        owner(url).update("UPDATE public.system_config_revisions SET versions_json = versions_json - CAST(? AS text)", KEY) shouldBe 1
    }

    private fun storedSteps(url: String) = count(owner(url), "public.system_config_settings WHERE key = '$KEY'")

    private companion object {
        const val KEY = "datapipelines.auth.mfa.required"
        const val EVENT = "event=config.mfa_not_required"
        const val PATH_CANARY = "path-canary"
        const val QUERY_CANARY = "query-canary"
    }
}
