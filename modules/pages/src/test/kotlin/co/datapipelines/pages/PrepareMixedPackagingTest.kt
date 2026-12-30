package co.datapipelines.pages

import co.datapipelines.pages.operator.FleetVerifier
import co.datapipelines.pages.operator.MixedDeploymentPreparer
import co.datapipelines.pages.operator.PrepareMixedMain
import co.datapipelines.pages.operator.PreviewRecoveryOperator
import co.datapipelines.pages.operator.RespRedisClient
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.WitnessLocation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.MountableFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Verifies operator-only `prepareMixed` packaging boundary, all 4 CLI modes, P2 valid-pair
 * deployment-history refusal (`1348-r4-2 R6-2`), and Redis 7 named-user ACL isolation (#1353).
 */
class PrepareMixedPackagingTest {
    @Test
    fun `pages jar excludes operator prepareMixed classes while distribution packages them`() {
        val pagesJar = Path.of(requireNotNull(System.getProperty("dp.pages.jar")))
        val distDir = Path.of(requireNotNull(System.getProperty("dp.prepareMixed.distDir")))
        assertTrue(Files.isRegularFile(pagesJar), "Expected pages.jar at $pagesJar")
        assertTrue(Files.isExecutable(distDir.resolve("bin/prepare-mixed")))
        assertTrue(Files.isRegularFile(distDir.resolve("libexec/custody.sh")))

        ZipFile(pagesJar.toFile()).use { zip ->
            val leaked =
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .filter { it.startsWith("co/datapipelines/pages/operator/") }
                    .toList()
            assertEquals(emptyList<String>(), leaked, "Operator classes leaked into pages.jar: $leaked")
        }

        val operatorJar =
            Files.list(distDir.resolve("lib")).use { stream ->
                stream.filter { it.fileName.toString().startsWith("pages-prepare-mixed-") }.findFirst().orElseThrow()
            }
        ZipFile(operatorJar.toFile()).use { zip ->
            assertTrue(zip.getEntry("co/datapipelines/pages/operator/PrepareMixedMain.class") != null)
        }
    }

    @Test
    fun `verify-fleet enforces P2 valid-pair authoritative history refusal before admission`(
        @TempDir dir: Path,
    ) {
        val pagesJar = Path.of(requireNotNull(System.getProperty("dp.pages.jar")))
        val fleetOut = dir.resolve("fleet.json")
        val enrolledHistory = dir.resolve("enrolled-history.json").also { Files.writeString(it, """{"enrolled_history":true}""") }
        val virginHistory = dir.resolve("virgin-history.json").also { Files.writeString(it, """{"enrolled_history":false}""") }

        val virginAbsent = fleetRequest(listOf(pagesJar), null, false, virginHistory, output = fleetOut)
        assertTrue(virginAbsent.admitted, "Virgin control under absent mode must admit: $virginAbsent")
        val validSha = requireNotNull(virginAbsent.intersectionSha256)

        val multiNoPair = fleetRequest(listOf(pagesJar, pagesJar), null, false, virginHistory)
        assertFalse(multiNoPair.admitted)
        assertEquals("multi_build_requires_fleet_pair", multiNoPair.reason)

        assertTrue(fleetRequest(listOf(pagesJar, pagesJar), "stock", false, virginHistory, fleetOut, validSha).admitted)

        // P2 4th replacement case: valid fleet pair + pre-enrollment history + omitted pins/mount refuses under absent and stock.
        for (mode in listOf(null, "stock")) {
            val refused = fleetRequest(listOf(pagesJar, pagesJar), mode, false, enrolledHistory, fleetOut, validSha)
            assertFalse(refused.admitted, "Enrolled history with valid pair must refuse under mode=$mode")
            assertEquals("enrolled_history_refuses_stock", refused.reason)
            assertTrue(refused.historyEnrolled)
            assertEquals("accepted residual", refused.dualLossNote)
        }

        assertTrue(fleetRequest(listOf(pagesJar, pagesJar), "enrolled", true, enrolledHistory, fleetOut, validSha).admitted)
    }

    @Test
    fun `prepare and verify produce canonical ingress, Caddy host allowlist, and hash-only Redis ACLs`(
        @TempDir dir: Path,
    ) {
        val enrollmentFile = writeActiveEnrollment(dir, UUID.randomUUID())
        val handoffPw = dir.resolve("handoff.pw").also { Files.writeString(it, "handoff-secret-p7-test") }
        val recoveryPw = dir.resolve("recovery.pw").also { Files.writeString(it, "recovery-secret-p7-test") }
        val outDir = dir.resolve("out")
        val prepArgs =
            arrayOf(
                "prepare",
                "--enrollment-file",
                enrollmentFile.toString(),
                "--generation",
                "1",
                "--platform-origin",
                "https://app.example.test",
                "--preview-origin",
                "https://preview.example.test",
                "--customer",
                "${UUID.randomUUID()}|${UUID.randomUUID()}|https://customer.example.test",
                "--output-dir",
                outDir.toString(),
                "--handoff-password-file",
                handoffPw.toString(),
                "--recovery-password-file",
                recoveryPw.toString(),
            )
        assertEquals(0, PrepareMixedMain.run(prepArgs))
        assertAclHasNoPlaintext(outDir.resolve("pages-users.acl"), "handoff-secret-p7-test", "recovery-secret-p7-test")

        val verifyArgs =
            arrayOf(
                "--verify",
                "--ingress-file",
                outDir.resolve("pages-ingress.json").toString(),
                "--enrollment-file",
                enrollmentFile.toString(),
                "--caddy-hosts-file",
                outDir.resolve("caddy-hosts.conf").toString(),
                "--redis-acl-file",
                outDir.resolve("pages-users.acl").toString(),
                "--handoff-password-file",
                handoffPw.toString(),
                "--recovery-password-file",
                recoveryPw.toString(),
            )
        assertEquals(0, PrepareMixedMain.run(verifyArgs))
        val caddyConf = Files.readString(outDir.resolve("caddy-hosts.conf"))
        assertTrue(caddyConf.contains("header_up Host {http.request.hostport}"))
        assertTrue(caddyConf.contains("header_up -X-Forwarded-Host"))
        assertTrue(caddyConf.contains("header_up -Forwarded"))
        assertFalse(caddyConf.contains("X-Forwarded-Proto"))
    }

    @Test
    fun `verify enforces Caddy marker, unlisted backend, live Caddy JSON, peer listeners, and bundled logo lookup`(
        @TempDir dir: Path,
    ) {
        val enrollmentFile = writeActiveEnrollment(dir, UUID.randomUUID())
        val outDir = dir.resolve("out")
        val prepArgs = prepareMixedVerifyArgs(enrollmentFile, outDir)
        assertEquals(0, PrepareMixedMain.run(prepArgs))

        val ingressFile = outDir.resolve("pages-ingress.json")
        val caddyFile = outDir.resolve("caddy-hosts.conf")
        val liveJson = dir.resolve("live-caddy.json")
        Files.writeString(
            liveJson,
            """{"apps":{"http":{"servers":{"srv0":{"routes":[""" +
                """{"match":[{"host":["app.example.test","preview.example.test","customer.example.test"]}],""" +
                """"handle":[{"upstreams":[{"dial":"10.0.0.5:8080"}]}]}]}}}}}""",
        )
        val listenersSpec = "probe|probe|\$(DP_PAGES_POD_IP)|8080|10.244.0.0/16;external|external|0.0.0.0|8080|10.96.0.0/16"

        assertEquals(
            0,
            runVerify(ingressFile, enrollmentFile, caddyFile, liveJson, "10.0.0.5:8080", listenersSpec),
        )
        assertEquals(
            1,
            runVerify(ingressFile, enrollmentFile, caddyFile, null, "10.0.0.99:8080", null),
        )
        assertEquals(
            1,
            runVerify(ingressFile, enrollmentFile, null, null, null, "probe|probe|127.0.0.1|8080|127.0.0.1/32"),
        )
        assertEquals(null, Pages.bundledLogoPng("0".repeat(64)))
        assertTrue(Pages.bundledLogoPng(co.datapipelines.components.BundledLogo.png.sha256Hex) != null)
    }

    @Suppress("LongParameterList")
    private fun runVerify(
        ingressFile: Path,
        enrollmentFile: Path,
        caddyFile: Path?,
        liveJson: Path?,
        allowedBackend: String?,
        peerListeners: String?,
    ): Int {
        val args =
            buildList {
                add("--verify")
                add("--ingress-file")
                add(ingressFile.toString())
                add("--enrollment-file")
                add(enrollmentFile.toString())
                if (caddyFile != null) {
                    add("--caddy-hosts-file")
                    add(caddyFile.toString())
                }
                if (liveJson != null) {
                    add("--caddy-live-config-file")
                    add(liveJson.toString())
                }
                if (allowedBackend != null) {
                    add("--allowed-backend")
                    add(allowedBackend)
                }
                if (peerListeners != null) {
                    add("--peer-listeners")
                    add(peerListeners)
                }
            }
        return PrepareMixedMain.run(args.toTypedArray())
    }

    private fun prepareMixedVerifyArgs(
        enrollmentFile: Path,
        outDir: Path,
    ): Array<String> =
        arrayOf(
            "prepare",
            "--enrollment-file",
            enrollmentFile.toString(),
            "--generation",
            "1",
            "--platform-origin",
            "https://app.example.test",
            "--preview-origin",
            "https://preview.example.test",
            "--customer",
            "${UUID.randomUUID()}|${UUID.randomUUID()}|https://customer.example.test",
            "--listener",
            "probe|probe|\$(DP_PAGES_POD_IP)|8080|10.244.0.0/16",
            "--listener",
            "external|external|0.0.0.0|8080|10.96.0.0/16",
            "--upstream",
            "10.0.0.5:8080",
            "--output-dir",
            outDir.toString(),
        )

    @Test
    fun `recover-preview enforces Redis 7 ACL separation, SCRIPT LOAD parity, and resumable generation`(
        @TempDir dir: Path,
    ) {
        val inst = UUID.randomUUID()
        val handoffPw = dir.resolve("handoff.pw").also { Files.writeString(it, "handoff-pw-redis7-test") }
        val recoveryPw = dir.resolve("recovery.pw").also { Files.writeString(it, "recovery-pw-redis7-test") }
        val aclFile = dir.resolve("users.acl")
        Files.writeString(aclFile, "user default on nopass ~* +@all\n" + MixedDeploymentPreparer.renderRedisAclFile(handoffPw, recoveryPw))

        GenericContainer("redis:7-alpine")
            .withExposedPorts(6379)
            .withCopyFileToContainer(MountableFile.forHostPath(aclFile, 0x1a4), "/etc/redis/users.acl")
            .withCommand("redis-server", "--aclfile", "/etc/redis/users.acl")
            .use { redis ->
                redis.start()
                val host = redis.host
                val port = redis.getMappedPort(6379)
                val record = runInterruptThenResumeRecovery(inst, host, port, recoveryPw, dir)
                verifyHandoffAclAndSingleUse(inst, host, port, "handoff-pw-redis7-test", record)
            }
    }

    private fun runInterruptThenResumeRecovery(
        inst: UUID,
        host: String,
        port: Int,
        recoveryPw: Path,
        dir: Path,
    ): PreviewRecoveryRecord {
        val outFile = dir.resolve("preview-recovery.json")
        val stateDir = dir.resolve("state")
        var interruptedOnce = false
        assertThrows(IllegalStateException::class.java) {
            PreviewRecoveryOperator.recover(
                PreviewRecoveryOperator.RecoveryRequest(
                    installationId = inst,
                    redisHost = host,
                    redisPort = port,
                    passwordFile = recoveryPw,
                    outputFile = outFile,
                    stateDir = stateDir,
                    waitMs = 50L,
                    beforePublishMarkerHook = {
                        if (!interruptedOnce) {
                            interruptedOnce = true
                            error("simulated interruption before marker publish")
                        }
                    },
                ),
            )
        }
        val resumed =
            PreviewRecoveryOperator.recover(
                PreviewRecoveryOperator.RecoveryRequest(
                    installationId = inst,
                    redisHost = host,
                    redisPort = port,
                    passwordFile = recoveryPw,
                    outputFile = outFile,
                    stateDir = stateDir,
                    resumeGeneration = 1L,
                    waitMs = 50L,
                ),
            )
        assertTrue(resumed.resumed)
        assertEquals(1L, resumed.record.generation)
        return resumed.record
    }

    private fun verifyHandoffAclAndSingleUse(
        inst: UUID,
        host: String,
        port: Int,
        handoffSecret: String,
        record: PreviewRecoveryRecord,
    ) {
        RespRedisClient(host, port).use { handoff ->
            handoff.auth("pages-handoff", handoffSecret)
            assertThrows(RespRedisClient.RedisErrorException::class.java) { handoff.command("EVAL", "return 1", "0") }
            assertThrows(RespRedisClient.RedisErrorException::class.java) { handoff.command("SCRIPT", "LOAD", "return 1") }
            assertThrows(RespRedisClient.RedisErrorException::class.java) {
                handoff.command("SET", PreviewRedisScripts.admissionMarkerKey(inst), "forged")
            }
            assertEquals(record.admissionMarkerValue, handoff.command("GET", PreviewRedisScripts.admissionMarkerKey(inst)))
            val mintSha = PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_MINT).sha1Hex
            val tokKey = PreviewRedisScripts.tokenKey(inst, PreviewRedisScripts.sha256Hex("tok-1"))
            val mintReply =
                handoff.command("EVALSHA", mintSha, "1", tokKey, """{"ok":true}""", "10000") as List<*>
            assertEquals("OK", mintReply[0])

            val consumeSha = PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_CONSUME).sha1Hex
            val ckKey = PreviewRedisScripts.cookieKey(inst, PreviewRedisScripts.sha256Hex("ck-1"))
            val first =
                handoff.command("EVALSHA", consumeSha, "2", tokKey, ckKey, "60000") as List<*>
            assertEquals("OK", first[0])
            assertEquals("""{"ok":true}""", first[1])

            val replay =
                handoff.command("EVALSHA", consumeSha, "2", tokKey, ckKey, "60000") as List<*>
            assertEquals("ERR_MISSING", replay[0])

            val lookupSha = PreviewRedisScripts.script(PreviewRedisScripts.PREVIEW_COOKIE_LOOKUP).sha1Hex
            val lookedUp = handoff.command("EVALSHA", lookupSha, "1", ckKey) as List<*>
            assertEquals("OK", lookedUp[0])
            assertEquals("""{"ok":true}""", lookedUp[1])
        }
    }

    private fun fleetRequest(
        archives: List<Path>,
        mode: String?,
        enrolledInputs: Boolean,
        history: Path,
        fleetFile: Path? = null,
        fleetSha: String? = null,
        output: Path? = null,
    ): FleetVerifier.FleetResult =
        FleetVerifier.verify(
            FleetVerifier.FleetRequest(
                archives = archives,
                admissionMode = mode,
                hasEnrollmentPins = enrolledInputs,
                hasEnrollmentMount = enrolledInputs,
                expectedCapabilitiesFile = fleetFile,
                expectedCapabilitiesSha256 = fleetSha,
                historySnapshotFile = history,
                outputFile = output,
            ),
        )

    private fun writeActiveEnrollment(
        dir: Path,
        inst: UUID,
    ): Path {
        val witnessDir = dir.resolve("witness").also { Files.createDirectories(it) }
        val file = dir.resolve("enrollment.json")
        val record =
            EnrollmentRecord(
                generation = 1L,
                installation = inst,
                phase = EnrollmentPhase.ACTIVE,
                mixedRouting = true,
                witness = WitnessLocation.Directory(witnessDir),
                reservations = emptyMap(),
                retirements = emptyList(),
            )
        Files.write(file, RegistryCodec.encode(record))
        return file
    }

    private fun assertAclHasNoPlaintext(
        aclFile: Path,
        handoffSecret: String,
        recoverySecret: String,
    ) {
        val aclText = Files.readString(aclFile)
        assertFalse(aclText.contains(handoffSecret))
        assertFalse(aclText.contains(recoverySecret))
        assertTrue(aclText.contains("user pages-handoff on #"))
        assertTrue(aclText.contains("user pages-recovery on #"))
        assertTrue(aclText.contains("+evalsha") && !aclText.contains("+eval "))
    }
}
