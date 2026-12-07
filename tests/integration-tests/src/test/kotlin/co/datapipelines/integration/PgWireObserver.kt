package co.datapipelines.integration

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * **What a fixture datasource was actually asked to run (#1135 r3 F7)** — a loopback relay in front of a Postgres the
 * test owns, reading the frontend protocol as it passes: every simple `Query`, and every extended-protocol `Bind` with
 * the statement text its `Parse` carried, the parameter type OIDs and the bound values. The datasource is registered
 * with [urlFor]'s address, so every statement the application sends to it crosses this relay; what the application
 * RECORDS about its evaluations plays no part in the count.
 *
 * [hold] keeps a matching statement's `Bind` from reaching the server until released, so a test can hold an evaluation
 * at its selector deterministically (a stream kept open, a request held in flight).
 *
 * Plain protocol only: the relay answers nothing itself and forwards an `SSLRequest`; the test containers run without
 * TLS, so the server's `N` keeps the session readable. A TLS session would be opaque — [PgWireObserverTest] fails then.
 */
class PgWireObserver(
    private val upstreamHost: String,
    private val upstreamPort: Int,
) : AutoCloseable {
    /** One statement the server was asked to execute: its text, parameter type OIDs and bound values (text form). */
    data class Execution(
        val connection: Int,
        val sql: String,
        val parameterTypes: List<Int>,
        val values: List<String?>,
    )

    /** A statement held before the server sees its `Bind`. */
    class Hold internal constructor(
        internal val matches: (String) -> Boolean,
    ) {
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)

        /** Whether a matching statement reached the relay within [seconds]. */
        fun awaitHeld(seconds: Long): Boolean = reached.await(seconds, TimeUnit.SECONDS)

        fun release() = released.countDown()

        internal fun block() {
            reached.countDown()
            released.await(HOLD_CEILING_SECONDS, TimeUnit.SECONDS)
        }
    }

    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val recorded = CopyOnWriteArrayList<Execution>()
    private val holds = CopyOnWriteArrayList<Hold>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val connections = AtomicInteger()
    private val threads = Executors.newCachedThreadPool { runnable -> Thread(runnable, "pg-wire-observer").apply { isDaemon = true } }

    init {
        threads.execute(::accept)
    }

    val port: Int get() = server.localPort

    /** [jdbcUrl] (a `jdbc:postgresql://host:port/db…` address) pointed at this relay instead. */
    fun urlFor(jdbcUrl: String): String {
        val match = requireNotNull(JDBC_URL.matchEntire(jdbcUrl)) { "not a jdbc:postgresql URL with a host and port: $jdbcUrl" }
        return "jdbc:postgresql://localhost:$port${match.groupValues[1]}"
    }

    /** Everything executed so far, in arrival order. */
    fun executions(): List<Execution> = recorded.toList()

    /** A position to read [since] from. */
    fun mark(): Int = recorded.size

    fun since(mark: Int): List<Execution> = recorded.toList().drop(mark)

    /** Holds the next statement whose text satisfies [matches] before its `Bind` reaches the server. */
    fun hold(matches: (String) -> Boolean): Hold = Hold(matches).also(holds::add)

    override fun close() {
        holds.forEach(Hold::release)
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        threads.shutdownNow()
    }

    private fun accept() {
        while (!server.isClosed) {
            val client = runCatching { server.accept() }.getOrNull() ?: return
            val upstream =
                runCatching { Socket(upstreamHost, upstreamPort) }.getOrElse {
                    client.close()
                    continue
                }
            sockets += client
            sockets += upstream
            val id = connections.incrementAndGet()
            // Either side ending closes both: the relay never keeps a half-open session.
            threads.execute {
                relay(
                    client,
                    upstream,
                ) { frontend(DataInputStream(client.getInputStream()), upstream.getOutputStream(), id) }
            }
            threads.execute { relay(client, upstream) { copy(upstream.getInputStream(), client.getOutputStream()) } }
        }
    }

    private inline fun relay(
        client: Socket,
        upstream: Socket,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (_: IOException) {
            // A closed socket ends the relay; nothing to record.
        } finally {
            runCatching { client.close() }
            runCatching { upstream.close() }
        }
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
    ) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    /** The frontend stream: untyped startup packets until the startup message, then typed messages. */
    private fun frontend(
        input: DataInputStream,
        output: OutputStream,
        connection: Int,
    ) {
        try {
            while (true) {
                val length = input.readInt()
                val body = ByteArray(length - Int.SIZE_BYTES).also(input::readFully)
                forward(output, null, length, body)
                val code = ByteBuffer.wrap(body, 0, Int.SIZE_BYTES).int
                if (code == CANCEL_REQUEST) return
                if (code != SSL_REQUEST && code != GSS_REQUEST) break
            }
            val statements = HashMap<String, Pair<String, List<Int>>>()
            while (true) {
                val type = input.read()
                if (type < 0) return
                val length = input.readInt()
                val body = ByteArray(length - Int.SIZE_BYTES).also(input::readFully)
                observe(type.toChar(), body, statements, connection)
                forward(output, type, length, body)
            }
        } catch (_: EOFException) {
            // The client closed its side.
        }
    }

    private fun forward(
        output: OutputStream,
        type: Int?,
        length: Int,
        body: ByteArray,
    ) {
        val frame = ByteArrayOutputStream(body.size + Int.SIZE_BYTES + 1)
        if (type != null) frame.write(type)
        frame.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(length).array())
        frame.write(body)
        output.write(frame.toByteArray())
        output.flush()
    }

    private fun observe(
        type: Char,
        body: ByteArray,
        statements: MutableMap<String, Pair<String, List<Int>>>,
        connection: Int,
    ) {
        val reader = Reader(body)
        when (type) {
            'Q' -> {
                val sql = reader.cstring()
                holdIfMatched(sql)
                recorded += Execution(connection, sql, emptyList(), emptyList())
            }

            'P' -> {
                val name = reader.cstring()
                val sql = reader.cstring()
                val types = List(reader.short()) { reader.int() }
                statements[name] = sql to types
            }

            'B' -> {
                reader.cstring()
                val (sql, types) = statements[reader.cstring()] ?: ("<unknown statement>" to emptyList())
                val formats = List(reader.short()) { reader.short() }
                val values =
                    List(reader.short()) { index ->
                        val size = reader.int()
                        if (size < 0) {
                            null
                        } else {
                            val bytes = reader.bytes(size)
                            val binary = (if (formats.size == 1) formats[0] else formats.getOrElse(index) { 0 }) == 1
                            if (binary) "<binary:${bytes.joinToString("") { "%02x".format(it) }}>" else String(bytes, Charsets.UTF_8)
                        }
                    }
                holdIfMatched(sql)
                recorded += Execution(connection, sql, types, values)
            }
        }
    }

    private fun holdIfMatched(sql: String) {
        val hold = holds.firstOrNull { it.matches(sql) } ?: return
        holds.remove(hold)
        hold.block()
    }

    private class Reader(
        private val body: ByteArray,
    ) {
        private var at = 0

        fun cstring(): String {
            val end = (at until body.size).first { body[it] == 0.toByte() }
            return String(body, at, end - at, Charsets.UTF_8).also { at = end + 1 }
        }

        fun short(): Int =
            ByteBuffer
                .wrap(body, at, Short.SIZE_BYTES)
                .short
                .toInt()
                .also { at += Short.SIZE_BYTES }

        fun int(): Int = ByteBuffer.wrap(body, at, Int.SIZE_BYTES).int.also { at += Int.SIZE_BYTES }

        fun bytes(size: Int): ByteArray = body.copyOfRange(at, at + size).also { at += size }
    }

    companion object {
        /** `varchar` — the type pgjdbc declares for a `setString` argument (its default `stringtype`). */
        const val VARCHAR_OID = 1043
        private const val SSL_REQUEST = 80_877_103
        private const val GSS_REQUEST = 80_877_104
        private const val CANCEL_REQUEST = 80_877_102
        private const val BACKLOG = 50
        private const val BUFFER = 8_192
        private const val HOLD_CEILING_SECONDS = 60L
        private val JDBC_URL = Regex("^jdbc:postgresql://[^/]+(/.*)$")
    }
}
