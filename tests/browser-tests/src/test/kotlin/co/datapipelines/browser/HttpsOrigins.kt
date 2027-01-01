package co.datapipelines.browser

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * Real HTTPS origins for one browser context over loopback servers (#1239): the browser's proxy, which ends TLS for each
 * host of [upstreams] and passes the bytes unchanged to its loopback port. A host it does not know is refused, so nothing
 * leaves the machine.
 *
 * Playwright's `route.fulfill` cannot stand here: a request that follows a redirect is never offered to a route, and what
 * this proves is where a chain of redirects may end.
 */
internal class HttpsOrigins(
    private val upstreams: Map<String, Int>,
) : AutoCloseable {
    private val loopback = InetAddress.getLoopbackAddress()
    private val server = ServerSocket(0, BACKLOG, loopback)
    private val tls = LoopbackCertificate.context()

    /** The proxy address for `Browser.NewContextOptions.setProxy`; the context must also ignore certificate errors. */
    val proxy: String = "http://127.0.0.1:${server.localPort}"

    init {
        Thread.ofVirtual().start {
            while (!server.isClosed) {
                val browser = runCatching { server.accept() }.getOrNull() ?: continue
                Thread.ofVirtual().start { serve(browser) }
            }
        }
    }

    private fun serve(browser: Socket) =
        browser.use {
            try {
                val port = upstreams[requestedHost(browser.getInputStream())]
                browser.getOutputStream().write((if (port == null) REFUSED else ESTABLISHED).toByteArray(Charsets.US_ASCII))
                if (port != null) relay(browser, port)
            } catch (closed: IOException) {
                // A browser drops connections it opened in advance; the page it loads is what the test asserts.
                println("https origin connection ended: ${closed.javaClass.simpleName}")
            }
        }

    private fun relay(
        browser: Socket,
        port: Int,
    ) {
        val secure = tls.socketFactory.createSocket(browser, null, browser.port, true) as SSLSocket
        secure.useClientMode = false
        Socket(loopback, port).use { upstream ->
            val answers =
                Thread.ofVirtual().start {
                    runCatching { upstream.getInputStream().transferTo(secure.outputStream) }
                    runCatching { secure.close() }
                }
            secure.inputStream.transferTo(upstream.getOutputStream())
            upstream.shutdownOutput()
            answers.join()
        }
    }

    /** The host of `CONNECT host:443`, read up to the blank line that ends the request; empty for anything else. */
    private fun requestedHost(input: InputStream): String {
        val head = ByteArrayOutputStream()
        while (!head.toString(Charsets.US_ASCII).endsWith("\r\n\r\n") && head.size() < MAX_HEAD) {
            val next = input.read()
            if (next < 0) break
            head.write(next)
        }
        val target =
            head
                .toString(Charsets.US_ASCII)
                .lineSequence()
                .first()
                .split(' ')
        return target
            .getOrNull(1)
            ?.takeIf { target.first() == "CONNECT" && it.endsWith(":443") }
            .orEmpty()
            .substringBefore(':')
    }

    override fun close() = server.close()

    private companion object {
        const val BACKLOG = 50
        const val MAX_HEAD = 8192
        const val ESTABLISHED = "HTTP/1.1 200 Connection Established\r\n\r\n"
        const val REFUSED = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    }
}

/** A self-signed certificate made for this JVM and never written to disk; the JDK can sign one but has no public builder. */
private object LoopbackCertificate {
    private const val SEQUENCE = 0x30
    private const val SET = 0x31
    private const val INTEGER = 0x02
    private const val BIT_STRING = 0x03
    private const val UTF8 = 0x0C
    private const val UTC_TIME = 0x17
    private const val KEY_BITS = 2048
    private const val LONG_FORM = 0x80
    private const val BYTE = 8
    private const val DAY_SECONDS = 86_400L

    /** `sha256WithRSAEncryption` with its NULL parameter, and `commonName`, as DER. */
    private val SHA256_RSA = bytes("300d06092a864886f70d01010b0500")
    private val COMMON_NAME = bytes("0603550403")

    fun context(): SSLContext {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()
        val name = der(SEQUENCE, der(SET, der(SEQUENCE, COMMON_NAME, der(UTF8, "example.test".toByteArray()))))
        val now = Instant.now()
        val validity = der(SEQUENCE, time(now.minusSeconds(DAY_SECONDS)), time(now.plusSeconds(DAY_SECONDS)))
        val body = der(SEQUENCE, der(INTEGER, byteArrayOf(1)), SHA256_RSA, name, validity, name, keys.public.encoded)
        val signature =
            Signature.getInstance("SHA256withRSA").run {
                initSign(keys.private)
                update(body)
                sign()
            }
        val encoded = der(SEQUENCE, body, SHA256_RSA, der(BIT_STRING, byteArrayOf(0), signature))
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(encoded.inputStream())
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("origin", keys.private, CharArray(0), arrayOf(certificate))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        return SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
    }

    private fun time(at: Instant): ByteArray =
        der(
            UTC_TIME,
            DateTimeFormatter
                .ofPattern("yyMMddHHmmss'Z'")
                .withZone(ZoneOffset.UTC)
                .format(at)
                .toByteArray(),
        )

    private fun der(
        tag: Int,
        vararg parts: ByteArray,
    ): ByteArray {
        val content = parts.fold(ByteArray(0)) { all, part -> all + part }
        val size =
            content.size
                .toBigInteger()
                .toByteArray()
                .dropWhile { it == 0.toByte() }
        val length = if (content.size < LONG_FORM) listOf(content.size.toByte()) else listOf((LONG_FORM + size.size).toByte()) + size
        return byteArrayOf(tag.toByte()) + length.toByteArray() + content
    }

    private fun bytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(2 * BYTE).toByte() }.toByteArray()
}
