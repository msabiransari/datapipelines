package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import org.postgresql.ds.PGSimpleDataSource
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.system.exitProcess

/**
 * Separate deployment executable (`bin/dp-pages-permit-helper`) outside the public `dp-pages-store` CLI grammar (`A2`).
 * Owns capacity reservation provisioning, CLI/streamed-base/drain-probe grants, and persistent receiver socket serving
 * with own-Pod Kubernetes API inspection (Helm) or Docker inspection (Compose) + WAL-sender drain verification.
 */
object PermitHelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val status = execute(args, System.getenv(), System.out::println, System.err::println)
        if (status != 0) exitProcess(status)
    }

    internal fun execute(
        args: Array<String>,
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int {
        if (args.isEmpty()) {
            err("""{"code":"page.unavailable"}""")
            return 2
        }
        return try {
            val store = openControlStore(env)
            store.use { s ->
                val coord = PermitCoordinator(s)
                val reply = dispatch(args.first(), parseOptions(args.drop(1)), env, coord)
                out(reply)
                0
            }
        } catch (refusal: StoreRefusal) {
            err(refusal.envelope())
            1
        } catch (_: Exception) {
            err("""{"code":"page.unavailable"}""")
            1
        }
    }

    private fun dispatch(
        cmd: String,
        opts: Map<String, String>,
        env: Map<String, String>,
        coord: PermitCoordinator,
    ): String =
        when (cmd) {
            "provision-reservation" -> {
                val res =
                    SourceReservation(
                        systemIdentifier = opts.req("--system-identifier"),
                        generation = opts.req("--generation").toLong(),
                        usableConnections = opts.req("--usable-connections").toInt(),
                        usableWalSenders = opts.req("--usable-wal-senders").toInt(),
                        runtimeAllowance = opts.req("--runtime-allowance").toInt(),
                        cliAllowance = opts.req("--cli-allowance").toInt(),
                    )
                WitnessCoordinates.encode(coord.provision(res).toMap()).decodeToString()
            }

            "read-reservation" -> {
                val state = coord.read(opts.req("--system-identifier"))
                WitnessCoordinates.encode(state.toMap()).decodeToString()
            }

            "acquire-cli" -> {
                val grant =
                    coord.acquireCli(
                        systemIdentifier = opts.req("--system-identifier"),
                        operationId = UUID.fromString(opts.req("--operation-id")),
                        incarnationId = opts.req("--incarnation-id"),
                        connections = opts["--connections"]?.toInt() ?: 1,
                    )
                WitnessCoordinates.encode(grant.toMap()).decodeToString()
            }

            "acquire-streamed-base" -> {
                val grant =
                    coord.acquireStreamedBase(
                        systemIdentifier = opts.req("--system-identifier"),
                        operationId = UUID.fromString(opts.req("--operation-id")),
                        incarnationId = opts.req("--incarnation-id"),
                        cliConnections = opts["--cli-connections"]?.toInt() ?: 1,
                    )
                WitnessCoordinates.encode(grant.toMap()).decodeToString()
            }

            "acquire-drain-probe" -> {
                val grant =
                    coord.acquireDrainProbe(
                        systemIdentifier = opts.req("--system-identifier"),
                        operationId = UUID.fromString(opts.req("--operation-id")),
                        incarnationId = opts.req("--incarnation-id"),
                    )
                WitnessCoordinates.encode(grant.toMap()).decodeToString()
            }

            "release" -> {
                val released = coord.release(opts.req("--system-identifier"), UUID.fromString(opts.req("--grant-id")))
                WitnessCoordinates.encode(mapOf("released" to released)).decodeToString()
            }

            "serve-receiver" -> {
                serveReceiver(opts, env, coord)
                WitnessCoordinates.encode(mapOf("stopped" to true)).decodeToString()
            }

            else -> {
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }

    private fun serveReceiver(
        opts: Map<String, String>,
        env: Map<String, String>,
        coord: PermitCoordinator,
    ) {
        val socketPath = Path.of(opts.req("--socket"))
        val allowedUser = opts.req("--allowed-user")
        val maxRequests = opts["--max-requests"]?.toIntOrNull()
        var served = 0
        PermitSocketServer(socketPath, allowedUser) { req ->
            val sysId = requireNotNull(req["system_identifier"] as? String)
            val startUuid = UUID.fromString(requireNotNull(req["start_uuid"] as? String))
            val runtimeInfo = inspectReceiverRuntime(env)
            val grant =
                coord.acquireReceiver(
                    systemIdentifier = sysId,
                    startUuid = startUuid,
                    hostOrPod = runtimeInfo.podOrHost,
                    containerId = runtimeInfo.runningContainerId,
                    predecessorTerminated = { prior ->
                        prior.hostOrPod == runtimeInfo.podOrHost &&
                            prior.containerId != runtimeInfo.runningContainerId &&
                            (
                                runtimeInfo.lastTerminatedContainerId == null ||
                                    runtimeInfo.lastTerminatedContainerId == prior.containerId
                            )
                    },
                    verifySenderDrained = { prior -> checkWalSenderDrained(env, prior) },
                )
            mapOf("status" to "ok", "grant" to grant.toMap())
        }.use { server ->
            while (!Thread.currentThread().isInterrupted) {
                server.serveOne()
                served++
                if (maxRequests != null && served >= maxRequests) break
            }
        }
    }

    internal data class ReceiverRuntimeObservation(
        val podOrHost: String,
        val runningContainerId: String,
        val lastTerminatedContainerId: String?,
    )

    internal fun inspectReceiverRuntime(env: Map<String, String>): ReceiverRuntimeObservation {
        val podName = env["DP_PAGES_RECEIVER_POD_NAME"]
        val podNamespace = env["DP_PAGES_RECEIVER_POD_NAMESPACE"]
        val containerName = env["DP_PAGES_RECEIVER_CONTAINER_NAME"] ?: "pages-wal-custodian"
        if (!podName.isNullOrBlank() && !podNamespace.isNullOrBlank()) {
            return inspectOwnKubernetesPod(env, podNamespace, podName, containerName)
        }
        val host = env["DP_PAGES_RECEIVER_HOST"] ?: "local"
        val cid = env["DP_PAGES_RECEIVER_CONTAINER_ID"] ?: "local-${ProcessHandle.current().pid()}"
        return ReceiverRuntimeObservation(host, cid, env["DP_PAGES_RECEIVER_PREV_CONTAINER_ID"])
    }

    /** Own-Pod GET using projected service-account token (only GET on own Pod; sibling/list are 403). */
    internal fun inspectOwnKubernetesPod(
        env: Map<String, String>,
        namespace: String,
        podName: String,
        containerName: String,
    ): ReceiverRuntimeObservation {
        val host = env["KUBERNETES_SERVICE_HOST"] ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val port = env["KUBERNETES_SERVICE_PORT"] ?: "443"
        val tokenPath = Path.of(env["DP_PAGES_KUBE_TOKEN_FILE"] ?: "/var/run/secrets/kubernetes.io/serviceaccount/token")
        val caPath = Path.of(env["DP_PAGES_KUBE_CA_FILE"] ?: "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt")
        val token = Files.readString(tokenPath).trim()
        val client = buildKubeHttpClient(caPath)
        val uri = URI("https://$host:$port/api/v1/namespaces/$namespace/pods/$podName")
        val req =
            HttpRequest
                .newBuilder(uri)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(HTTP_TIMEOUT_SECONDS))
                .GET()
                .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray())
        requireAvailable(resp.statusCode() == HTTP_OK)
        val doc = WitnessCoordinates.document(resp.body())
        val meta = requireNotNull(doc["metadata"] as? Map<*, *>)
        val podUid = requireNotNull(meta["uid"] as? String)
        val status = requireNotNull(doc["status"] as? Map<*, *>)
        val statuses = (status["containerStatuses"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        val mine = requireAvailableValue(statuses.firstOrNull { it["name"] == containerName })
        val state = mine["state"] as? Map<*, *>
        requireAvailable(state?.containsKey("running") == true)
        val runningId = requireNotNull(mine["containerID"] as? String)
        val lastState = mine["lastState"] as? Map<*, *>
        val terminated = lastState?.get("terminated") as? Map<*, *>
        val lastId = terminated?.get("containerID") as? String
        return ReceiverRuntimeObservation(podUid, runningId, lastId)
    }

    private fun buildKubeHttpClient(caPath: Path): HttpClient {
        val certBytes = Files.readAllBytes(caPath)
        val cf = CertificateFactory.getInstance("X.509")
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        cf.generateCertificates(ByteArrayInputStream(certBytes)).forEachIndexed { idx, cert ->
            ks.setCertificateEntry("kube-$idx", cert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        return HttpClient
            .newBuilder()
            .sslContext(ssl)
            .connectTimeout(Duration.ofSeconds(HTTP_TIMEOUT_SECONDS))
            .build()
    }

    private fun checkWalSenderDrained(
        env: Map<String, String>,
        prior: PermitGrant,
    ): Boolean {
        val jdbcHost = env["DP_PAGES_DRAIN_PROBE_HOST"] ?: return true
        val jdbcPort = env["DP_PAGES_DRAIN_PROBE_PORT"]?.toIntOrNull()
        val jdbcDb = env["DP_PAGES_DRAIN_PROBE_DB"]
        val user = env["DP_PAGES_DRAIN_PROBE_USER"]
        val pass = env["DP_PAGES_DRAIN_PROBE_PASSWORD"]
        if (jdbcPort == null || jdbcDb == null) return false
        if (user == null || pass == null) return false
        val ds =
            PGSimpleDataSource().apply {
                serverNames = arrayOf(jdbcHost)
                portNumbers = intArrayOf(jdbcPort)
                databaseName = jdbcDb
                this.user = user
                password = pass
                connectTimeout = PROBE_TIMEOUT_SECONDS
                socketTimeout = PROBE_TIMEOUT_SECONDS
            }
        val tag = "dp-pages-wal-${prior.operationId}"
        return ds.connection.use { db ->
            db
                .prepareStatement("SELECT count(*) FROM pg_catalog.pg_stat_replication WHERE application_name = ?")
                .use { st ->
                    st.setString(1, tag)
                    st.executeQuery().use { rs -> rs.next() && rs.getLong(1) == 0L }
                }
        }
    }

    private fun <T : Any> requireAvailableValue(value: T?): T = value ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    private fun requireAvailable(condition: Boolean) {
        if (!condition) throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private const val HTTP_OK = 200
    private const val HTTP_TIMEOUT_SECONDS = 5L
    private const val PROBE_TIMEOUT_SECONDS = 5

    private fun openControlStore(env: Map<String, String>): PermitControlStore {
        val s3Endpoint = env["DP_PAGES_PERMIT_S3_ENDPOINT"]
        if (!s3Endpoint.isNullOrBlank()) {
            return S3PermitControlStore(
                endpoint = URI(s3Endpoint),
                bucket = env.getValue("DP_PAGES_PERMIT_S3_BUCKET"),
                prefix = env["DP_PAGES_PERMIT_S3_PREFIX"].orEmpty(),
                accessKey = env.getValue("DP_PAGES_PERMIT_S3_ACCESS_KEY"),
                secretKey = env.getValue("DP_PAGES_PERMIT_S3_SECRET_KEY"),
                region = env["DP_PAGES_PERMIT_S3_REGION"] ?: "us-east-1",
            )
        }
        val dir = env["DP_PAGES_PERMIT_CONTROL_DIR"] ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return DirectoryPermitControlStore(Path.of(dir))
    }

    private fun parseOptions(args: List<String>): Map<String, String> {
        require(args.size % 2 == 0)
        return args.chunked(2).associate { it[0] to it[1] }
    }

    private fun Map<String, String>.req(key: String): String =
        this[key]?.takeIf { it.isNotBlank() } ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
}
