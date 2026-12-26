package co.datapipelines.integration

import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * S3 pass-through until armed; once armed, Parquet column-chunk GETs (`Range` >= 64 KiB or full GET) receive
 * a 4 KiB/s trickle response (`206 Partial Content` matching the exact byte span, or `200 OK` of 10,000,000 bytes).
 * Every pass-through leg forces `Connection: close` so neither `httpfs`'s connection cache nor Envoy can reuse a
 * pass-through socket for a later column-chunk Parquet GET. Every request head is recorded before it is answered.
 *
 * From the moment [close] is entered, every socket this proxy holds or later obtains is closed and never served,
 * and [arm] closes every socket it removes from tracking, however the accept thread, a pass-through's upstream
 * connect and the caller interleave.
 *
 * @param afterAccept test seam: runs on the accept thread after the listener accepted a connection and before
 *   that socket joins tracking.
 * @param insideArm test seam: runs inside [arm] after arming and before the tracked sockets are taken.
 */
internal class ReaderTrickleProxy(
    private val host: String,
    private val port: Int,
    private val chunkDelayMillis: Long = SECOND_MILLIS,
    private val afterAccept: () -> Unit = {},
    private val insideArm: () -> Unit = {},
) : AutoCloseable {
    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val lock = Any()
    private val sockets = mutableListOf<Socket>()
    private val seenRequests = CopyOnWriteArrayList<SeenRequest>()
    private val armed = AtomicBoolean(false)

    @Volatile private var closed = false
    val arrived = CountDownLatch(1)
    val bytes = AtomicLong()
    val endpoint: String get() = "http://127.0.0.1:${server.localPort}"
    val requests: List<SeenRequest> get() = seenRequests.toList()

    /** Tracked sockets that are not closed yet. */
    val openSockets: Int get() = synchronized(lock) { sockets.count { !it.isClosed } }

    init {
        daemon { accept() }
    }

    /** Drop keepalives so the first request after arming has a complete request header. */
    fun arm() {
        armed.set(true)
        insideArm()
        takeSockets(closing = false).forEach { runCatching { it.close() } }
    }

    private fun accept() {
        while (!server.isClosed) {
            val client =
                try {
                    server.accept()
                } catch (_: IOException) {
                    return
                }
            afterAccept()
            if (track(client) != null) daemon { serve(client) }
        }
    }

    /** Adds [socket] to tracking, or closes it and answers null once the proxy is closed. */
    private fun track(socket: Socket): Socket? {
        val tracked =
            synchronized(lock) {
                if (closed) {
                    false
                } else {
                    sockets += socket
                    true
                }
            }
        if (!tracked) runCatching { socket.close() }
        return socket.takeIf { tracked }
    }

    /** Marks the proxy closed when [closing] and hands out every tracked socket, leaving tracking empty. */
    private fun takeSockets(closing: Boolean): List<Socket> =
        synchronized(lock) {
            if (closing) closed = true
            sockets.toList().also { sockets.clear() }
        }

    private fun serve(client: Socket) {
        try {
            val request = parseRequest(readHeader(client.getInputStream()))
            seenRequests += SeenRequest(request.method, request.target, request.headers.keys.toSet())
            val plan = tricklePlan(request)
            if (plan != null) {
                writeTrickle(client, plan)
            } else {
                passThrough(client, request)
            }
        } catch (_: IOException) {
            // Test teardown or the reader closed the socket.
        } finally {
            runCatching { client.close() }
        }
    }

    private fun tricklePlan(request: ParsedRequest): TricklePlan? {
        val isArmedParquetGet = armed.get() && request.method == "GET" && request.target.contains(".parquet")
        val rangeHeader = if (isArmedParquetGet) request.headers["range"] else return null
        return when {
            rangeHeader == null -> {
                TricklePlan(
                    statusAndHeaders =
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: $FULL_RESPONSE_BYTES\r\n" +
                            "Content-Type: application/octet-stream\r\n" +
                            "Connection: close\r\n\r\n",
                    totalBytes = FULL_RESPONSE_BYTES,
                )
            }

            else -> {
                parseClosedRange(rangeHeader)
                    ?.takeIf { it.length >= MIN_TRICKLE_RANGE_BYTES }
                    ?.let { span ->
                        val completeLength = maxOf(span.end + 1L, FULL_RESPONSE_BYTES)
                        TricklePlan(
                            statusAndHeaders =
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes ${span.start}-${span.end}/$completeLength\r\n" +
                                    "Content-Length: ${span.length}\r\n" +
                                    "Content-Type: application/octet-stream\r\n" +
                                    "Connection: close\r\n\r\n",
                            totalBytes = span.length,
                        )
                    }
            }
        }
    }

    private fun writeTrickle(
        client: Socket,
        plan: TricklePlan,
    ) {
        val output = client.getOutputStream()
        output.write(plan.statusAndHeaders.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
        arrived.countDown()
        var remaining = plan.totalBytes
        val fullChunk = ByteArray(CHUNK)
        while (remaining > 0L && !client.isClosed && !closed) {
            val toWrite = minOf(CHUNK.toLong(), remaining).toInt()
            output.write(fullChunk, 0, toWrite)
            output.flush()
            bytes.addAndGet(toWrite.toLong())
            remaining -= toWrite
            if (remaining > 0L && chunkDelayMillis > 0L) {
                Thread.sleep(chunkDelayMillis)
            }
        }
        runCatching { client.shutdownOutput() }
        runCatching { client.close() }
    }

    private fun passThrough(
        client: Socket,
        request: ParsedRequest,
    ) {
        val upstream = track(Socket(host, port)) ?: return
        try {
            val forwardedHead = forceConnectionClose(request.rawHead)
            upstream.getOutputStream().write(forwardedHead.toByteArray(StandardCharsets.ISO_8859_1))
            upstream.getOutputStream().flush()
            daemon { copy(client.getInputStream(), upstream) }
            val upstreamIn = upstream.getInputStream()
            val rawResponseHead = readHeader(upstreamIn)
            val responseHead = forceConnectionClose(rawResponseHead)
            client.getOutputStream().write(responseHead.toByteArray(StandardCharsets.ISO_8859_1))
            client.getOutputStream().flush()
            val bodyLength = responseBodyLength(request.method, rawResponseHead)
            if (bodyLength != null) {
                copyBytes(upstreamIn, client, bodyLength)
            } else {
                copy(upstreamIn, client)
            }
        } finally {
            runCatching { upstream.close() }
            runCatching { client.shutdownOutput() }
        }
    }

    private fun responseBodyLength(
        requestMethod: String,
        responseHead: String,
    ): Long? {
        val lines = responseHead.removeSuffix("\r\n\r\n").split("\r\n")
        val statusCode =
            lines
                .firstOrNull()
                ?.split(" ")
                ?.getOrNull(1)
                ?.toIntOrNull()
        val hasNoBody = requestMethod.equals("HEAD", ignoreCase = true) || statusCode == HTTP_NO_CONTENT || statusCode == HTTP_NOT_MODIFIED
        val contentLength =
            lines
                .drop(1)
                .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toLongOrNull()
        return if (hasNoBody) 0L else contentLength
    }

    private fun copyBytes(
        input: InputStream,
        target: Socket,
        maxBytes: Long,
    ) {
        val output = target.getOutputStream()
        val buffer = ByteArray(CHUNK)
        var remaining = maxBytes
        while (remaining > 0L) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            output.write(buffer, 0, read)
            remaining -= read
        }
        output.flush()
    }

    private fun forceConnectionClose(rawHead: String): String {
        val lines = rawHead.removeSuffix("\r\n\r\n").split("\r\n")
        val kept =
            lines.filterIndexed { index, line ->
                if (index == 0) {
                    true
                } else {
                    val name = line.substringBefore(':').trim().lowercase()
                    name != "connection" && name != "proxy-connection"
                }
            }
        return (kept + "Connection: close").joinToString("\r\n") + "\r\n\r\n"
    }

    private fun parseRequest(rawHead: String): ParsedRequest {
        val lines = rawHead.removeSuffix("\r\n\r\n").split("\r\n")
        val parts = lines.first().split(" ")
        val headers =
            lines
                .drop(1)
                .filter { ':' in it }
                .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        return ParsedRequest(
            method = parts.getOrElse(0) { "" },
            target = parts.getOrElse(1) { "" },
            headers = headers,
            rawHead = rawHead,
        )
    }

    private fun parseClosedRange(header: String): ByteRange? =
        CLOSED_RANGE_REGEX.matchEntire(header.trim())?.let { match ->
            val start = match.groupValues[1].toLongOrNull()
            val end = match.groupValues[2].toLongOrNull()
            if (start != null && end != null && start <= end) ByteRange(start, end, end - start + 1L) else null
        }

    private fun readHeader(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < HEADER_LIMIT) {
            val byte = input.read()
            if (byte < 0) throw IOException("request ended before header")
            bytes.write(byte)
            val text = bytes.toString(StandardCharsets.ISO_8859_1)
            if (text.endsWith("\r\n\r\n")) return text
        }
        throw IOException("oversized test request header")
    }

    private fun copy(
        input: InputStream,
        target: Socket,
    ) {
        try {
            input.copyTo(target.getOutputStream())
        } catch (_: IOException) {
            // closed by test
        } finally {
            // Carry EOF across the proxy: otherwise a closed upstream looks like a stalled keep-alive to its client.
            runCatching { target.shutdownOutput() }
        }
    }

    override fun close() {
        val held = takeSockets(closing = true)
        server.close()
        held.forEach { runCatching { it.close() } }
    }

    private fun daemon(body: () -> Unit) {
        Thread(body, "reader-trickle-proxy").apply { isDaemon = true }.start()
    }

    /** One request head as this store read it: header names lower-cased, never a header value. */
    data class SeenRequest(
        val method: String,
        val target: String,
        val headerNames: Set<String>,
    )

    private data class ParsedRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val rawHead: String,
    )

    private data class ByteRange(
        val start: Long,
        val end: Long,
        val length: Long,
    )

    private data class TricklePlan(
        val statusAndHeaders: String,
        val totalBytes: Long,
    )

    companion object {
        private const val BACKLOG = 50
        private const val CHUNK = 4096
        private const val SECOND_MILLIS = 1000L
        private const val HEADER_LIMIT = 65_536
        private const val HTTP_NO_CONTENT = 204
        private const val HTTP_NOT_MODIFIED = 304
        internal const val MIN_TRICKLE_RANGE_BYTES = 65_536L
        internal const val FULL_RESPONSE_BYTES = 10_000_000L
        private val CLOSED_RANGE_REGEX = Regex("^bytes=(\\d+)-(\\d+)$", RegexOption.IGNORE_CASE)
        const val WAIT_SECONDS = 95L
        const val START_SECONDS = 15L
    }
}

/**
 * Shared test seeder for the trickle E2E suites ([ManagedLakeEgressProxyE2eTest], [ManagedLakeReadsTrickleE2eTest]):
 * writes and commits an ~8.0 MB (`500,000`-row, single-row-group, uncompressed) Iceberg v2 snapshot for `sales.trips`
 * so a single `fare` column-chunk `Range` read spans ~4.0 MB and trickles past [ReaderTrickleProxy.WAIT_SECONDS]
 * (`95 s`) and Envoy's egress max-age (`~108 s`) under RFC-9110 `206 Partial Content` framing.
 *
 * Uses reflection against Iceberg on `:tests:integration-tests`'s runtime classpath (through `:modules:app`) and
 * `TableMetadataParser.overwrite` so seeding is idempotent across suites sharing the same JVM.
 */
internal object TrickleTripsSnapshot {
    private const val ROWS = 500_000L
    private const val TABLE_PREFIX = "iceberg/trips_trickle"
    private const val DATA_KEY = "$TABLE_PREFIX/data/00000-0-trips-trickle.parquet"
    private const val METADATA_KEY = "$TABLE_PREFIX/metadata/00001-trips-trickle.metadata.json"

    fun seed(
        s3: S3Client,
        bucket: String,
    ): String {
        val tempDir = Files.createTempDirectory("dp1228-trickle-trips")
        try {
            val parquetPath = tempDir.resolve("trips.parquet")
            writeUncompressedParquet(parquetPath)
            val parquetBytes = Files.size(parquetPath)
            s3.putObject({ it.bucket(bucket).key(DATA_KEY) }, RequestBody.fromFile(parquetPath))
            return commitAndUploadMetadata(s3, bucket, parquetBytes)
        } finally {
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private fun writeUncompressedParquet(parquetPath: Path) {
        DriverManager.getConnection("jdbc:duckdb:").use { duck ->
            duck.createStatement().use { st ->
                st.execute(
                    "COPY (" +
                        "SELECT i::BIGINT AS id, DATE '2026-01-01' AS pickup_date, " +
                        "(CAST(i AS DOUBLE) * 0.5 + 1.0) AS fare, 'dp' AS company " +
                        "FROM range($ROWS) t(i)" +
                        ") TO '$parquetPath' (" +
                        "FORMAT PARQUET, COMPRESSION UNCOMPRESSED, ROW_GROUP_SIZE $ROWS, " +
                        "FIELD_IDS {id: 1, pickup_date: 2, fare: 3, company: 4}" +
                        ")",
                )
            }
        }
    }

    private fun commitAndUploadMetadata(
        s3: S3Client,
        bucket: String,
        parquetBytes: Long,
    ): String {
        val tableLocation = "s3://$bucket/$TABLE_PREFIX"
        val dataUri = "s3://$bucket/$DATA_KEY"
        val metadataUri = "s3://$bucket/$METADATA_KEY"
        val io = cls("org.apache.iceberg.inmemory.InMemoryFileIO").getDeclaredConstructor().newInstance()
        val written = mutableListOf<String>()
        try {
            val schema = tripsSchema()
            val spec = cls("org.apache.iceberg.PartitionSpec").getMethod("unpartitioned").invoke(null)
            val initialMeta =
                cls("org.apache.iceberg.TableMetadata")
                    .getMethod(
                        "newTableMetadata",
                        cls("org.apache.iceberg.Schema"),
                        cls("org.apache.iceberg.PartitionSpec"),
                        String::class.java,
                        Map::class.java,
                    ).invoke(null, schema, spec, tableLocation, emptyMap<String, String>())
            var currentMeta: Any = initialMeta
            val ops =
                createTableOperations(io, tableLocation, { currentMeta }) { next ->
                    overwriteMetadata(io, metadataUri, next)
                    currentMeta = readMetadata(io, metadataUri)
                    written += metadataUri
                }
            val table =
                cls("org.apache.iceberg.BaseTable")
                    .getConstructor(cls("org.apache.iceberg.TableOperations"), String::class.java)
                    .newInstance(ops, "sales.trips")
            val dataFile = buildDataFile(spec, dataUri, parquetBytes)
            val append = cls("org.apache.iceberg.Table").getMethod("newAppend").invoke(table)
            cls("org.apache.iceberg.AppendFiles")
                .getMethod("appendFile", cls("org.apache.iceberg.DataFile"))
                .invoke(append, dataFile)
            cls("org.apache.iceberg.PendingUpdate").getMethod("commit").invoke(append)
            written += collectSnapshotUris(table, io)
            written.distinct().forEach { uri ->
                val bytes = readInMemoryBytes(io, uri)
                val key = uri.removePrefix("s3://$bucket/")
                s3.putObject({ it.bucket(bucket).key(key) }, RequestBody.fromBytes(bytes))
            }
            return metadataUri
        } finally {
            val deleteFile = cls("org.apache.iceberg.io.FileIO").getMethod("deleteFile", String::class.java)
            written.distinct().forEach { uri ->
                runCatching { deleteFile.invoke(io, uri) }
            }
        }
    }

    private fun collectSnapshotUris(
        table: Any,
        io: Any,
    ): List<String> {
        val snapshot = cls("org.apache.iceberg.Table").getMethod("currentSnapshot").invoke(table)
        val snapshotCls = cls("org.apache.iceberg.Snapshot")
        val manifestListUri = snapshotCls.getMethod("manifestListLocation").invoke(snapshot) as String
        val manifests =
            snapshotCls
                .getMethod("allManifests", cls("org.apache.iceberg.io.FileIO"))
                .invoke(snapshot, io) as List<*>
        val pathMethod = cls("org.apache.iceberg.ManifestFile").getMethod("path")
        return listOf(manifestListUri) + manifests.map { mf -> pathMethod.invoke(mf!!) as String }
    }

    private fun tripsSchema(): Any {
        val nestedField = cls("org.apache.iceberg.types.Types\$NestedField")
        val typeCls = cls("org.apache.iceberg.types.Type")
        val optional = nestedField.getMethod("optional", Int::class.javaPrimitiveType, String::class.java, typeCls)
        val fields =
            listOf(
                optional.invoke(null, 1, "id", cls("org.apache.iceberg.types.Types\$LongType").getMethod("get").invoke(null)),
                optional.invoke(null, 2, "pickup_date", cls("org.apache.iceberg.types.Types\$DateType").getMethod("get").invoke(null)),
                optional.invoke(null, 3, "fare", cls("org.apache.iceberg.types.Types\$DoubleType").getMethod("get").invoke(null)),
                optional.invoke(null, 4, "company", cls("org.apache.iceberg.types.Types\$StringType").getMethod("get").invoke(null)),
            )
        return cls("org.apache.iceberg.Schema").getConstructor(List::class.java).newInstance(fields)
    }

    private fun buildDataFile(
        spec: Any,
        dataUri: String,
        parquetBytes: Long,
    ): Any {
        val builder =
            cls("org.apache.iceberg.DataFiles")
                .getMethod("builder", cls("org.apache.iceberg.PartitionSpec"))
                .invoke(null, spec)
        val builderCls = cls("org.apache.iceberg.DataFiles\$Builder")
        builderCls.getMethod("withPath", String::class.java).invoke(builder, dataUri)
        builderCls.getMethod("withFileSizeInBytes", Long::class.javaPrimitiveType).invoke(builder, parquetBytes)
        builderCls.getMethod("withRecordCount", Long::class.javaPrimitiveType).invoke(builder, ROWS)
        builderCls.getMethod("withFormat", String::class.java).invoke(builder, "PARQUET")
        return builderCls.getMethod("build").invoke(builder)
    }

    private fun createTableOperations(
        io: Any,
        tableLocation: String,
        getCurrent: () -> Any,
        onCommit: (Any) -> Unit,
    ): Any {
        val opsType = cls("org.apache.iceberg.TableOperations")
        val locationProvider =
            cls("org.apache.iceberg.LocationProviders")
                .getMethod("locationsFor", String::class.java, Map::class.java)
                .invoke(null, tableLocation, emptyMap<String, String>())
        return Proxy.newProxyInstance(opsType.classLoader, arrayOf(opsType)) { proxy, method, args ->
            when (method.name) {
                "current", "refresh" -> {
                    getCurrent()
                }

                "io" -> {
                    io
                }

                "locationProvider" -> {
                    locationProvider
                }

                "metadataFileLocation" -> {
                    "$tableLocation/metadata/${args[0]}"
                }

                "commit" -> {
                    onCommit(args[1])
                    null
                }

                "toString" -> {
                    "TrickleTableOperations($tableLocation)"
                }

                "hashCode" -> {
                    System.identityHashCode(proxy)
                }

                "equals" -> {
                    proxy === args?.firstOrNull()
                }

                else -> {
                    if (method.isDefault) {
                        InvocationHandler.invokeDefault(proxy, method, *(args ?: emptyArray()))
                    } else {
                        error("Unexpected TableOperations call: ${method.name}")
                    }
                }
            }
        }
    }

    private fun overwriteMetadata(
        io: Any,
        metadataUri: String,
        metadata: Any,
    ) {
        val outputFile = cls("org.apache.iceberg.io.FileIO").getMethod("newOutputFile", String::class.java).invoke(io, metadataUri)
        cls("org.apache.iceberg.TableMetadataParser")
            .getMethod("overwrite", cls("org.apache.iceberg.TableMetadata"), cls("org.apache.iceberg.io.OutputFile"))
            .invoke(null, metadata, outputFile)
    }

    private fun readMetadata(
        io: Any,
        metadataUri: String,
    ): Any =
        cls("org.apache.iceberg.TableMetadataParser")
            .getMethod("read", cls("org.apache.iceberg.io.FileIO"), String::class.java)
            .invoke(null, io, metadataUri)

    private fun readInMemoryBytes(
        io: Any,
        uri: String,
    ): ByteArray {
        val inputFile = cls("org.apache.iceberg.io.FileIO").getMethod("newInputFile", String::class.java).invoke(io, uri)
        val stream = cls("org.apache.iceberg.io.InputFile").getMethod("newStream").invoke(inputFile) as InputStream
        return stream.use { it.readAllBytes() }
    }

    private fun cls(name: String): Class<*> = Class.forName(name)
}
