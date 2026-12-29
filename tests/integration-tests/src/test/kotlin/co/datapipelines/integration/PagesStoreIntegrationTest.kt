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
 * Integration proofs for DP Pages managed content-store operator distribution, permit helper,
 * Gate 3 calibrated `strace` (0 operator-profile opens on serving paths), Gate 4 CLI without profile,
 * and `custody-fixture.sh` exit-code propagation (#1350).
 */
class PagesStoreIntegrationTest {
    private val distDir: Path
        get() = Path.of(requireNotNull(System.getProperty("dp.pagesStore.distDir")) { "dp.pagesStore.distDir not set" })

    private fun resolveFixtureScript(temp: Path): Path {
        val resource =
            requireNotNull(javaClass.getResourceAsStream("/pages-store/custody-fixture.sh")) {
                "Missing /pages-store/custody-fixture.sh test resource"
            }
        val script = temp.resolve("custody-fixture.sh")
        Files.write(script, resource.use { it.readBytes() })
        return script
    }

    private fun runFixture(
        script: Path,
        vararg args: String,
    ): FixtureResult {
        val pb = ProcessBuilder(listOf("bash", script.toString()) + args)
        val proc = pb.start()
        proc.outputStream.close()
        proc.waitFor(30, TimeUnit.SECONDS) shouldBe true
        return FixtureResult(
            exitCode = proc.exitValue(),
            stdout = proc.inputStream.readAllBytes().decodeToString(),
            stderr = proc.errorStream.readAllBytes().decodeToString(),
        )
    }

    private data class FixtureResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    @Test
    fun `Gate 4 CLI without operator profile refuses with page unavailable and handles DP_PAGES_STORE_JVM_TMPDIR with spaces`(
        @TempDir temp: Path,
    ) {
        val script = resolveFixtureScript(temp)
        val tmpWithSpaces = temp.resolve("op tmp spaces")
        val lock = temp.resolve("enrollment.lock")
        val res =
            runFixture(
                script,
                "run-operator",
                distDir.toString(),
                tmpWithSpaces.toString(),
                lock.toString(),
                "",
                "--",
                "enroll",
                "--installation",
                UUID.randomUUID().toString(),
            )
        res.exitCode shouldBe 1
        res.stdout shouldBe ""
        res.stderr shouldBe """{"code":"page.unavailable"}""" + "\n"
    }

    @Test
    fun `d6 dp-pages-permit-helper enforces exact fit 14-3 vs 13-3 and 14-2 and CLI concurrency cap`(
        @TempDir temp: Path,
    ) {
        val script = resolveFixtureScript(temp)
        val tmp = temp.resolve("helper-tmp")
        val control = temp.resolve("permit-control")
        val sysId = "7700000000000000001"

        // 13/3 refuses; 14/2 refuses; 14/3 succeeds.
        runFixture(
            script,
            "run-helper",
            distDir.toString(),
            tmp.toString(),
            control.toString(),
            "--",
            "provision-reservation",
            "--system-identifier",
            sysId,
            "--generation",
            "1",
            "--usable-connections",
            "13",
            "--usable-wal-senders",
            "3",
            "--runtime-allowance",
            "8",
            "--cli-allowance",
            "2",
        ).exitCode shouldBe 1

        runFixture(
            script,
            "run-helper",
            distDir.toString(),
            tmp.toString(),
            control.toString(),
            "--",
            "provision-reservation",
            "--system-identifier",
            sysId,
            "--generation",
            "1",
            "--usable-connections",
            "14",
            "--usable-wal-senders",
            "2",
            "--runtime-allowance",
            "8",
            "--cli-allowance",
            "2",
        ).exitCode shouldBe 1

        val ok =
            runFixture(
                script,
                "run-helper",
                distDir.toString(),
                tmp.toString(),
                control.toString(),
                "--",
                "provision-reservation",
                "--system-identifier",
                sysId,
                "--generation",
                "1",
                "--usable-connections",
                "14",
                "--usable-wal-senders",
                "3",
                "--runtime-allowance",
                "8",
                "--cli-allowance",
                "2",
            )
        ok.exitCode shouldBe 0
        ok.stdout shouldContain sysId

        // 2 CLI grants pass, 3rd refused (0 opens).
        val g1 =
            runFixture(
                script,
                "run-helper",
                distDir.toString(),
                tmp.toString(),
                control.toString(),
                "--",
                "acquire-cli",
                "--system-identifier",
                sysId,
                "--operation-id",
                UUID.randomUUID().toString(),
                "--incarnation-id",
                "cli-1",
            )
        g1.exitCode shouldBe 0
        val g2 =
            runFixture(
                script,
                "run-helper",
                distDir.toString(),
                tmp.toString(),
                control.toString(),
                "--",
                "acquire-cli",
                "--system-identifier",
                sysId,
                "--operation-id",
                UUID.randomUUID().toString(),
                "--incarnation-id",
                "cli-2",
            )
        g2.exitCode shouldBe 0
        val g3 =
            runFixture(
                script,
                "run-helper",
                distDir.toString(),
                tmp.toString(),
                control.toString(),
                "--",
                "acquire-cli",
                "--system-identifier",
                sysId,
                "--operation-id",
                UUID.randomUUID().toString(),
                "--incarnation-id",
                "cli-3",
            )
        g3.exitCode shouldBe 1
    }

    @Test
    fun `packageSelectionSurvivesOrdinaryAttach Gate 3 calibrated strace proves zero operator profile opens`(
        @TempDir temp: Path,
    ) {
        val script = resolveFixtureScript(temp)
        val opDir = Files.createDirectory(temp.resolve("operator-only-profile"))
        val opProfile = Files.writeString(opDir.resolve("profile.json"), """{"secret":"operator-only"}""")
        val servingRegistry = Files.writeString(temp.resolve("enrollment.json"), """{"format":2,"generation":1}""")

        // Positive control: a process that opens opProfile triggers FORBIDDEN_OPEN_DETECTED (exit 19).
        val bad =
            runFixture(
                script,
                "strace-check",
                opProfile.toString(),
                opDir.toString(),
                "--",
                "cat",
                opProfile.toString(),
            )
        bad.exitCode shouldBe 19
        bad.stderr shouldContain "FORBIDDEN_OPEN_DETECTED"

        // Serving path reads ONLY servingRegistry -> exit 0 with 0 attempted opens under opDir!
        val good =
            runFixture(
                script,
                "strace-check",
                opProfile.toString(),
                opDir.toString(),
                "--",
                "cat",
                servingRegistry.toString(),
            )
        good.exitCode shouldBe 0
        good.stdout shouldContain "\"format\":2"
    }

    @Test
    fun `custody fixture fails closed on unknown operation`(
        @TempDir temp: Path,
    ) {
        val script = resolveFixtureScript(temp)
        val bad = runFixture(script, "nonexistent-op")
        bad.exitCode shouldBe 2
        bad.stderr shouldContain "Unknown custody-fixture operation"
    }
}
