package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * The upgrade preview as an operator runs it (#1361): `scripts/dp-admin config-preflight` over the built jar, in a directory
 * outside the checkout, with the restricted runtime login and the settings this build ships. The store is the last schema before
 * the configuration tables, and then the same store after that jar has started on it. No run may change a row or the schema.
 */
class ConfigurationPreflightPackagedIntegrationTest {
    @TempDir
    lateinit var outside: Path

    @Test
    fun `the packaged preview reports an import, then an upgrade, and changes neither store`() {
        outside.toRealPath().startsWith(PackagedDpAdmin.repoRoot().toPath().toRealPath()) shouldBe false
        val installation = UpgradeInstallation.preModule("packaged")
        val database = installation.database
        val row = """{"key":"datapipelines.ui.actively-developed-days","version":1,"policy":"BOTH","input":14,"proposed":14}"""
        preview(database, 0, """{"mode":"import","changes":[$row],"errors":[]}""" + "\n")

        val settings = database.bootProperties()
        ConfigurationBootProcess.jar(outside, settings, settings.getValue("spring.datasource.password")).use { it.awaitReady() }
        requireNotNull(database.head()).revision shouldBe 1L
        preview(database, 0, """{"mode":"upgrade","changes":[],"errors":[]}""" + "\n")

        preview(database, 2, "", "input.yml").stderr shouldContain "  dp-admin config-preflight"
        database.migrator.update("DELETE FROM public.system_config_state") shouldBe 1
        preview(database, 1, "").stderr shouldContain "(missing_singleton)"
    }

    private fun preview(
        database: ConfigurationBootDatabase,
        exit: Int,
        stdout: String,
        vararg more: String,
    ): DpAdminCli.Result {
        val before = metadataFingerprint(database)
        val result = PackagedDpAdmin.run(database.database, "config-preflight", *more, directory = outside)
        withClue("stderr: ${result.stderr}") {
            result.stdout shouldBe stdout
            result.exitCode shouldBe exit
        }
        result.stderr shouldNotContain database.database.jdbcUrl
        withClue("the preview changed the metadata database") { metadataFingerprint(database) shouldBe before }
        return result
    }
}
