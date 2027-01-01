package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import jdk.net.ExtendedSocketOptions
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.TlsTrustManagersProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.EOFException
import java.net.StandardProtocolFamily.UNIX
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Per-`system_identifier` capacity reservation and permit coordinator (`A2` & Section H `d6`).
 * Enforces exact fit (e.g. `14 = 8+2+1+2+1` connections and `3 = 1+2` WAL senders; `13/3` or `14/2` refuses).
 */
internal data class SourceReservation(
    val systemIdentifier: String,
    val generation: Long,
    val usableConnections: Int,
    val usableWalSenders: Int,
    val runtimeAllowance: Int,
    val cliAllowance: Int,
    val receiverAllowance: Int = 1,
    val streamedBaseConnections: Int = 2,
    val streamedBaseSenders: Int = 2,
    val drainProbeAllowance: Int = 1,
    val allowedAliases: List<String> = emptyList(),
) {
    val totalReservedConnections: Int
        get() = runtimeAllowance + cliAllowance + receiverAllowance + streamedBaseConnections + drainProbeAllowance

    val totalReservedSenders: Int
        get() = receiverAllowance + streamedBaseSenders

    fun fitsLimits(): Boolean =
        systemIdentifier.toULongOrNull()?.toString() == systemIdentifier &&
            systemIdentifier != "0" &&
            generation > 0L &&
            usableConnections > 0 &&
            usableWalSenders > 0 &&
            coversEveryHolder() &&
            allowedAliases.distinct().size == allowedAliases.size &&
            allowedAliases.all(SourceAlias::valid) &&
            totalReservedConnections <= usableConnections &&
            totalReservedSenders <= usableWalSenders

    /** One receiver, one streamed base with its WAL connection, and one drain probe always fit. */
    private fun coversEveryHolder(): Boolean =
        runtimeAllowance >= 0 &&
            cliAllowance >= 0 &&
            receiverAllowance >= 1 &&
            streamedBaseConnections >= 2 &&
            streamedBaseSenders >= 2 &&
            drainProbeAllowance >= 1

    fun toMap(): Map<String, Any> =
        mapOf(
            "system_identifier" to systemIdentifier,
            "generation" to generation,
            "usable_connections" to usableConnections.toLong(),
            "usable_wal_senders" to usableWalSenders.toLong(),
            "runtime_allowance" to runtimeAllowance.toLong(),
            "cli_allowance" to cliAllowance.toLong(),
            "receiver_allowance" to receiverAllowance.toLong(),
            "streamed_base_connections" to streamedBaseConnections.toLong(),
            "streamed_base_senders" to streamedBaseSenders.toLong(),
            "drain_probe_allowance" to drainProbeAllowance.toLong(),
            "allowed_aliases" to allowedAliases.sorted(),
        )

    companion object {
        fun fromMap(map: Map<*, *>): SourceReservation =
            SourceReservation(
                systemIdentifier = requireNotNull(map["system_identifier"] as? String),
                generation = requireNotNull(map["generation"] as? Long),
                usableConnections = requireNotNull(map["usable_connections"] as? Long).toInt(),
                usableWalSenders = requireNotNull(map["usable_wal_senders"] as? Long).toInt(),
                runtimeAllowance = requireNotNull(map["runtime_allowance"] as? Long).toInt(),
                cliAllowance = requireNotNull(map["cli_allowance"] as? Long).toInt(),
                receiverAllowance = requireNotNull(map["receiver_allowance"] as? Long).toInt(),
                streamedBaseConnections = requireNotNull(map["streamed_base_connections"] as? Long).toInt(),
                streamedBaseSenders = requireNotNull(map["streamed_base_senders"] as? Long).toInt(),
                drainProbeAllowance = requireNotNull(map["drain_probe_allowance"] as? Long).toInt(),
                allowedAliases = (map["allowed_aliases"] as? List<*>).orEmpty().map { requireNotNull(it as? String) },
            )
    }
}

internal enum class PermitKind {
    CLI,
    STREAMED_BASE,
    RECEIVER,
    DRAIN_PROBE,
}

internal data class PermitGrant(
    val grantId: UUID,
    val systemIdentifier: String,
    val generation: Long,
    val kind: PermitKind,
    val cliConnections: Int,
    val streamedBaseConnections: Int,
    val streamedBaseSenders: Int,
    val receiverConnections: Int,
    val receiverSenders: Int,
    val drainProbeConnections: Int,
    val operationId: UUID,
    val incarnationId: String,
    val hostOrPod: String? = null,
    val containerId: String? = null,
    val containerStartedAt: String? = null,
) {
    fun toMap(): Map<String, Any?> =
        mapOf(
            "grant_id" to grantId.toString(),
            "system_identifier" to systemIdentifier,
            "generation" to generation,
            "kind" to kind.name.lowercase(),
            "cli_connections" to cliConnections.toLong(),
            "streamed_base_connections" to streamedBaseConnections.toLong(),
            "streamed_base_senders" to streamedBaseSenders.toLong(),
            "receiver_connections" to receiverConnections.toLong(),
            "receiver_senders" to receiverSenders.toLong(),
            "drain_probe_connections" to drainProbeConnections.toLong(),
            "operation_id" to operationId.toString(),
            "incarnation_id" to incarnationId,
            "host_or_pod" to hostOrPod,
            "container_id" to containerId,
            "container_started_at" to containerStartedAt,
        )

    companion object {
        fun fromMap(map: Map<*, *>): PermitGrant =
            PermitGrant(
                grantId = UUID.fromString(requireNotNull(map["grant_id"] as? String)),
                systemIdentifier = requireNotNull(map["system_identifier"] as? String),
                generation = requireNotNull(map["generation"] as? Long),
                kind = PermitKind.valueOf(requireNotNull(map["kind"] as? String).uppercase()),
                cliConnections = requireNotNull(map["cli_connections"] as? Long).toInt(),
                streamedBaseConnections = requireNotNull(map["streamed_base_connections"] as? Long).toInt(),
                streamedBaseSenders = requireNotNull(map["streamed_base_senders"] as? Long).toInt(),
                receiverConnections = requireNotNull(map["receiver_connections"] as? Long).toInt(),
                receiverSenders = requireNotNull(map["receiver_senders"] as? Long).toInt(),
                drainProbeConnections = requireNotNull(map["drain_probe_connections"] as? Long).toInt(),
                operationId = UUID.fromString(requireNotNull(map["operation_id"] as? String)),
                incarnationId = requireNotNull(map["incarnation_id"] as? String),
                hostOrPod = map["host_or_pod"] as? String,
                containerId = map["container_id"] as? String,
                containerStartedAt = map["container_started_at"] as? String,
            )
    }
}

internal data class SourcePermitState(
    val sequence: Long,
    val reservation: SourceReservation?,
    val activeGrants: List<PermitGrant>,
) {
    fun toMap(): Map<String, Any?> =
        mapOf(
            "sequence" to sequence,
            "reservation" to reservation?.toMap(),
            "active_grants" to activeGrants.map { it.toMap() },
        )

    companion object {
        fun empty(): SourcePermitState = SourcePermitState(0L, null, emptyList())

        fun fromBytes(
            bytes: ByteArray,
            expectedSeq: Long,
        ): SourcePermitState {
            val doc = WitnessCoordinates.document(bytes)
            val seq = requireNotNull(doc["sequence"] as? Long)
            require(seq == expectedSeq)
            val res = (doc["reservation"] as? Map<*, *>)?.let(SourceReservation::fromMap)
            val grants =
                requireNotNull(doc["active_grants"] as? List<*>).map {
                    PermitGrant.fromMap(requireNotNull(it as? Map<*, *>))
                }
            return SourcePermitState(seq, res, grants)
        }
    }
}

internal interface PermitControlStore : AutoCloseable {
    /** Every physical source with a control sequence in this location. */
    fun sources(): List<String>

    fun readLatest(systemIdentifier: String): SourcePermitState

    fun <T> update(
        systemIdentifier: String,
        mutate: (SourcePermitState) -> Pair<SourcePermitState, T>,
    ): T

    override fun close() = Unit
}

/** Protected control directory storing monotonic create-only state files per `system_identifier` under flock. */
internal class DirectoryPermitControlStore(
    private val root: Path,
) : PermitControlStore {
    init {
        require(root.isAbsolute && root.normalize() == root)
        Files.createDirectories(root)
    }

    override fun sources(): List<String> {
        val all = root.resolve("sources")
        if (Files.notExists(all, NOFOLLOW_LINKS)) return emptyList()
        return Files.list(all).use { entries -> entries.map { it.fileName.toString() }.filter(::physicalSource).toList() }
    }

    override fun readLatest(systemIdentifier: String): SourcePermitState = withLock(systemIdentifier) { dir -> loadLatest(dir) }

    override fun <T> update(
        systemIdentifier: String,
        mutate: (SourcePermitState) -> Pair<SourcePermitState, T>,
    ): T =
        withLock(systemIdentifier) { dir ->
            val before = loadLatest(dir)
            val (next, result) = mutate(before)
            if (next.sequence > before.sequence) {
                require(next.sequence == before.sequence + 1L)
                writeCreateOnly(seqPath(dir, next.sequence), WitnessCoordinates.encode(next.toMap()))
            }
            result
        }

    private fun <T> withLock(
        sysId: String,
        action: (Path) -> T,
    ): T {
        require(physicalSource(sysId))
        val dir = root.resolve("sources").resolve(sysId)
        Files.createDirectories(dir)
        val lock = dir.resolve("control.lock")
        FileChannel.open(lock, CREATE, WRITE, NOFOLLOW_LINKS).use { ch ->
            ch.lock().use { return action(dir) }
        }
    }

    private fun loadLatest(dir: Path): SourcePermitState {
        var latest = SourcePermitState.empty()
        var seq = 1L
        while (true) {
            val file = seqPath(dir, seq)
            if (Files.notExists(file, NOFOLLOW_LINKS)) break
            latest = SourcePermitState.fromBytes(Files.readAllBytes(file), seq)
            seq++
        }
        return latest
    }

    private fun seqPath(
        dir: Path,
        seq: Long,
    ): Path = dir.resolve("%012d.json".format(seq))

    private fun writeCreateOnly(
        target: Path,
        bytes: ByteArray,
    ) {
        FileChannel.open(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) check(ch.write(buf) > 0)
            ch.force(true)
        }
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"))
        FileChannel.open(target.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }
}

/** Versioned HTTPS S3 permit control prefix using conditional `If-None-Match: *` per-source sequence objects. */
internal class S3PermitControlStore(
    private val endpoint: URI,
    private val bucket: String,
    private val prefix: String,
    private val accessKey: String,
    private val secretKey: String,
    private val region: String = "us-east-1",
    private val trustManagersProvider: TlsTrustManagersProvider? = null,
) : PermitControlStore {
    private val cleanPrefix = prefix.trim('/')

    init {
        // Refused here, before a client exists that could send the control credential.
        require(endpoint.scheme == "https" && !endpoint.host.isNullOrBlank() && endpoint.userInfo == null)
        require(endpoint.rawQuery == null && endpoint.rawFragment == null)
        require(bucket.isNotBlank())
    }

    private fun client(): S3Client =
        S3Client
            .builder()
            .endpointOverride(endpoint)
            .region(Region.of(region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClient(
                UrlConnectionHttpClient
                    .builder()
                    .connectionTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                    .socketTimeout(Duration.ofSeconds(SOCKET_TIMEOUT_SECONDS))
                    .apply { trustManagersProvider?.let(::tlsTrustManagersProvider) }
                    .build(),
            ).overrideConfiguration(
                ClientOverrideConfiguration
                    .builder()
                    .apiCallTimeout(Duration.ofSeconds(API_CALL_TIMEOUT_SECONDS))
                    .build(),
            ).build()

    override fun sources(): List<String> {
        val base = scoped("permit-control/")
        val request =
            ListObjectsV2Request
                .builder()
                .bucket(bucket)
                .prefix(base)
                .delimiter("/")
                .build()
        return client().use { s3 ->
            s3
                .listObjectsV2Paginator(request)
                .commonPrefixes()
                .map { it.prefix().removePrefix(base).trimEnd('/') }
                .filter(::physicalSource)
        }
    }

    override fun readLatest(systemIdentifier: String): SourcePermitState =
        client().use { s3 ->
            var seq = lastListed(s3, systemIdentifier)
            var latest = SourcePermitState.empty()
            while (true) {
                val bytes = getOptional(s3, seqKey(systemIdentifier, seq)) ?: break
                latest = SourcePermitState.fromBytes(bytes, seq)
                seq++
            }
            latest
        }

    override fun <T> update(
        systemIdentifier: String,
        mutate: (SourcePermitState) -> Pair<SourcePermitState, T>,
    ): T {
        var attempt = 0
        while (attempt < MAX_CAS_ATTEMPTS) {
            attempt++
            val before = readLatest(systemIdentifier)
            val (next, result) = mutate(before)
            if (next.sequence == before.sequence) return result
            require(next.sequence == before.sequence + 1L)
            val bytes = WitnessCoordinates.encode(next.toMap())
            if (tryPutConditional(seqKey(systemIdentifier, next.sequence), bytes)) return result
        }
        throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    private fun tryPutConditional(
        key: String,
        bytes: ByteArray,
    ): Boolean =
        client().use { s3 ->
            try {
                s3.putObject(
                    PutObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .ifNoneMatch("*")
                        .contentLength(bytes.size.toLong())
                        .build(),
                    RequestBody.fromBytes(bytes),
                )
                true
            } catch (ex: S3Exception) {
                if (ex.statusCode() == HTTP_PRECONDITION_FAILED) false else throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }

    private fun getOptional(
        s3: S3Client,
        key: String,
    ): ByteArray? =
        try {
            s3
                .getObject(
                    GetObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .build(),
                ).use { it.readAllBytes() }
        } catch (ex: S3Exception) {
            if (ex.statusCode() == HTTP_NOT_FOUND) null else throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }

    private fun seqKey(
        sysId: String,
        seq: Long,
    ): String = scoped("permit-control/$sysId/%012d.json".format(seq))

    /** The control sequence only grows, so a read starts at its listed end instead of replaying every earlier decision. */
    private fun lastListed(
        s3: S3Client,
        systemIdentifier: String,
    ): Long {
        require(physicalSource(systemIdentifier))
        val base = scoped("permit-control/$systemIdentifier/")
        val request =
            ListObjectsV2Request
                .builder()
                .bucket(bucket)
                .prefix(base)
                .build()
        return s3
            .listObjectsV2Paginator(request)
            .contents()
            .mapNotNull {
                it
                    .key()
                    .removePrefix(base)
                    .removeSuffix(".json")
                    .toLongOrNull()
            }.maxOrNull() ?: 1L
    }

    private fun scoped(rel: String): String = if (cleanPrefix.isEmpty()) rel else "$cleanPrefix/$rel"

    private companion object {
        const val CONNECT_TIMEOUT_SECONDS = 5L
        const val SOCKET_TIMEOUT_SECONDS = 15L
        const val API_CALL_TIMEOUT_SECONDS = 30L
        const val MAX_CAS_ATTEMPTS = 8
        const val HTTP_NOT_FOUND = 404
        const val HTTP_PRECONDITION_FAILED = 412
    }
}

private fun physicalSource(name: String): Boolean = name.toULongOrNull()?.toString() == name && name != "0"

/** Coordinates exact-fit reservation checks, CLI/streamed-base/drain-probe grants, and receiver in-place restart fencing. */
internal class PermitCoordinator(
    private val store: PermitControlStore,
) {
    fun provision(reservation: SourceReservation): SourceReservation {
        requirePermit(reservation.fitsLimits(), StoreFailure.UNAVAILABLE)
        return store.update(reservation.systemIdentifier) { before ->
            val prior = before.reservation
            requirePermit(prior == null || reservation.generation > prior.generation, StoreFailure.CONFLICT)
            requirePermit(grantsFit(reservation, before.activeGrants), StoreFailure.UNAVAILABLE)
            val next = before.copy(sequence = before.sequence + 1L, reservation = reservation)
            next to reservation
        }
    }

    fun read(systemIdentifier: String): SourcePermitState = store.readLatest(systemIdentifier)

    /** A name that no reservation lists, or that two of them list, identifies nothing. */
    fun sourceOf(alias: String): String =
        store
            .sources()
            .filter {
                alias in
                    store
                        .readLatest(it)
                        .reservation
                        ?.allowedAliases
                        .orEmpty()
            }.singleOrNull()
            ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    fun acquireCli(
        systemIdentifier: String,
        operationId: UUID,
        incarnationId: String,
        connections: Int = 1,
    ): PermitGrant =
        store.update(systemIdentifier) { before ->
            val res = before.reservation ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
            val existing =
                before.activeGrants.firstOrNull {
                    it.kind == PermitKind.CLI && it.operationId == operationId && it.incarnationId == incarnationId
                }
            if (existing != null) return@update before to existing
            val grant =
                PermitGrant(
                    grantId = UUID.randomUUID(),
                    systemIdentifier = systemIdentifier,
                    generation = res.generation,
                    kind = PermitKind.CLI,
                    cliConnections = connections,
                    streamedBaseConnections = 0,
                    streamedBaseSenders = 0,
                    receiverConnections = 0,
                    receiverSenders = 0,
                    drainProbeConnections = 0,
                    operationId = operationId,
                    incarnationId = incarnationId,
                )
            val nextGrants = before.activeGrants + grant
            if (!grantsFit(res, nextGrants)) throw StoreRefusal(StoreFailure.UNAVAILABLE)
            before.copy(sequence = before.sequence + 1L, activeGrants = nextGrants) to grant
        }

    fun acquireStreamedBase(
        systemIdentifier: String,
        operationId: UUID,
        incarnationId: String,
        cliConnections: Int = 1,
    ): PermitGrant =
        store.update(systemIdentifier) { before ->
            val res = before.reservation ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
            val existing =
                before.activeGrants.firstOrNull {
                    it.kind == PermitKind.STREAMED_BASE && it.operationId == operationId && it.incarnationId == incarnationId
                }
            if (existing != null) return@update before to existing
            val grant =
                PermitGrant(
                    grantId = UUID.randomUUID(),
                    systemIdentifier = systemIdentifier,
                    generation = res.generation,
                    kind = PermitKind.STREAMED_BASE,
                    cliConnections = cliConnections,
                    streamedBaseConnections = 2,
                    streamedBaseSenders = 2,
                    receiverConnections = 0,
                    receiverSenders = 0,
                    drainProbeConnections = 0,
                    operationId = operationId,
                    incarnationId = incarnationId,
                )
            val nextGrants = before.activeGrants + grant
            if (!grantsFit(res, nextGrants)) throw StoreRefusal(StoreFailure.UNAVAILABLE)
            before.copy(sequence = before.sequence + 1L, activeGrants = nextGrants) to grant
        }

    fun acquireDrainProbe(
        systemIdentifier: String,
        operationId: UUID,
        incarnationId: String,
    ): PermitGrant =
        store.update(systemIdentifier) { before ->
            val res = before.reservation ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
            val grant =
                PermitGrant(
                    grantId = UUID.randomUUID(),
                    systemIdentifier = systemIdentifier,
                    generation = res.generation,
                    kind = PermitKind.DRAIN_PROBE,
                    cliConnections = 0,
                    streamedBaseConnections = 0,
                    streamedBaseSenders = 0,
                    receiverConnections = 0,
                    receiverSenders = 0,
                    drainProbeConnections = 1,
                    operationId = operationId,
                    incarnationId = incarnationId,
                )
            val nextGrants = before.activeGrants + grant
            if (!grantsFit(res, nextGrants)) throw StoreRefusal(StoreFailure.UNAVAILABLE)
            before.copy(sequence = before.sequence + 1L, activeGrants = nextGrants) to grant
        }

    /**
     * Issue a receiver grant (`1` conn + `1` sender) bound to `startUuid`.
     * On an in-place restart, requires `predecessorTerminated(prior)` AND a live `1`-conn WAL-sender drain probe
     * (`verifySenderDrained(prior)`) to prove 0 old tagged sender sessions before replacing the charge (peak = 1).
     */
    fun acquireReceiver(
        systemIdentifier: String,
        startUuid: UUID,
        hostOrPod: String,
        containerId: String,
        containerStartedAt: String? = null,
        predecessorTerminated: (PermitGrant) -> Boolean,
        verifySenderDrained: (PermitGrant) -> Boolean,
        verifyObserverDrained: (PermitGrant) -> Boolean = verifySenderDrained,
    ): PermitGrant {
        val snapshot = store.readLatest(systemIdentifier)
        val existingForStart =
            snapshot.activeGrants.firstOrNull {
                it.kind == PermitKind.RECEIVER && it.operationId == startUuid
            }
        if (existingForStart != null) return existingForStart

        val priorReceiver = snapshot.activeGrants.firstOrNull { it.kind == PermitKind.RECEIVER }
        val verified =
            if (priorReceiver == null) {
                emptySet()
            } else {
                val observers = snapshot.activeGrants.filter { it.observes(priorReceiver) }
                requirePermit(predecessorTerminated(priorReceiver), StoreFailure.UNAVAILABLE)
                val probe = reserveProbe(systemIdentifier, startUuid)
                try {
                    requirePermit(verifySenderDrained(priorReceiver) && observers.all(verifyObserverDrained), StoreFailure.UNAVAILABLE)
                } finally {
                    release(systemIdentifier, probe.grantId)
                }
                (observers + priorReceiver).toSet()
            }

        return store.update(systemIdentifier) { before ->
            val res = before.reservation ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
            val sameStart = before.activeGrants.firstOrNull { it.kind == PermitKind.RECEIVER && it.operationId == startUuid }
            if (sameStart != null) return@update before to sameStart
            val remaining = before.activeGrants.filterNot { it in verified }
            requirePermit(remaining.none { it.kind == PermitKind.RECEIVER || it.observes(priorReceiver) }, StoreFailure.UNAVAILABLE)
            val grant =
                PermitGrant(
                    grantId = UUID.randomUUID(),
                    systemIdentifier = systemIdentifier,
                    generation = res.generation,
                    kind = PermitKind.RECEIVER,
                    cliConnections = 0,
                    streamedBaseConnections = 0,
                    streamedBaseSenders = 0,
                    receiverConnections = 1,
                    receiverSenders = 1,
                    drainProbeConnections = 0,
                    operationId = startUuid,
                    incarnationId = startUuid.toString(),
                    hostOrPod = hostOrPod,
                    containerId = containerId,
                    containerStartedAt = containerStartedAt,
                )
            val nextGrants = remaining + grant
            requirePermit(grantsFit(res, nextGrants), StoreFailure.UNAVAILABLE)
            before.copy(sequence = before.sequence + 1L, activeGrants = nextGrants) to grant
        }
    }

    fun reserveProbe(
        source: String,
        operation: UUID,
    ): PermitGrant {
        val until = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (true) {
            try {
                return acquireDrainProbe(source, UUID.randomUUID(), "cli-drain-$operation")
            } catch (failure: StoreRefusal) {
                val occupied = read(source).activeGrants.any { it.kind == PermitKind.DRAIN_PROBE }
                if (!occupied || System.nanoTime() >= until) throw failure
                Thread.sleep(PROBE_POLL_MS)
            }
        }
    }

    private fun PermitGrant.observes(prior: PermitGrant?): Boolean =
        prior != null && kind == PermitKind.CLI && incarnationId.startsWith("${CommandBroker.OBSERVER}${prior.operationId}-")

    private fun requirePermit(
        condition: Boolean,
        failure: StoreFailure,
    ) {
        if (!condition) throw StoreRefusal(failure)
    }

    fun release(
        systemIdentifier: String,
        grantId: UUID,
    ): Boolean =
        store.update(systemIdentifier) { before ->
            val filtered = before.activeGrants.filterNot { it.grantId == grantId }
            if (filtered.size == before.activeGrants.size) {
                before to false
            } else {
                before.copy(sequence = before.sequence + 1L, activeGrants = filtered) to true
            }
        }

    /** Returns whatever this exact process committed for one operation, including a grant whose reply was lost. */
    fun releaseOperation(
        systemIdentifier: String,
        operationId: UUID,
        incarnationId: String,
    ): Boolean =
        store.update(systemIdentifier) { before ->
            val kept = before.activeGrants.filterNot { it.operationId == operationId && it.incarnationId == incarnationId }
            if (kept.size == before.activeGrants.size) {
                before to false
            } else {
                before.copy(sequence = before.sequence + 1L, activeGrants = kept) to true
            }
        }

    private companion object {
        const val PROBE_POLL_MS = 50L
    }

    private fun grantsFit(
        res: SourceReservation,
        grants: List<PermitGrant>,
    ): Boolean {
        val cli = grants.sumOf { it.cliConnections }
        val baseC = grants.sumOf { it.streamedBaseConnections }
        val baseS = grants.sumOf { it.streamedBaseSenders }
        val recvC = grants.sumOf { it.receiverConnections }
        val recvS = grants.sumOf { it.receiverSenders }
        val drainC = grants.sumOf { it.drainProbeConnections }
        return cli <= res.cliAllowance &&
            baseC <= res.streamedBaseConnections &&
            baseS <= res.streamedBaseSenders &&
            recvC <= res.receiverAllowance &&
            recvS <= res.receiverAllowance &&
            drainC <= res.drainProbeAllowance &&
            (res.runtimeAllowance + cli + baseC + recvC + drainC) <= res.usableConnections &&
            (baseS + recvS) <= res.usableWalSenders
    }
}

/** Authenticated Unix domain socket broker (`SO_PEERCRED`) for `pages-wal-custodian` receiver start grants. */
internal class PermitSocketServer(
    private val socketPath: Path,
    allowedUser: String,
    socketGroup: String? = null,
    private val handleGrant: (Map<String, Any?>) -> Map<String, Any?>,
) : AutoCloseable {
    private val server: ServerSocketChannel

    /** Resolved once, by name or by number, because a container user has no account on the Compose host. */
    private val peer = socketPath.fileSystem.userPrincipalLookupService.lookupPrincipalByName(allowedUser)

    init {
        Files.createDirectories(socketPath.parent)
        Files.deleteIfExists(socketPath)
        val ch = ServerSocketChannel.open(UNIX)
        ch.bind(UnixDomainSocketAddress.of(socketPath))
        socketGroup?.let { name ->
            val group = socketPath.fileSystem.userPrincipalLookupService.lookupPrincipalByGroupName(name)
            Files.getFileAttributeView(socketPath, PosixFileAttributeView::class.java, NOFOLLOW_LINKS).setGroup(group)
        }
        Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-rw----"))
        server = ch
    }

    fun serveOne(): Boolean =
        server.accept().use { client ->
            runCatching {
                val principal = client.getOption(ExtendedSocketOptions.SO_PEERCRED)
                require(principal.user() == peer)
                val len = readExact(client, Int.SIZE_BYTES).int
                require(len in 1..MAX_MSG)
                val body = readExact(client, len).array()
                val req = WitnessCoordinates.document(body)
                val reply =
                    try {
                        handleGrant(req)
                    } catch (_: Exception) {
                        mapOf("status" to "refused")
                    }
                val bytes = WitnessCoordinates.encode(reply)
                writeAll(client, ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).flip())
                writeAll(client, ByteBuffer.wrap(bytes))
            }.isSuccess
        }

    override fun close() {
        server.close()
        Files.deleteIfExists(socketPath)
    }

    companion object {
        private const val MAX_MSG = 65_536
        private const val MIN_TIMEOUT_MS = 100L

        fun requestGrant(
            socketPath: Path,
            request: Map<String, Any?>,
            timeout: Duration,
        ): Map<String, Any?> {
            val payload = WitnessCoordinates.encode(request)
            SocketChannel.open(UNIX).use { channel ->
                val timer = Executors.newSingleThreadScheduledExecutor()
                try {
                    timer.schedule(
                        { runCatching { channel.close() } },
                        timeout.toMillis().coerceAtLeast(MIN_TIMEOUT_MS),
                        TimeUnit.MILLISECONDS,
                    )
                    channel.connect(UnixDomainSocketAddress.of(socketPath))
                    writeAll(channel, ByteBuffer.allocate(Int.SIZE_BYTES).putInt(payload.size).flip())
                    writeAll(channel, ByteBuffer.wrap(payload))
                    channel.shutdownOutput()
                    val len = readExact(channel, Int.SIZE_BYTES).int
                    require(len in 1..MAX_MSG)
                    val body = readExact(channel, len).array()
                    return WitnessCoordinates.document(body)
                } finally {
                    timer.shutdownNow()
                }
            }
        }

        private fun readExact(
            ch: SocketChannel,
            len: Int,
        ): ByteBuffer {
            val buf = ByteBuffer.allocate(len)
            while (buf.hasRemaining()) {
                if (ch.read(buf) < 0) throw EOFException("Unexpected EOF on permit socket")
            }
            return buf.flip()
        }

        private fun writeAll(
            ch: SocketChannel,
            buf: ByteBuffer,
        ) {
            while (buf.hasRemaining()) check(ch.write(buf) > 0)
        }
    }
}
