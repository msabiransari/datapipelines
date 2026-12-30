package co.datapipelines.pages.operator

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal, zero-dependency, bounded-timeout RESP2 TCP client for operator Redis 7 commands (`pages-recovery`
 * and ACL verification). No redirects, no automatic retries.
 */
class RespRedisClient(
    host: String,
    port: Int,
    connectTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
    readTimeoutMs: Int = DEFAULT_TIMEOUT_MS,
) : Closeable {
    private val socket = Socket()
    private val input: BufferedInputStream
    private val output: BufferedOutputStream

    init {
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket.soTimeout = readTimeoutMs
        input = BufferedInputStream(socket.getInputStream())
        output = BufferedOutputStream(socket.getOutputStream())
    }

    /** Executes one RESP2 command and returns the parsed reply. Throws [RedisErrorException] on `-ERR` replies. */
    fun command(vararg args: String): Any? = commandList(args.asList())

    /** Executes one RESP2 command from a list of arguments without spread copying. */
    fun commandList(args: List<String>): Any? {
        writeArray(args)
        val reply = readReply()
        if (reply is RedisError) throw RedisErrorException(reply.message)
        return reply
    }

    /** Authenticates with Redis 7 ACL username + password. */
    fun auth(
        username: String,
        password: String,
    ) {
        val reply = command("AUTH", username, password)
        check(reply == "OK") { "Redis AUTH failed" }
    }

    /** Verifies Redis `ROLE` reports `master`. */
    fun requireMasterRole() {
        val role = command("ROLE") as? List<*> ?: throw IOException("Unexpected ROLE reply")
        check(role.firstOrNull() == "master") { "Redis instance is not master: ${role.firstOrNull()}" }
    }

    /** Reads `run_id` from `INFO server`. */
    fun serverRunId(): String {
        val info = command("INFO", "server") as? String ?: throw IOException("Unexpected INFO server reply")
        val line = info.lineSequence().firstOrNull { it.startsWith("run_id:") }
        val runId = line?.substringAfter("run_id:")?.trim().orEmpty()
        check(runId.isNotEmpty() && runId.none(Char::isWhitespace)) { "Missing run_id in INFO server" }
        return runId
    }

    /** Loads a Lua script via `SCRIPT LOAD` and returns its lowercase 40-hex SHA-1. */
    fun scriptLoad(source: String): String {
        val sha = command("SCRIPT", "LOAD", source) as? String ?: throw IOException("Unexpected SCRIPT LOAD reply")
        return sha.lowercase()
    }

    /** Scans all keys matching [pattern] and deletes them in bounded batches. */
    fun deleteByPattern(pattern: String): Int {
        var cursor = "0"
        var deleted = 0
        do {
            val reply =
                command("SCAN", cursor, "MATCH", pattern, "COUNT", "200") as? List<*>
                    ?: throw IOException("Unexpected SCAN reply")
            cursor = reply[0] as? String ?: throw IOException("Invalid SCAN cursor")
            val keys = (reply[1] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            if (keys.isNotEmpty()) {
                val res = commandList(listOf("DEL") + keys) as? Long ?: 0L
                deleted += res.toInt()
            }
        } while (cursor != "0")
        return deleted
    }

    override fun close() {
        runCatching { socket.close() }
    }

    private fun writeArray(args: List<String>) {
        val buf = ByteArrayOutputStream()
        buf.write("*${args.size}\r\n".toByteArray(Charsets.UTF_8))
        for (arg in args) {
            val bytes = arg.toByteArray(Charsets.UTF_8)
            buf.write("$${bytes.size}\r\n".toByteArray(Charsets.UTF_8))
            buf.write(bytes)
            buf.write("\r\n".toByteArray(Charsets.UTF_8))
        }
        output.write(buf.toByteArray())
        output.flush()
    }

    @Suppress("ReturnCount")
    private fun readReply(): Any? {
        val prefix = input.read()
        if (prefix < 0) throw IOException("Unexpected EOF from Redis")
        return when (prefix.toChar()) {
            '+' -> readLine()
            '-' -> RedisError(readLine())
            ':' -> readLine().toLong()
            '$' -> readBulkString()
            '*' -> readArray()
            else -> throw IOException("Unsupported RESP prefix: ${prefix.toChar()}")
        }
    }

    private fun readBulkString(): String? {
        val len = readLine().toInt()
        if (len < 0) return null
        val bytes = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(bytes, offset, len - offset)
            if (n < 0) throw IOException("Unexpected EOF reading bulk string")
            offset += n
        }
        val cr = input.read()
        val lf = input.read()
        if (cr != '\r'.code || lf != '\n'.code) throw IOException("Malformed bulk string terminator")
        return bytes.toString(Charsets.UTF_8)
    }

    private fun readArray(): List<Any?>? {
        val count = readLine().toInt()
        if (count < 0) return null
        return List(count) { readReply() }
    }

    private fun readLine(): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("Unexpected EOF reading RESP line")
            if (b == '\r'.code) {
                val lf = input.read()
                if (lf != '\n'.code) throw IOException("Expected LF after CR in RESP line")
                return out.toString(Charsets.UTF_8)
            }
            out.write(b)
        }
    }

    private data class RedisError(
        val message: String,
    )

    class RedisErrorException(
        message: String,
    ) : RuntimeException(message)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 2_000
    }
}
