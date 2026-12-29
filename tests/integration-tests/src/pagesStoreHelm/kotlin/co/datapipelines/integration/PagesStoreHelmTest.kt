package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Live Kind/Helm rehearsal against the disposable `dp1350` fixture (`pagesStoreHelmTest`, #1350):
 * - `receiverRestartsInPlace` with live helper own-Pod GET `200` vs sibling/list `403` and peak charge = 1
 * - Input-withholding refusals (`uploadCycleSeconds` omitted on enrolled, `DP_PAGES_STORE_JVM_TMPDIR` refused)
 * - Uses shared `custody-fixture.sh` via literal `"bash"` (zero direct JVM launches).
 */
class PagesStoreHelmTest {
    private fun repoScript(): Path {
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val script = root.resolve("tests/integration-tests/src/test/resources/pages-store/custody-fixture.sh")
        check(Files.isRegularFile(script)) { "Missing $script" }
        return script
    }

    private fun runFixture(vararg args: String): Pair<Int, String> {
        val proc =
            ProcessBuilder(listOf("bash", repoScript().toString()) + args)
                .redirectErrorStream(true)
                .start()
        proc.outputStream.close()
        proc.waitFor(180, TimeUnit.SECONDS) shouldBe true
        return proc.exitValue() to proc.inputStream.readAllBytes().decodeToString()
    }

    @Test
    fun `input withholding refuses enrolled launch without uploadCycleSeconds or with DP_PAGES_STORE_JVM_TMPDIR`(
        @TempDir temp: Path,
    ) {
        val fixtureDir = System.getenv("DP_PAGES_FIXTURE_DIR") ?: "/home/msabiransari/.cache/dp-pages-p4-fixture"
        val helmBin = Path.of(fixtureDir, "bin", "helm").toString()

        val (rc1, out1) =
            runFixture(
                "helm-template-refusal",
                helmBin,
                "--",
                "--set",
                "existingSecret=dummy",
                "--set",
                "pages.admissionMode=enrolled",
            )
        rc1 shouldBe 1
        out1 shouldContain "uploadCycleSeconds"

        val (rc2, out2) =
            runFixture(
                "helm-template-refusal",
                helmBin,
                "--",
                "--set",
                "existingSecret=dummy",
                "--set-string",
                "extraEnv.DP_PAGES_STORE_JVM_TMPDIR=$temp",
            )
        rc2 shouldBe 1
        out2 shouldContain "Pages"
    }

    @Test
    fun `receiverRestartsInPlace verifies helper own-Pod RBAC and peak charge 1 on live dp1350 cluster`() {
        val fixtureDir = System.getenv("DP_PAGES_FIXTURE_DIR") ?: "/home/msabiransari/.cache/dp-pages-p4-fixture"
        val operatorImage =
            System.getenv("PAGES_STORE_HELM_IMAGE")
                ?: error("Set PAGES_STORE_HELM_IMAGE to the pushed localhost:15360/dp1350/pages-store:lane digest reference")
        val release = "dp1350-h-${UUID.randomUUID().toString().take(6)}"

        val (rc, out) = runFixture("helm-rehearsal", fixtureDir, operatorImage, release)
        check(rc == 0) { "Live Helm rehearsal failed (rc=$rc):\n$out" }
        out shouldContain "HELM_REHEARSAL_OK"
        out shouldContain "rbac=own=200,sibling=403,list=403"
    }
}
