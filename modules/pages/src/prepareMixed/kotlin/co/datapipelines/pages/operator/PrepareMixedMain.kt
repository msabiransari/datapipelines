package co.datapipelines.pages.operator

import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/**
 * Operator-only CLI entrypoint for `deploy/pages/prepare-mixed` (#1353).
 *
 * Modes:
 *  - `prepare`           generate canonical `pages-ingress.json`, Caddy Host-allowlist config, and Redis 7 ACLs
 *  - `--verify-fleet`    verify fleet capabilities intersection + P2 authoritative history refusal before admission
 *  - `--verify`          non-mutating verification of staged/mounted mixed artifacts
 *  - `--recover-preview` run Redis 7 `pages-recovery` script preload, 60s wait (resumable via `--resume <gen>`), and marker write
 */
object PrepareMixedMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val code = run(args)
        if (code != 0) exitProcess(code)
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun run(args: Array<String>): Int {
        if (args.isEmpty()) {
            emitError("missing_mode")
            return 2
        }
        return try {
            when (args[0]) {
                "prepare" -> {
                    runPrepare(parseFlags(args.drop(1)))
                }

                "--verify-fleet" -> {
                    runVerifyFleet(parseFlags(args.drop(1)))
                }

                "--verify" -> {
                    runVerify(parseFlags(args.drop(1)))
                }

                "--recover-preview" -> {
                    runRecoverPreview(parseFlags(args.drop(1)))
                }

                else -> {
                    emitError("unknown_mode:${args[0]}")
                    2
                }
            }
        } catch (failure: Exception) {
            emitError(failure.javaClass.simpleName)
            1
        }
    }

    private const val CUSTOMER_PARTS = 3
    private const val LISTENER_MIN_PARTS = 4
    private const val LISTENER_PEERS_PARTS = 5
    private const val DEFAULT_APP_PORT = 8080
    private const val DEFAULT_REDIS_PORT = 6379
    private const val IDX_ROLE = 1
    private const val IDX_BIND = 2
    private const val IDX_PORT = 3
    private const val IDX_PEERS = 4

    private fun runPrepare(flags: Map<String, List<String>>): Int {
        val customers =
            flags["--customer"].orEmpty().map { spec ->
                val parts = spec.split('|')
                require(parts.size == CUSTOMER_PARTS) { "Expected --customer workspaceId|siteId|origin" }
                CustomerOriginEntry(UUID.fromString(parts[0]), UUID.fromString(parts[1]), NormalizedOrigin.parse(parts[2]))
            }
        val listeners = parseListeners(flags["--listener"].orEmpty())
        val result =
            MixedDeploymentPreparer.prepare(
                MixedDeploymentPreparer.PrepareRequest(
                    enrollmentFile = Path.of(req(flags, "--enrollment-file")),
                    generation = opt(flags, "--generation")?.toLong() ?: 1L,
                    platformOrigin = req(flags, "--platform-origin"),
                    previewOrigin = req(flags, "--preview-origin"),
                    customerOrigins = customers,
                    listeners = listeners,
                    outputDir = Path.of(req(flags, "--output-dir")),
                    handoffPasswordFile = opt(flags, "--handoff-password-file")?.let(Path::of),
                    recoveryPasswordFile = opt(flags, "--recovery-password-file")?.let(Path::of),
                    upstreamAddress = opt(flags, "--upstream") ?: "datapipelines:8080",
                ),
            )
        emitJson(
            mapOf(
                "status" to "prepared",
                "digest" to result.config.digest,
                "generation" to result.config.generation,
                "ingress_file" to result.ingressFile.toString(),
            ),
        )
        return 0
    }

    private fun parseListeners(specs: List<String>): List<IngressListener> =
        specs
            .map { spec ->
                val parts = spec.split('|')
                require(parts.size >= LISTENER_MIN_PARTS) { "Expected --listener name|role|bind|port[|peer1,peer2]" }
                val peers =
                    if (parts.size >= LISTENER_PEERS_PARTS && parts[IDX_PEERS].isNotBlank()) {
                        parts[IDX_PEERS].split(',')
                    } else {
                        emptyList()
                    }
                IngressListener(
                    parts[0],
                    IngressListener.ListenerRole.fromWire(parts[IDX_ROLE]),
                    parts[IDX_BIND],
                    parts[IDX_PORT].toInt(),
                    peers,
                )
            }.ifEmpty {
                listOf(
                    IngressListener(
                        "external",
                        IngressListener.ListenerRole.EXTERNAL,
                        "0.0.0.0",
                        DEFAULT_APP_PORT,
                        listOf("127.0.0.1/32"),
                    ),
                    IngressListener(
                        "probe",
                        IngressListener.ListenerRole.PROBE,
                        "127.0.0.1",
                        DEFAULT_APP_PORT,
                        listOf("127.0.0.1/32"),
                    ),
                )
            }

    private fun runVerifyFleet(flags: Map<String, List<String>>): Int {
        val archives = flags["--archive"].orEmpty().map(Path::of)
        val result =
            FleetVerifier.verify(
                FleetVerifier.FleetRequest(
                    archives = archives,
                    admissionMode = opt(flags, "--admission-mode"),
                    hasEnrollmentPins = opt(flags, "--has-enrollment-pins") == "true",
                    hasEnrollmentMount = opt(flags, "--has-enrollment-mount") == "true",
                    expectedCapabilitiesFile = opt(flags, "--fleet-file")?.let(Path::of),
                    expectedCapabilitiesSha256 = opt(flags, "--fleet-sha256"),
                    historySnapshotFile = opt(flags, "--history-snapshot")?.let(Path::of),
                    historyJdbcUrl = opt(flags, "--history-jdbc-url"),
                    historyDbUser = opt(flags, "--history-db-user"),
                    historyDbPasswordFile = opt(flags, "--history-db-password-file")?.let(Path::of),
                    outputFile = opt(flags, "--output")?.let(Path::of),
                ),
            )
        emitJson(
            mapOf(
                "admitted" to result.admitted,
                "reason" to result.reason,
                "sha256" to result.intersectionSha256,
                "history_enrolled" to result.historyEnrolled,
                "dual_loss" to result.dualLossNote,
            ),
        )
        return if (result.admitted) 0 else 1
    }

    private fun runVerify(flags: Map<String, List<String>>): Int {
        if ("--peer-listeners" in flags) {
            emitJson(mapOf("verified" to false, "reason" to "unsupported_option:--peer-listeners"))
            return 1
        }
        val collectedAfterMs =
            opt(flags, "--collected-after-ms")?.let { raw ->
                raw.toLongOrNull() ?: run {
                    emitJson(mapOf("verified" to false, "reason" to "invalid_collected_after_ms"))
                    return 1
                }
            }
        val (ok, reason) =
            MixedDeploymentPreparer.verify(
                MixedDeploymentPreparer.VerifyRequest(
                    ingressFile = Path.of(req(flags, "--ingress-file")),
                    enrollmentFile = opt(flags, "--enrollment-file")?.let(Path::of),
                    previewRecoveryFile = opt(flags, "--preview-recovery-file")?.let(Path::of),
                    caddyHostsFile = opt(flags, "--caddy-hosts-file")?.let(Path::of),
                    redisAclFile = opt(flags, "--redis-acl-file")?.let(Path::of),
                    handoffPasswordFile = opt(flags, "--handoff-password-file")?.let(Path::of),
                    recoveryPasswordFile = opt(flags, "--recovery-password-file")?.let(Path::of),
                    kubectlBin = opt(flags, "--kubectl-bin")?.let(Path::of),
                    configMapName = opt(flags, "--configmap-name"),
                    configMapNamespace = opt(flags, "--configmap-namespace"),
                    caddyLiveConfigFile = opt(flags, "--caddy-live-config-file")?.let(Path::of),
                    allowedBackends = flags["--allowed-backend"].orEmpty(),
                    peerEvidenceDir = opt(flags, "--peer-evidence-dir")?.let(Path::of),
                    expectedPeers = flags["--expected-peer"].orEmpty(),
                    collectedAfterMs = collectedAfterMs,
                    peerRecheckCmd = flags["--peer-recheck-cmd"]?.single()?.let(Path::of),
                    expectedLimitsFile = opt(flags, "--expected-limits-file")?.let(Path::of),
                ),
            )
        emitJson(mapOf("verified" to ok, "reason" to reason))
        return if (ok) 0 else 1
    }

    private fun runRecoverPreview(flags: Map<String, List<String>>): Int {
        val outcome =
            PreviewRecoveryOperator.recover(
                PreviewRecoveryOperator.RecoveryRequest(
                    installationId = UUID.fromString(req(flags, "--installation-id")),
                    redisHost = opt(flags, "--redis-host") ?: "127.0.0.1",
                    redisPort = opt(flags, "--redis-port")?.toInt() ?: DEFAULT_REDIS_PORT,
                    passwordFile = Path.of(req(flags, "--recovery-password-file")),
                    outputFile = Path.of(req(flags, "--output-file")),
                    stateDir = Path.of(req(flags, "--state-dir")),
                    resumeGeneration = opt(flags, "--resume")?.toLong(),
                    waitMs = opt(flags, "--wait-ms")?.toLong() ?: PreviewRecoveryOperator.DEFAULT_WAIT_MS,
                ),
            )
        emitJson(
            mapOf(
                "status" to "recovered",
                "generation" to outcome.record.generation,
                "elapsed_ms" to outcome.elapsedMs,
                "flushed_keys" to outcome.flushedKeys,
                "resumed" to outcome.resumed,
            ),
        )
        return 0
    }

    private fun parseFlags(args: List<String>): Map<String, List<String>> {
        val map = linkedMapOf<String, MutableList<String>>()
        var i = 0
        while (i < args.size) {
            val key = args[i]
            require(key.startsWith("--") && i + 1 < args.size) { "Expected --flag value at $key" }
            map.computeIfAbsent(key) { mutableListOf() }.add(args[i + 1])
            i += 2
        }
        return map
    }

    private fun req(
        flags: Map<String, List<String>>,
        name: String,
    ): String = requireNotNull(opt(flags, name)) { "Missing required option $name" }

    private fun opt(
        flags: Map<String, List<String>>,
        name: String,
    ): String? = flags[name]?.singleOrNull()

    private fun emitJson(fields: Map<String, Any?>) {
        println(WitnessCoordinates.encode(fields).toString(Charsets.UTF_8))
    }

    private fun emitError(reason: String) {
        System.err.println(WitnessCoordinates.encode(mapOf("code" to "page.unavailable", "reason" to reason)).toString(Charsets.UTF_8))
    }
}
