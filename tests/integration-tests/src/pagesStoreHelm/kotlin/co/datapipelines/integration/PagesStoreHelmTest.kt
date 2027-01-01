package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Live Kind/Helm rehearsal against the disposable `dp1350` fixture (`pagesStoreHelmTest`, #1350):
 * - the shipped chart as rendered, with the real custodian streaming both fixture primaries: a receiver restarted in
 *   place is replaced only once the drain probe proved that no session of its predecessor is left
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
        proc.waitFor(420, TimeUnit.SECONDS) shouldBe true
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
    fun `receiverRestartsInPlace admits a successor only after the last session of its predecessor is gone`() {
        val out = rehearse("configured")
        out shouldContain "RBAC own/sibling/list=200 403 403"
        out shouldContain "SUCCESSOR_BLOCKED probe=configured"
        out shouldContain "SUCCESSOR_ADMITTED"
    }

    @Test
    fun `the shipped chart without a drain probe never admits a successor`() {
        val out = rehearse("unconfigured")
        out shouldContain "SUCCESSOR_BLOCKED probe=unconfigured"
        out shouldNotContain "SUCCESSOR_ADMITTED"
    }

    private fun rehearse(probe: String): String {
        val fixtureDir = System.getenv("DP_PAGES_FIXTURE_DIR") ?: "/home/msabiransari/.cache/dp-pages-p4-fixture"
        val operatorImage =
            System.getenv("PAGES_STORE_HELM_IMAGE")
                ?: error("Set PAGES_STORE_HELM_IMAGE to the pushed localhost:15360/dp1350/pages-store:lane digest reference")
        val release = "dp1350-h-${UUID.randomUUID().toString().take(6)}"
        val (rc, out) = runFixture("helm-rehearsal", fixtureDir, operatorImage, release, probe)
        check(rc == 0) { "Live Helm rehearsal failed (rc=$rc):\n$out" }
        out shouldContain "HELM_REHEARSAL_OK probe=$probe"
        return out
    }
}
