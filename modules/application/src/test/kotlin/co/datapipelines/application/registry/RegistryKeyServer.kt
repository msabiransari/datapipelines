package co.datapipelines.application.registry

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Loopback key set for the credential pin and replay tests. */
internal class RegistryKeyServer : AutoCloseable {
    val requests = AtomicInteger()

    @Volatile var body = ByteArray(0)

    @Volatile var status = 200

    @Volatile var beforeReply: () -> Unit = {}

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val origin = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/jwks") { exchange ->
            requests.incrementAndGet()
            beforeReply()
            val bytes = body
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}
