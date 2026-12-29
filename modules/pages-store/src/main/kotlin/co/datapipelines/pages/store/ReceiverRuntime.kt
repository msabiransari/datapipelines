package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.StandardProtocolFamily.UNIX
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** One observed start of the assigned receiver, as the container runtime reports it. */
internal data class ReceiverStart(
    val podOrHost: String,
    val containerId: String,
    val startedAt: String? = null,
    val lastTerminatedContainerId: String? = null,
)

/** The runtime is the only witness of a receiver start. A receiver's own claim about itself is never consulted. */
internal interface ReceiverRuntime {
    /** The current start, or a refusal while the runtime does not report the receiver as running. */
    fun current(): ReceiverStart

    /** Whether the runtime proves that the recorded start ended before the current one began. */
    fun ended(
        prior: PermitGrant,
        current: ReceiverStart,
    ): Boolean

    companion object {
        fun from(env: Map<String, String>): ReceiverRuntime =
            when {
                !env["DP_PAGES_RECEIVER_POD_NAME"].isNullOrBlank() -> KubernetesReceiver(env)
                !env["DP_PAGES_RECEIVER_CONTAINER"].isNullOrBlank() -> DockerReceiver(env)
                else -> throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
    }
}

/** Own-Pod GET with the projected service-account token. The Role admits no other Pod and no listing. */
internal class KubernetesReceiver(
    private val env: Map<String, String>,
) : ReceiverRuntime {
    override fun current(): ReceiverStart {
        val document = pod()
        val uid = (document["metadata"] as? Map<*, *>)?.get("uid") as? String
        val statuses = ((document["status"] as? Map<*, *>)?.get("containerStatuses") as? List<*>).orEmpty()
        val name = env["DP_PAGES_RECEIVER_CONTAINER_NAME"] ?: "pages-wal-custodian"
        val mine = present(statuses.mapNotNull { it as? Map<*, *> }.firstOrNull { it["name"] == name })
        val running = present((mine["state"] as? Map<*, *>)?.get("running") as? Map<*, *>)
        val terminated = (mine["lastState"] as? Map<*, *>)?.get("terminated") as? Map<*, *>
        return ReceiverStart(
            podOrHost = present(uid),
            containerId = present(mine["containerID"] as? String),
            startedAt = running["startedAt"] as? String,
            lastTerminatedContainerId = terminated?.get("containerID") as? String,
        )
    }

    /**
     * The kubelet starts a named container of a Pod only after its previous instance has terminated, and reports that
     * termination. The reported one may be a later start that was refused, so only the granted one must differ.
     */
    override fun ended(
        prior: PermitGrant,
        current: ReceiverStart,
    ): Boolean =
        prior.hostOrPod == current.podOrHost &&
            prior.containerId != null &&
            prior.containerId != current.containerId &&
            current.lastTerminatedContainerId != null

    private fun pod(): Map<String, Any?> {
        val host = present(env["KUBERNETES_SERVICE_HOST"])
        val port = env["KUBERNETES_SERVICE_PORT"] ?: "443"
        val token = Files.readString(Path.of(env["DP_PAGES_KUBE_TOKEN_FILE"] ?: "$SERVICE_ACCOUNT/token")).trim()
        val namespace = present(env["DP_PAGES_RECEIVER_POD_NAMESPACE"])
        val name = present(env["DP_PAGES_RECEIVER_POD_NAME"])
        val request =
            HttpRequest
                .newBuilder(URI("https://$host:$port/api/v1/namespaces/$namespace/pods/$name"))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .timeout(RUNTIME_TIMEOUT)
                .GET()
                .build()
        val authority = Path.of(env["DP_PAGES_KUBE_CA_FILE"] ?: "$SERVICE_ACCOUNT/ca.crt")
        val response = client(authority).send(request, HttpResponse.BodyHandlers.ofByteArray())
        if (response.statusCode() != HTTP_OK) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return WitnessCoordinates.document(response.body())
    }

    private fun client(authority: Path): HttpClient {
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        CertificateFactory
            .getInstance("X.509")
            .generateCertificates(ByteArrayInputStream(Files.readAllBytes(authority)))
            .forEachIndexed { index, certificate -> keys.setCertificateEntry("kube-$index", certificate) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        return HttpClient
            .newBuilder()
            .sslContext(tls)
            .connectTimeout(RUNTIME_TIMEOUT)
            .build()
    }

    private companion object {
        const val SERVICE_ACCOUNT = "/var/run/secrets/kubernetes.io/serviceaccount"
    }
}

/**
 * Compose. The helper runs on the control host and reads the assigned container from the host's own Docker socket, which
 * is never mounted into a workload. Docker restarts a container in place under the same identifier, so the start time is
 * part of the identity.
 */
internal class DockerReceiver(
    env: Map<String, String>,
) : ReceiverRuntime {
    private val socket = Path.of(env["DP_PAGES_DOCKER_SOCKET"] ?: "/var/run/docker.sock")
    private val container = env.getValue("DP_PAGES_RECEIVER_CONTAINER").also { require(NAME.matches(it)) }

    override fun current(): ReceiverStart {
        val found = present(inspect(container))
        if (!found.running) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return ReceiverStart(daemon(), found.id, found.startedAt.toString())
    }

    override fun ended(
        prior: PermitGrant,
        current: ReceiverStart,
    ): Boolean {
        val id = prior.containerId
        val started = prior.containerStartedAt?.let(Instant::parse)
        if (prior.hostOrPod != current.podOrHost || id == null || started == null) return false
        val now = current.startedAt?.let(Instant::parse) ?: return false
        if (id == current.containerId) return now.isAfter(started)
        // A replaced container has ended once this daemon has stopped or removed it. Both need its processes gone.
        return now.isAfter(started) && inspect(id)?.running != true
    }

    private class Inspection(
        val id: String,
        val startedAt: Instant,
        val running: Boolean,
    )

    private fun inspect(name: String): Inspection? {
        val (status, body) = get("/containers/$name/json")
        if (status == HTTP_NOT_FOUND) return null
        if (status != HTTP_OK) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val document = WitnessCoordinates.document(body)
        val state = present(document["State"] as? Map<*, *>)
        return Inspection(
            id = present(document["Id"] as? String),
            startedAt = Instant.parse(present(state["StartedAt"] as? String)),
            running = state["Running"] == true && state["Restarting"] != true,
        )
    }

    /** The daemon's persistent identity stands for the host, whatever name the host currently answers to. */
    private fun daemon(): String {
        val (status, body) = get("/info")
        if (status != HTTP_OK) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return present((WitnessCoordinates.document(body)["ID"] as? String)?.takeIf { it.isNotBlank() })
    }

    /** HTTP/1.0 keeps the reply unchunked and lets the daemon close the stream at its end. */
    private fun get(path: String): Pair<Int, ByteArray> {
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            SocketChannel.open(UNIX).use { channel ->
                timer.schedule({ runCatching { channel.close() } }, RUNTIME_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                channel.connect(UnixDomainSocketAddress.of(socket))
                val request = ByteBuffer.wrap("GET $path HTTP/1.0\r\nHost: docker\r\n\r\n".toByteArray())
                while (request.hasRemaining()) check(channel.write(request) > 0)
                return split(drain(channel))
            }
        } finally {
            timer.shutdownNow()
        }
    }

    private fun drain(channel: SocketChannel): ByteArray {
        val reply = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(BUFFER)
        while (channel.read(buffer) >= 0) {
            reply.write(buffer.array(), 0, buffer.position())
            check(reply.size() <= MAX_REPLY)
            buffer.clear()
        }
        return reply.toByteArray()
    }

    private fun split(reply: ByteArray): Pair<Int, ByteArray> {
        val text = reply.toString(Charsets.ISO_8859_1)
        val end = text.indexOf("\r\n\r\n")
        check(end > 0)
        val status =
            present(
                text
                    .lineSequence()
                    .first()
                    .split(' ')
                    .getOrNull(1)
                    ?.toIntOrNull(),
            )
        return status to reply.copyOfRange(end + HEADER_END, reply.size)
    }

    private companion object {
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")
        const val HTTP_NOT_FOUND = 404
        const val HEADER_END = 4
        const val BUFFER = 16_384
        const val MAX_REPLY = 4_194_304
    }
}

private fun <T : Any> present(value: T?): T = value ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

private const val HTTP_OK = 200
private val RUNTIME_TIMEOUT: Duration = Duration.ofSeconds(5)
