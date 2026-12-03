package com.example.dashboardrelay

import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelOption
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.ssl.SslHandler
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.ReactiveHttpOutputMessage
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.BodyExtractors
import org.springframework.web.reactive.function.BodyInserter
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.netty.http.Http11SslContextSpec
import reactor.netty.http.client.HttpClient
import reactor.netty.http.client.HttpClientRequest
import reactor.netty.resources.ConnectionProvider
import reactor.netty.tcp.SslProvider
import reactor.util.context.Context
import java.net.URI
import java.time.Duration

/**
 * The upstream call (R7, R9), with `WebClient` on Reactor Netty. Three choices make it a relay's client:
 * - Redirects are never followed (Reactor Netty's default, kept explicit) and nothing is decompressed.
 * - The certificate is verified by the default trust store, or by the one in `RELAY_UPSTREAM_CA_FILE`; no option
 *   turns verification off. The line that builds the client is [httpClient].
 * - It reports both moments of a new connection to the call that asked for it ([UpstreamHooks]): the dial and the
 *   usable connection (TCP connected for `http`, the verified TLS handshake for `https`), so the relay runs the
 *   connect and headers clocks itself (docs/dashboard-relay.md section 7). The client's own connect and handshake
 *   limits are set to the same value as backstops.
 *
 * Reactor Netty adds `User-Agent: ReactorNetty/<version>`, and an `Accept` for every type when none is set; both are
 * removed per request, so the upstream request carries R7's headers and nothing else.
 *
 * Its connections are its own pool, closed with the application ([close]).
 */
class UpstreamClient(
    private val settings: RelaySettings,
) : UpstreamCalls,
    AutoCloseable {
    private val connections: ConnectionProvider =
        ConnectionProvider
            .builder("dashboard-relay")
            .maxConnections(settings.maxStreams + PLAIN_CONNECTIONS)
            .pendingAcquireTimeout(Duration.ofMillis(settings.connectMs))
            .build()

    private val httpClient: HttpClient =
        HttpClient
            .create(connections)
            .followRedirect(false)
            .compress(false)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, settings.connectMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .let { client -> if (settings.dpOrigin.startsWith("https:")) secured(client) else client }
            .doOnChannelInit { observer, channel, _ ->
                val hooks = observer.currentContext().getOrDefault<UpstreamHooks>(HOOKS, null)
                if (hooks != null) {
                    hooks.dialStarted()
                    channel.pipeline().addFirst(WATCH, ConnectWatch(hooks, channel.pipeline().get(SslHandler::class.java)))
                }
            }.doOnRequest { request, _ ->
                request.currentContextView().getOrDefault<UpstreamHooks>(HOOKS, null)?.requestReady()
            }

    private val webClient: WebClient = WebClient.builder().clientConnector(ReactorClientHttpConnector(httpClient)).build()

    /** Closes the pool's connections; Spring calls it when the application stops. */
    override fun close() {
        connections.dispose()
    }

    private fun secured(client: HttpClient): HttpClient =
        client.secure { spec ->
            val ca = settings.upstreamCaFile
            val context: SslProvider.GenericSslContextSpec<*> =
                Http11SslContextSpec.forClient().let { if (ca == null) it else it.configure { b -> b.trustManager(ca.toFile()) } }
            spec
                .sslContext(context)
                .handshakeTimeout(Duration.ofMillis(settings.connectMs))
        }

    /**
     * One upstream request: suspends until the status and headers arrive, with a body that is read only as the relay
     * asks for each piece (R18). Every status is an answer, not an error.
     */
    override suspend fun call(
        method: HttpMethod,
        relPath: String,
        headers: Map<String, String>,
        body: ByteArray?,
        hooks: UpstreamHooks,
    ): UpstreamAnswer {
        val request =
            webClient
                .method(method)
                .uri(URI(settings.dpOrigin + relPath))
                .headers { out -> headers.forEach { (name, value) -> out.set(name, value) } }
                .httpRequest { request ->
                    val native = request.getNativeRequest<HttpClientRequest>().requestHeaders()
                    native.remove(HttpHeaderNames.USER_AGENT)
                    if ("accept" !in headers) native.remove(HttpHeaderNames.ACCEPT)
                }
        // The body as the browser sent it, byte for byte: no encoder sees it, so no content type is added or changed.
        val spec: WebClient.RequestHeadersSpec<*> =
            if (body == null) request else request.body(rawBody(body))
        val entity =
            spec
                .retrieve()
                .onStatus({ true }) { Mono.empty() }
                .toEntityFlux(BodyExtractors.toDataBuffers())
                .contextWrite(Context.of(HOOKS, hooks))
                .awaitAnswer { late -> late.body?.let { PieceReader(it).close() } }
        return UpstreamAnswer(entity.statusCode.value(), entity.headers, entity.body?.let { PieceReader(it) } ?: PieceSource.EMPTY)
    }

    private fun rawBody(body: ByteArray): BodyInserter<ByteArray, ReactiveHttpOutputMessage> =
        BodyInserter { message, _ -> message.writeWith(Mono.just(message.bufferFactory().wrap(body))) }

    /** Sees the TCP connection open and, on `https`, the handshake's verdict; then leaves the pipeline. */
    private class ConnectWatch(
        private val hooks: UpstreamHooks,
        private val ssl: SslHandler?,
    ) : ChannelInboundHandlerAdapter() {
        override fun channelActive(ctx: ChannelHandlerContext) {
            hooks.tcpConnected()
            if (ssl == null) {
                hooks.usable()
            } else {
                ssl.handshakeFuture().addListener { done ->
                    if (done.isSuccess) {
                        hooks.tlsVerified()
                        hooks.usable()
                    } else {
                        hooks.tlsRefused(done.cause()?.javaClass?.simpleName ?: "unknown")
                    }
                }
            }
            ctx.fireChannelActive()
            ctx.pipeline().remove(this)
        }
    }

    private companion object {
        const val HOOKS = "dashboard-relay.upstream-hooks"
        const val WATCH = "dashboard-relay.connect-watch"

        /** Connections beyond the stream limit for the three plain routes and the files. */
        const val PLAIN_CONNECTIONS = 64
    }
}

/** What one relayed answer needs: the upstream request, and what the answer passes and sets. */
class CallPlan(
    val method: HttpMethod,
    val relPath: String,
    val upstreamHeaders: Map<String, String>,
    val body: ByteArray?,
    val stream: Boolean,
    val file: Boolean,
    val passHeaders: List<String>,
    val setHeaders: Map<String, String>,
    val cors: Map<String, String>,
)

/** The upstream call as [RelayCall] makes it (R7, R9); [UpstreamClient] is the real one. */
interface UpstreamCalls {
    /** One upstream request: suspends until the answer's status and headers arrive. Every status is an answer. */
    suspend fun call(
        method: HttpMethod,
        relPath: String,
        headers: Map<String, String>,
        body: ByteArray?,
        hooks: UpstreamHooks,
    ): UpstreamAnswer
}

/** The upstream's status and headers, and its body, read one piece at a time. */
class UpstreamAnswer(
    val status: Int,
    val headers: HttpHeaders,
    val body: PieceSource,
)

/** The moments of one upstream call, reported by [UpstreamClient] on the client's event loop. */
interface UpstreamHooks {
    /** A new connection's dial starts (a reused connection has none). */
    fun dialStarted()

    fun tcpConnected()

    fun tlsVerified()

    fun tlsRefused(code: String)

    /** The new connection can carry the request: connected (`http`) or its handshake verified (`https`). */
    fun usable()

    /** The request is about to be sent on a usable connection, new or reused. */
    fun requestReady()
}
