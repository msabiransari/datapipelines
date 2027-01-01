package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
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
        environment: Map<String, String> = emptyMap(),
        limitSeconds: Long = 30,
    ): FixtureResult {
        val pb = ProcessBuilder(listOf("bash", script.toString()) + args)
        pb.environment() += environment
        val proc = pb.start()
        proc.outputStream.close()
        proc.waitFor(limitSeconds, TimeUnit.SECONDS) shouldBe true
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
        provisionPermit(script, tmp, control, sysId, connections = "13", senders = "3").exitCode shouldBe 1
        provisionPermit(script, tmp, control, sysId, connections = "14", senders = "2").exitCode shouldBe 1
        val ok = provisionPermit(script, tmp, control, sysId, connections = "14", senders = "3")
        ok.exitCode shouldBe 0
        ok.stdout shouldContain sysId

        // 2 CLI grants pass, 3rd refused (0 opens).
        acquireCliPermit(script, tmp, control, sysId, "cli-1").exitCode shouldBe 0
        acquireCliPermit(script, tmp, control, sysId, "cli-2").exitCode shouldBe 0
        acquireCliPermit(script, tmp, control, sysId, "cli-3").exitCode shouldBe 1
    }

    @Suppress("LongParameterList")
    private fun provisionPermit(
        script: Path,
        tmp: Path,
        control: Path,
        sysId: String,
        connections: String,
        senders: String,
    ): FixtureResult =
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
            connections,
            "--usable-wal-senders",
            senders,
            "--runtime-allowance",
            "8",
            "--cli-allowance",
            "2",
        )

    private fun acquireCliPermit(
        script: Path,
        tmp: Path,
        control: Path,
        sysId: String,
        incarnation: String,
    ): FixtureResult =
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
            incarnation,
        )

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

    /**
     * The shipped overlay on a real Docker engine. The host helper charges the `(Id, StartedAt)` it inspected, and the
     * same container started again is admitted only once the primary has no session of the previous start.
     */
    @Test
    fun `a Compose receiver restarted in place replaces its charge only after its old sessions are gone`(
        @TempDir temp: Path,
    ) {
        PostgreSQLContainer("postgres:16-alpine").use { postgres ->
            postgres.start()
            val source =
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
                    db.createStatement().executeQuery("SELECT system_identifier::text FROM pg_control_system()").use {
                        it.next()
                        it.getString(1)
                    }
                }
            val result =
                runFixture(
                    composeFixture(),
                    "compose-restart",
                    distDir.toString(),
                    temp.toString(),
                    postgres.containerId,
                    postgres.username,
                    postgres.databaseName,
                    source,
                    environment =
                        mapOf(
                            "DP_PAGES_DRAIN_PROBE_HOST" to postgres.host,
                            "DP_PAGES_DRAIN_PROBE_PORT" to postgres.firstMappedPort.toString(),
                            "DP_PAGES_DRAIN_PROBE_DB" to postgres.databaseName,
                            "DP_PAGES_DRAIN_PROBE_USER" to postgres.username,
                            "DP_PAGES_DRAIN_PROBE_PASSWORD" to postgres.password,
                        ),
                    limitSeconds = 150,
                )
            withClue(result.stdout + result.stderr) { result.exitCode shouldBe 0 }
            result.stdout shouldContain "COMMAND_IDLE replay=1 generation=1 release=drained"
            result.stdout.lines().filter { it.startsWith("SUCCESSOR") } shouldBe
                listOf("SUCCESSOR_BLOCKED", "SUCCESSOR_ADMITTED same container, one receiver charge")
        }
    }

    /** This operation reads the shipped overlay, so it runs from the source tree and not from a copy. */
    private fun composeFixture(): Path {
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        check(Files.isRegularFile(root.resolve("deploy/compose.pages-store.yml")))
        return root.resolve("tests/integration-tests/src/test/resources/pages-store/custody-fixture.sh")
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
