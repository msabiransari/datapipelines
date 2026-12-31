package co.datapipelines.integration

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.dockerjava.api.model.ExposedPort
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.testcontainers.containers.GenericContainer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** The deployment files that every peer of one installation shares. */
internal class RigFiles(
    val root: Path,
) {
    val witness: Path = Files.createDirectories(root.resolve("w"))
    val enrollment: Path = Files.createDirectories(root.resolve("c")).resolve("enrollment.json")
    val fleet: Path = root.resolve("fleet.json")
    val ingress: Path = root.resolve("pages-ingress.json")
    val handoffPassword: Path = root.resolve("handoff.pw")
    val recoveryPassword: Path = root.resolve("recovery.pw")
    val recovery: Path = root.resolve("preview-recovery.json")
    val acl: Path = root.resolve("pages-users.acl")
}

/** What an operator does to one installation from outside its peers: starting a peer, Redis, preview recovery and holds. */
internal class PagesMintFleet(
    private val installation: UUID,
    private val files: RigFiles,
    private val redis: GenericContainer<*>,
    private val bootPeer: (Map<String, String>) -> ServletWebServerApplicationContext,
) {
    /** The published port of Redis; Docker assigns a new one on every start. */
    var redisPort: Int = redis.getMappedPort(REDIS_PORT)
        private set
    val redisHost: String get() = redis.host

    private val identity by lazy {
        val receipt = ObjectMapper().readTree(files.enrollment.resolveSibling("${files.enrollment.fileName}.admission").toFile())
        WitnessIdentity(installation, UUID.fromString(receipt.path("witness_id").asText()))
    }

    /** Custody records need the cutover record, which the writer of the witness seed leaves to the operator. */
    val custody by lazy {
        DirectoryCustodyExtension(files.witness, identity).also { it.writeCutoverOnce(witness().read().head) }
    }

    private fun witness() = DirectoryWitness(files.witness, identity)

    fun boot(settings: Map<String, String>): ServletWebServerApplicationContext = bootPeer(settings)

    /** Runs the packaged operator command: a new generation, no older handoff or cookie, and a record of the running Redis. */
    fun recoverPreview() =
        PagesPermissionSeamSupport.runPreviewRecovery(
            files.root,
            installation,
            redis,
            files.recoveryPassword,
            files.recovery,
            redisPort,
        )

    /** Stops Redis the orderly way and starts it again: its keys survive, its run identity does not. */
    fun restartRedis() {
        val docker = redis.dockerClient
        docker.restartContainerCmd(redis.containerId).exec()
        val bindings =
            docker
                .inspectContainerCmd(redis.containerId)
                .exec()
                .networkSettings.ports.bindings
        redisPort =
            requireNotNull(bindings[ExposedPort.tcp(REDIS_PORT)])
                .first()
                .hostPortSpec
                .toInt()
        val deadline = System.nanoTime() + REDIS_START_NANOS
        while (runCatching { redisKeys("*") }.isFailure) {
            check(System.nanoTime() < deadline) { "Redis did not come back" }
            Thread.sleep(REDIS_POLL_MS)
        }
    }

    fun redisKeys(pattern: String): Set<String> = PagesTwoPeerHelpers.listRedisKeys(redisHost, redisPort, pattern)

    /** Holds a key past its short lifetime, so that a slow peer start cannot turn a refusal into an expiry. */
    fun keep(key: String) =
        redis.execInContainer("redis-cli", "PEXPIRE", key, KEPT_MS).let { check(it.stdout.trim() == "1") { it.stdout + it.stderr } }

    /** Closes the workspace as a confirmed hold and records matching recovery evidence; answers the evidence id. */
    fun hold(workspace: UUID): UUID =
        PagesTwoPeerEnrolledRig.holdWorkspaceAndRecordReport(installation, files.witness, identity, custody, workspace)

    fun workspaceState(workspace: UUID) = WorkspaceAuthority(witness()).observe(ContinuityScope(installation, workspace))

    /** The operations that the custody records name as having used up the evidence; none while it is unused. */
    fun evidenceConsumedBy(evidence: UUID): List<String> =
        Files.walk(files.witness).use { paths ->
            paths
                .filter { it.parent.fileName.toString() == "consumed" && Files.isRegularFile(it) }
                .map { ObjectMapper().readTree(it.toFile()) }
                .filter { it.path("evidence_id").asText() == evidence.toString() }
                .map { it.path("operation_id").asText() }
                .toList()
        }

    private companion object {
        const val REDIS_PORT = 6379
        const val REDIS_START_NANOS = 20_000_000_000L
        const val REDIS_POLL_MS = 50L
        const val KEPT_MS = "900000"
    }
}
