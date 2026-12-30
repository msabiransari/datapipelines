package co.datapipelines.pages

import co.datapipelines.pages.operator.FleetVerifier
import co.datapipelines.pages.operator.MixedDeploymentPreparer
import co.datapipelines.pages.operator.PrepareMixedMain
import co.datapipelines.pages.operator.PreviewRecoveryOperator
import co.datapipelines.pages.operator.RespRedisClient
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
        val enrollmentFile = PrepareMixedTestFixtures.writeActiveEnrollment(dir, UUID.randomUUID())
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

        val caddyConf = Files.readString(outDir.resolve("caddy-hosts.conf"))
        assertTrue(caddyConf.contains("vars dp_pages_marker"))
        assertTrue(caddyConf.contains("header_up Host {http.request.hostport}"))
        assertTrue(caddyConf.contains("header_up -X-Forwarded-Host"))
        assertTrue(caddyConf.contains("header_up -Forwarded"))
        assertFalse(caddyConf.contains("X-Forwarded-Proto"))

        // Negative control: original local-only --verify inputs (omitting live Caddy & peer evidence) MUST fail closed.
        assertLocalOnlyRefusedThenFullVerifyPasses(dir, outDir, enrollmentFile, handoffPw, recoveryPw)
    }

    private fun assertLocalOnlyRefusedThenFullVerifyPasses(
        dir: Path,
        outDir: Path,
        enrollmentFile: Path,
        handoffPw: Path,
        recoveryPw: Path,
    ) {
        val legacyLocalOnlyArgs =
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
        assertEquals(1, PrepareMixedMain.run(legacyLocalOnlyArgs))
        val config = PagesIngressCodec.decode(Files.readAllBytes(outDir.resolve("pages-ingress.json")))
        val collectedAfterMs = System.currentTimeMillis()
        val liveCaddy =
            PrepareMixedTestFixtures.writeLiveCaddyFixture(
                dir.resolve("live-caddy-t3.json"),
                config,
                "datapipelines:8080",
                collectedAfterMs,
                includeMarker = true,
            )
        val peerDir = Files.createDirectories(dir.resolve("peers-t3"))
        PrepareMixedTestFixtures.writePeerEvidenceFixture(
            peerDir,
            "dp-datapipelines-0",
            config,
            "datapipelines:8080",
            null,
            collectedAfterMs,
        )
        val verifyArgs =
            legacyLocalOnlyArgs +
                arrayOf(
                    "--expected-limits-file",
                    PrepareMixedTestFixtures.expectedLimits(dir).toString(),
                    "--caddy-live-config-file",
                    liveCaddy.toString(),
                    "--allowed-backend",
                    "datapipelines:8080",
                    "--peer-evidence-dir",
                    peerDir.toString(),
                    "--expected-peer",
                    "dp-datapipelines-0",
                    "--collected-after-ms",
                    collectedAfterMs.toString(),
                )
        assertEquals(0, PrepareMixedMain.run(verifyArgs))
    }

    @Test
    fun `verify enforces Caddy marker, unlisted backend, live Caddy JSON, peer listeners, and bundled logo lookup`(
        @TempDir dir: Path,
    ) {
        val enrollmentFile = PrepareMixedTestFixtures.writeActiveEnrollment(dir, UUID.randomUUID())
        val outDir = dir.resolve("out")
        val prepArgs = PrepareMixedTestFixtures.prepareMixedVerifyArgs(enrollmentFile, outDir)
        assertEquals(0, PrepareMixedMain.run(prepArgs))

        val ingressFile = outDir.resolve("pages-ingress.json")
        val caddyFile = outDir.resolve("caddy-hosts.conf")
        val config = PagesIngressCodec.decode(Files.readAllBytes(ingressFile))
        val collectedAfterMs = System.currentTimeMillis()
        val liveJson =
            PrepareMixedTestFixtures.writeLiveCaddyFixture(
                dir.resolve("live-caddy.json"),
                config,
                "10.0.0.5:8080",
                collectedAfterMs,
                includeMarker = true,
            )
        val validPeerDir = validPeers(dir, config, collectedAfterMs)
        assertEquals(
            0,
            PrepareMixedTestFixtures.runVerify(
                ingressFile,
                enrollmentFile,
                caddyFile,
                liveJson,
                "10.0.0.5:8080",
                validPeerDir,
                "dp-datapipelines-0",
                collectedAfterMs,
            ),
        )
        assertEquals(
            1,
            PrepareMixedTestFixtures.runVerify(
                ingressFile,
                enrollmentFile,
                caddyFile,
                liveJson,
                "10.0.0.99:8080",
                validPeerDir,
                "dp-datapipelines-0",
                collectedAfterMs,
            ),
        )
        val request = verificationRequest(dir, enrollmentFile, validPeerDir, collectedAfterMs)
        MixedVerifierControls.assertPeerChanges(dir, config, request)
        assertPeerMismatchAndMarkerlessRefusals(dir, ingressFile, enrollmentFile, caddyFile, validPeerDir, config, collectedAfterMs)
        assertVerifyNegativeControls(dir, ingressFile, enrollmentFile, caddyFile, liveJson, validPeerDir, config, collectedAfterMs)
        assertEquals(null, Pages.bundledLogoPng("0".repeat(64)))
        assertTrue(Pages.bundledLogoPng(co.datapipelines.components.BundledLogo.png.sha256Hex) != null)
    }

    private fun verificationRequest(
        dir: Path,
        enrollmentFile: Path,
        validPeerDir: Path,
        collectedAfterMs: Long,
    ): MixedDeploymentPreparer.VerifyRequest {
        val ingressFile = dir.resolve("out/pages-ingress.json")
        val caddyFile = dir.resolve("out/caddy-hosts.conf")
        val liveJson = dir.resolve("live-caddy.json")
        val request =
            MixedDeploymentPreparer.VerifyRequest(
                ingressFile = ingressFile,
                enrollmentFile = enrollmentFile,
                caddyHostsFile = caddyFile,
                caddyLiveConfigFile = liveJson,
                allowedBackends = listOf("10.0.0.5:8080"),
                peerEvidenceDir = validPeerDir,
                expectedPeers = listOf("dp-datapipelines-0"),
                collectedAfterMs = collectedAfterMs,
                expectedLimitsFile = PrepareMixedTestFixtures.expectedLimits(dir),
            )
        return request
    }

    private fun validPeers(
        dir: Path,
        config: PagesIngressConfig,
        collectedAfterMs: Long,
    ): Path {
        val validPeerDir = Files.createDirectories(dir.resolve("peers-valid"))
        PrepareMixedTestFixtures.writePeerEvidenceFixture(
            validPeerDir,
            "dp-datapipelines-0",
            config,
            "10.0.0.5:8080",
            "10.0.0.5",
            collectedAfterMs,
        )

        return validPeerDir
    }

    @Suppress("LongParameterList")
    private fun assertPeerMismatchAndMarkerlessRefusals(
        dir: Path,
        ingressFile: Path,
        enrollmentFile: Path,
        caddyFile: Path,
        validPeerDir: Path,
        config: PagesIngressConfig,
        collectedAfterMs: Long,
    ) {
        val liveJson = dir.resolve("live-caddy.json")
        val verify = { live: Path, pDir: Path ->
            PrepareMixedTestFixtures.runVerify(
                ingressFile,
                enrollmentFile,
                caddyFile,
                live,
                "10.0.0.5:8080",
                pDir,
                "dp-datapipelines-0",
                collectedAfterMs,
            )
        }
        val badPeerDir = Files.createDirectories(dir.resolve("peers-mismatch"))
        val badListeners = listOf(IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")))
        PrepareMixedTestFixtures.writePeerEvidenceFixture(
            badPeerDir,
            "dp-datapipelines-0",
            config,
            "10.0.0.5:8080",
            "10.0.0.5",
            collectedAfterMs,
            overrideConfiguredListeners = badListeners,
            overrideResolvedListeners = badListeners,
        )
        assertEquals(1, verify(liveJson, badPeerDir))
        val markerless =
            PrepareMixedTestFixtures.writeLiveCaddyFixture(
                dir.resolve("live-caddy-markerless.json"),
                config,
                "10.0.0.5:8080",
                collectedAfterMs,
                includeMarker = false,
            )
        assertEquals(1, verify(markerless, validPeerDir))
        val legacyFlag =
            arrayOf(
                "--verify",
                "--ingress-file",
                ingressFile.toString(),
                "--enrollment-file",
                enrollmentFile.toString(),
                "--peer-listeners",
                "probe|probe|127.0.0.1|8080|127.0.0.1/32",
            )
        assertEquals(1, PrepareMixedMain.run(legacyFlag))
    }

    @Suppress("LongParameterList")
    private fun assertVerifyNegativeControls(
        dir: Path,
        ingressFile: Path,
        enrollmentFile: Path,
        caddyFile: Path,
        liveJson: Path,
        validPeerDir: Path,
        config: PagesIngressConfig,
        collectedAfterMs: Long,
    ) {
        val verify = { pDir: Path, after: Long ->
            PrepareMixedTestFixtures.runVerify(
                ingressFile,
                enrollmentFile,
                caddyFile,
                liveJson,
                "10.0.0.5:8080",
                pDir,
                "dp-datapipelines-0",
                after,
            )
        }
        assertEquals(1, verify(validPeerDir, collectedAfterMs + 60_000L))
        val oversizedDir = Files.createDirectories(dir.resolve("peers-oversized"))
        Files.writeString(oversizedDir.resolve("dp-datapipelines-0.json"), " ".repeat(16_385))
        assertEquals(1, verify(oversizedDir, collectedAfterMs))
        val unreadyDir = Files.createDirectories(dir.resolve("peers-unready"))
        PrepareMixedTestFixtures.writePeerEvidenceFixture(
            unreadyDir,
            "dp-datapipelines-0",
            config,
            "10.0.0.5:8080",
            "10.0.0.5",
            collectedAfterMs,
            ready = false,
        )
        assertEquals(1, verify(unreadyDir, collectedAfterMs))
        val halfKubectl =
            MixedDeploymentPreparer.verify(
                MixedDeploymentPreparer.VerifyRequest(
                    ingressFile = ingressFile,
                    enrollmentFile = enrollmentFile,
                    caddyHostsFile = caddyFile,
                    kubectlBin = dir.resolve("kubectl"),
                    caddyLiveConfigFile = liveJson,
                    allowedBackends = listOf("10.0.0.5:8080"),
                    peerEvidenceDir = validPeerDir,
                    expectedPeers = listOf("dp-datapipelines-0"),
                    collectedAfterMs = collectedAfterMs,
                ),
            )
        assertFalse(halfKubectl.first)
        assertEquals("incomplete_configmap_options", halfKubectl.second)
    }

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

private object MixedVerifierControls {
    private const val PEER = "dp-datapipelines-0"
    private const val DEST = "10.0.0.5:8080"
    private const val OTHER = "10.0.0.6:8080"

    fun assertPeerChanges(
        dir: Path,
        config: co.datapipelines.pages.PagesIngressConfig,
        request: MixedDeploymentPreparer.VerifyRequest,
    ) {
        val results = mutableMapOf<String, String>()
        val file = requireNotNull(request.peerEvidenceDir).resolve("$PEER.json")
        val baseline = Files.readString(file)
        val live = requireNotNull(request.caddyLiveConfigFile)
        val original = Files.readString(live)

        fun expect(
            reason: String,
            candidate: MixedDeploymentPreparer.VerifyRequest = request,
        ) {
            val actual = MixedDeploymentPreparer.verify(candidate)
            if (actual != (false to reason)) results[reason] = actual.second
            println("operator control expected=$reason observed=${actual.second}")
        }
        assertEquals(true to "verified", MixedDeploymentPreparer.verify(request))
        expect("missing_expected_limits", request.copy(expectedLimitsFile = null))
        val bad = Files.writeString(dir.resolve("invalid.json"), "{}")
        expect("invalid_expected_limits", request.copy(expectedLimitsFile = bad))
        val oversized = requireNotNull(request.expectedLimitsFile)
        val beyond = Files.readString(oversized).replace("2097152", "2097153")
        expect("invalid_expected_limits", request.copy(expectedLimitsFile = Files.writeString(bad, beyond)))
        val second = "peer-b"
        val all = request.copy(expectedPeers = listOf(PEER, second), allowedBackends = listOf(DEST, OTHER))
        expect("allowed_backend_unverified:$OTHER", request.copy(allowedBackends = listOf(DEST, OTHER)))
        val duplicate = PrepareMixedTestFixtures.writePeerEvidenceFixture(file.parent, second, config, DEST, "10.0.0.5", 100L)
        expect("peer_destination_duplicate:$DEST", all.copy(collectedAfterMs = 1L, caddyLiveConfigFile = live))
        compareAdmittedRoutes(config, all.copy(collectedAfterMs = 1L), duplicate, original)
        Files.delete(duplicate)
        comparePeerFields(dir, file, baseline, request, results)
        compareRoutes(config, request, original, results)
        Files.writeString(file, baseline)
        Files.writeString(live, original)
        assertEquals(true to "verified", MixedDeploymentPreparer.verify(request))
        assertEquals(emptyMap<String, String>(), results)
    }

    private fun compareAdmittedRoutes(
        config: co.datapipelines.pages.PagesIngressConfig,
        request: MixedDeploymentPreparer.VerifyRequest,
        duplicate: Path,
        original: String,
    ) {
        val live = requireNotNull(request.caddyLiveConfigFile)
        val staged = requireNotNull(request.caddyHostsFile)
        val text = Files.readString(staged)
        val host =
            config
                .activeAuthorities()
                .map { it.substringBefore(':') }
                .sorted()
                .first()
        val peer = Files.readString(duplicate).replace(DEST, OTHER).replace("10.0.0.5", "10.0.0.6")
        Files.writeString(duplicate, peer)
        val dial = """{"dial":"$DEST"}"""
        val both = """$dial,{"dial":"$OTHER"}"""
        val expanded = original.replace(dial, both)
        Files.writeString(staged, text.replace("reverse_proxy $DEST", "reverse_proxy $DEST $OTHER"))
        Files.writeString(live, expanded.replaceFirst(both, dial))
        assertEquals(false to "edge_live_backend_unreconciled:$host", MixedDeploymentPreparer.verify(request))
        Files.writeString(live, expanded)
        Files.writeString(staged, text)
        assertEquals(false to "caddy_backend_unreconciled:$host", MixedDeploymentPreparer.verify(request))
        Files.writeString(staged, text.replace("reverse_proxy $DEST", "reverse_proxy $DEST $OTHER"))
        assertEquals(true to "verified", MixedDeploymentPreparer.verify(request))
        Files.writeString(staged, text)
        Files.writeString(live, original)
    }

    private fun comparePeerFields(
        dir: Path,
        file: Path,
        baseline: String,
        request: MixedDeploymentPreparer.VerifyRequest,
        failures: MutableMap<String, String>,
    ) {
        val instance = baseline.substringAfter("\"instance_id\": \"").substringBefore('"')
        val wrong = UUID.randomUUID().toString()
        val observed = baseline.indexOf("\"observed\":")
        val recheck = baseline.indexOf("\"rechecked\":")
        val variants =
            listOf(
                "peer_instance_mismatch" to baseline.replaceFirst(instance, wrong),
                "peer_instance_mismatch" to baseline.take(observed) + baseline.drop(observed).replaceFirst(instance, wrong),
                "peer_instance_mismatch" to baseline.take(recheck) + baseline.drop(recheck).replace(instance, wrong),
                "peer_evidence_stale" to baseline.replace(Regex(""""rechecked_at_ms": [0-9]+"""), """"rechecked_at_ms": 1"""),
                "peer_not_ready" to baseline.take(recheck) + baseline.drop(recheck).replace("true", "false"),
                "peer_destination_mismatch" to baseline.replace("bound_port\": 8080", "bound_port\": 8081"),
                "peer_destination_mismatch" to baseline.replaceFirst("pod_ip\": \"10.0.0.5", "pod_ip\": \"10.0.0.6"),
                "peer_limits_mismatch" to baseline.replace("2097152", "1048576"),
            )
        for ((reason, bytes) in variants) {
            check(bytes != baseline)
            Files.writeString(file, bytes)
            val actual = MixedDeploymentPreparer.verify(request)
            println("peer variant expected=$reason:$PEER observed=${actual.second}")
            if (actual != (false to "$reason:$PEER")) failures[reason] = actual.second
        }
        Files.writeString(file, baseline)
        val hook = dir.resolve("recheck")
        Files.writeString(hook, "#!/bin/sh\necho '{\"ready\":true,\"process_instance_id\":\"$wrong\"}'\n")
        check(hook.toFile().setExecutable(true))
        val cli =
            arrayOf(
                "--verify",
                "--ingress-file",
                request.ingressFile.toString(),
                "--enrollment-file",
                requireNotNull(request.enrollmentFile).toString(),
                "--peer-evidence-dir",
                file.parent.toString(),
                "--expected-peer",
                PEER,
                "--allowed-backend",
                DEST,
                "--caddy-live-config-file",
                requireNotNull(request.caddyLiveConfigFile).toString(),
                "--collected-after-ms",
                request.collectedAfterMs.toString(),
                "--expected-limits-file",
                requireNotNull(request.expectedLimitsFile).toString(),
                "--peer-recheck-cmd",
                hook.toString(),
            )
        if (PrepareMixedMain.run(cli) != 1) failures["live-recheck"] = "accepted stale peer"
        Files.writeString(hook, "#!/bin/sh\necho '{\"ready\":true,\"process_instance_id\":\"$instance\"}'\n")
        assertEquals(0, PrepareMixedMain.run(cli))
    }

    private fun compareRoutes(
        config: co.datapipelines.pages.PagesIngressConfig,
        request: MixedDeploymentPreparer.VerifyRequest,
        original: String,
        failures: MutableMap<String, String>,
    ) {
        val file = requireNotNull(request.caddyLiveConfigFile)
        val host =
            config
                .activeAuthorities()
                .map { it.substringBefore(':') }
                .sorted()
                .first()
        val noHost = original.replaceFirst(""""match":[{"host":["$host"]}],""", "")
        val noDial = original.replaceFirst(""""upstreams":[{"dial":"$DEST"}]""", """"upstreams":[]""")
        val unlisted = original.replaceFirst(DEST, OTHER)
        for ((expected, bytes) in listOf(
            "edge_live_unmatched_route" to noHost,
            "edge_live_backend_missing:$host" to noDial,
            "edge_live_backend_unlisted:$OTHER" to unlisted,
        )) {
            check(bytes != original)
            Files.writeString(file, bytes)
            val result = MixedDeploymentPreparer.verify(request)
            println("edge variant expected=$expected observed=${result.second}")
            if (result != (false to expected)) failures[expected] = result.second
        }
        Files.writeString(file, original)
    }
}
