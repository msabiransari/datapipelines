package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.TlsTrustManagersProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload
import software.amazon.awssdk.services.s3.model.CompletedPart
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.model.UploadPartRequest
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID

/** Durable claim record coordinating backup publication per workspace across custodians and retries (A3). */
internal data class ArchivePublicationClaim(
    val sequence: Long,
    val installationId: UUID,
    val workspaceId: UUID,
    val destination: String,
    val previousDigest: String?,
    val operationId: UUID,
    val headDigest: String,
    val headEpoch: Long,
    val headSequence: Long,
) {
    fun toMap(): Map<String, Any?> =
        mapOf(
            "kind" to "claim",
            "sequence" to sequence,
            "installation_id" to installationId.toString(),
            "workspace_id" to workspaceId.toString(),
            "destination" to destination,
            "previous_digest" to previousDigest,
            "operation_id" to operationId.toString(),
            "head_digest" to headDigest,
            "head_epoch" to headEpoch,
            "head_sequence" to headSequence,
        )
}

internal data class ArchivePublicationCompletion(
    val sequence: Long,
    val installationId: UUID,
    val workspaceId: UUID,
    val destination: String,
    val previousDigest: String?,
    val operationId: UUID,
    val manifestObjectId: String,
    val manifestVersion: String?,
    val manifestSha256: String,
) {
    fun toMap(): Map<String, Any?> =
        mapOf(
            "kind" to "complete",
            "sequence" to sequence,
            "installation_id" to installationId.toString(),
            "workspace_id" to workspaceId.toString(),
            "destination" to destination,
            "previous_digest" to previousDigest,
            "operation_id" to operationId.toString(),
            "manifest_object_id" to manifestObjectId,
            "manifest_version" to manifestVersion,
            "manifest_sha256" to manifestSha256,
        )
}

internal data class ClaimDecisionResult(
    val claim: ArchivePublicationClaim,
    val completion: ArchivePublicationCompletion?,
)

internal data class StoredArchiveObject(
    val objectId: String,
    val versionId: String?,
    val sha256: String,
    val sizeBytes: Long,
)

/** Append-only immutable archive backend (protected directory or versioned HTTPS S3 prefix). */
internal interface ArchiveStore : AutoCloseable {
    @Suppress("LongParameterList")
    fun reservePublication(
        installationId: UUID,
        workspaceId: UUID,
        destination: String,
        previousDigest: String?,
        proposedOperationId: UUID,
        headDigest: String,
        headEpoch: Long,
        headSequence: Long,
        deadline: OperationDeadline,
    ): ClaimDecisionResult

    fun completePublication(
        claim: ArchivePublicationClaim,
        manifestObjectId: String,
        manifestVersion: String?,
        manifestSha256: String,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion

    fun putImmutableObject(
        objectId: String,
        stream: InputStream,
        contentLength: Long,
        deadline: OperationDeadline,
    ): StoredArchiveObject

    fun readObjectBytes(
        objectId: String,
        expectedSha256: String?,
        deadline: OperationDeadline,
    ): ByteArray

    fun listPrefix(
        prefix: String,
        deadline: OperationDeadline,
    ): List<String>

    override fun close() = Unit
}

/** Protected local directory archive using exclusive flock, create-only records, and directory fsync. */
internal class DirectoryArchiveStore(
    private val root: Path,
) : ArchiveStore {
    init {
        require(root.isAbsolute && root.normalize() == root)
        Files.createDirectories(root)
    }

    override fun reservePublication(
        installationId: UUID,
        workspaceId: UUID,
        destination: String,
        previousDigest: String?,
        proposedOperationId: UUID,
        headDigest: String,
        headEpoch: Long,
        headSequence: Long,
        deadline: OperationDeadline,
    ): ClaimDecisionResult =
        withLock(workspaceId) { dir ->
            deadline.remaining()
            val records = loadDecisionChain(dir)
            val existing = findMatchingOrConflicting(records, destination, previousDigest)
            if (existing != null) return@withLock existing
            val nextSeq = (records.maxOfOrNull { it.sequence } ?: 0L) + 1L
            val claim =
                ArchivePublicationClaim(
                    nextSeq,
                    installationId,
                    workspaceId,
                    destination,
                    previousDigest,
                    proposedOperationId,
                    headDigest,
                    headEpoch,
                    headSequence,
                )
            writeCreateOnly(decisionPath(dir, nextSeq), WitnessCoordinates.encode(claim.toMap()))
            ClaimDecisionResult(claim, null)
        }

    override fun completePublication(
        claim: ArchivePublicationClaim,
        manifestObjectId: String,
        manifestVersion: String?,
        manifestSha256: String,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion =
        withLock(claim.workspaceId) { dir ->
            deadline.remaining()
            val records = loadDecisionChain(dir)
            val existingDone = records.filterIsInstance<ArchiveRecord.Done>().firstOrNull { it.data.operationId == claim.operationId }
            if (existingDone != null) {
                require(existingDone.data.manifestSha256 == manifestSha256 && existingDone.data.destination == claim.destination)
                return@withLock existingDone.data
            }
            val nextSeq = (records.maxOfOrNull { it.sequence } ?: 0L) + 1L
            val done =
                ArchivePublicationCompletion(
                    nextSeq,
                    claim.installationId,
                    claim.workspaceId,
                    claim.destination,
                    claim.previousDigest,
                    claim.operationId,
                    manifestObjectId,
                    manifestVersion,
                    manifestSha256,
                )
            writeCreateOnly(decisionPath(dir, nextSeq), WitnessCoordinates.encode(done.toMap()))
            done
        }

    override fun putImmutableObject(
        objectId: String,
        stream: InputStream,
        contentLength: Long,
        deadline: OperationDeadline,
    ): StoredArchiveObject {
        deadline.remaining()
        val path = resolveObjectPath(objectId)
        Files.createDirectories(path.parent)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buffer = ByteArray(IO_BUFFER)
        if (Files.exists(path, NOFOLLOW_LINKS)) {
            val existing = Files.readAllBytes(path)
            val incoming = stream.readAllBytes()
            if (!existing.contentEquals(incoming)) throw StoreRefusal(StoreFailure.CONFLICT)
            return StoredArchiveObject(objectId, null, HEX.formatHex(digest.digest(existing)), existing.size.toLong())
        }
        FileChannel.open(path, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { ch ->
            while (true) {
                deadline.remaining()
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                val bb = ByteBuffer.wrap(buffer, 0, read)
                while (bb.hasRemaining()) check(ch.write(bb) > 0)
                total += read
            }
            ch.force(true)
        }
        syncDir(path.parent)
        return StoredArchiveObject(objectId, null, HEX.formatHex(digest.digest()), total)
    }

    override fun readObjectBytes(
        objectId: String,
        expectedSha256: String?,
        deadline: OperationDeadline,
    ): ByteArray {
        deadline.remaining()
        val path = resolveObjectPath(objectId)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw StoreRefusal(StoreFailure.HOLD)
        val bytes = Files.readAllBytes(path)
        if (expectedSha256 != null && SignedManifest.sha256Hex(bytes) != expectedSha256) {
            throw StoreRefusal(StoreFailure.HOLD)
        }
        return bytes
    }

    override fun listPrefix(
        prefix: String,
        deadline: OperationDeadline,
    ): List<String> {
        deadline.remaining()
        val objectsRoot = root.resolve("objects")
        if (!Files.isDirectory(objectsRoot, NOFOLLOW_LINKS)) return emptyList()
        val clean = sanitizePrefix(prefix)
        val out = mutableListOf<String>()
        Files.walk(objectsRoot).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { file ->
                val rel = objectsRoot.relativize(file).toString().replace('\\', '/')
                if (rel.startsWith(clean)) out.add(rel)
            }
        }
        return out.sorted()
    }

    private fun resolveObjectPath(objectId: String): Path {
        val clean = sanitizeObjectId(objectId)
        val target = root.resolve("objects").resolve(clean).normalize()
        require(target.startsWith(root.resolve("objects")))
        return target
    }

    private fun <T> withLock(
        workspaceId: UUID,
        block: (Path) -> T,
    ): T {
        val dir = root.resolve("publications").resolve(workspaceId.toString())
        Files.createDirectories(dir)
        val lockFile = dir.resolve("publication.lock")
        FileChannel.open(lockFile, CREATE, WRITE, NOFOLLOW_LINKS).use { ch ->
            ch.lock().use { return block(dir) }
        }
    }

    private fun loadDecisionChain(dir: Path): List<ArchiveRecord> {
        val items = mutableListOf<ArchiveRecord>()
        var seq = 1L
        while (true) {
            val file = decisionPath(dir, seq)
            if (Files.notExists(file, NOFOLLOW_LINKS)) break
            items.add(ArchiveDecisionCodec.decode(Files.readAllBytes(file), seq))
            seq++
        }
        return items
    }

    private fun decisionPath(
        dir: Path,
        sequence: Long,
    ): Path = dir.resolve("%012d.json".format(sequence))

    private fun writeCreateOnly(
        file: Path,
        bytes: ByteArray,
    ) {
        FileChannel.open(file, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) check(ch.write(buf) > 0)
            ch.force(true)
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        syncDir(file.parent)
    }

    private fun syncDir(dir: Path) {
        FileChannel.open(dir, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }
}

/** Immutable/versioned HTTPS S3 archive store with conditional `If-None-Match: *`, multipart streaming, and fixed ceilings. */
internal class S3ArchiveStore(
    private val endpoint: URI,
    private val bucket: String,
    private val prefix: String,
    private val accessKey: String,
    private val secretKey: String,
    private val region: String = "us-east-1",
    private val trustManagersProvider: TlsTrustManagersProvider? = null,
) : ArchiveStore {
    init {
        require(endpoint.scheme == "https" && !endpoint.host.isNullOrBlank() && endpoint.userInfo == null)
        require(endpoint.rawQuery == null && endpoint.rawFragment == null)
        require(bucket.isNotBlank())
    }

    private val cleanPrefix = prefix.trim('/')

    private fun newClient(deadline: OperationDeadline): S3Client {
        val connect = deadline.clip(CONNECT_CEILING)
        val socket = deadline.clip(SOCKET_CEILING)
        val total = deadline.clip(TOTAL_CEILING)
        val http =
            UrlConnectionHttpClient
                .builder()
                .connectionTimeout(connect)
                .socketTimeout(socket)
                .apply { trustManagersProvider?.let(::tlsTrustManagersProvider) }
                .build()
        val overrides =
            ClientOverrideConfiguration
                .builder()
                .apiCallTimeout(total)
                .apiCallAttemptTimeout(socket)
                .build()
        return S3Client
            .builder()
            .endpointOverride(endpoint)
            .region(Region.of(region))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClient(http)
            .overrideConfiguration(overrides)
            .build()
    }

    override fun reservePublication(
        installationId: UUID,
        workspaceId: UUID,
        destination: String,
        previousDigest: String?,
        proposedOperationId: UUID,
        headDigest: String,
        headEpoch: Long,
        headSequence: Long,
        deadline: OperationDeadline,
    ): ClaimDecisionResult {
        var attempts = 0
        while (attempts < MAX_CAS_ATTEMPTS) {
            attempts++
            val records = loadChain(workspaceId, deadline)
            val existing = findMatchingOrConflicting(records, destination, previousDigest)
            if (existing != null) return existing
            val nextSeq = (records.maxOfOrNull { it.sequence } ?: 0L) + 1L
            val claim =
                ArchivePublicationClaim(
                    nextSeq,
                    installationId,
                    workspaceId,
                    destination,
                    previousDigest,
                    proposedOperationId,
                    headDigest,
                    headEpoch,
                    headSequence,
                )
            if (putConditionalJson(decisionKey(workspaceId, nextSeq), WitnessCoordinates.encode(claim.toMap()), deadline)) {
                return ClaimDecisionResult(claim, null)
            }
        }
        throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    override fun completePublication(
        claim: ArchivePublicationClaim,
        manifestObjectId: String,
        manifestVersion: String?,
        manifestSha256: String,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion {
        var attempts = 0
        while (attempts < MAX_CAS_ATTEMPTS) {
            attempts++
            val records = loadChain(claim.workspaceId, deadline)
            val existing = records.filterIsInstance<ArchiveRecord.Done>().firstOrNull { it.data.operationId == claim.operationId }
            if (existing != null) {
                require(existing.data.manifestSha256 == manifestSha256 && existing.data.destination == claim.destination)
                return existing.data
            }
            val nextSeq = (records.maxOfOrNull { it.sequence } ?: 0L) + 1L
            val done =
                ArchivePublicationCompletion(
                    nextSeq,
                    claim.installationId,
                    claim.workspaceId,
                    claim.destination,
                    claim.previousDigest,
                    claim.operationId,
                    manifestObjectId,
                    manifestVersion,
                    manifestSha256,
                )
            if (putConditionalJson(decisionKey(claim.workspaceId, nextSeq), WitnessCoordinates.encode(done.toMap()), deadline)) {
                return done
            }
        }
        throw StoreRefusal(StoreFailure.UNAVAILABLE)
    }

    override fun putImmutableObject(
        objectId: String,
        stream: InputStream,
        contentLength: Long,
        deadline: OperationDeadline,
    ): StoredArchiveObject {
        val key = objectKey(sanitizeObjectId(objectId))
        return if (contentLength > MULTIPART_PART_BYTES) {
            putMultipart(objectId, key, stream, deadline)
        } else {
            putSingleObject(objectId, key, stream.readAllBytes(), deadline)
        }
    }

    private fun putSingleObject(
        objectId: String,
        key: String,
        bytes: ByteArray,
        deadline: OperationDeadline,
    ): StoredArchiveObject {
        val sha = SignedManifest.sha256Hex(bytes)
        val versionId =
            newClient(deadline).use { client ->
                putObjectIfAbsent(client, key, bytes)
            }
        val readback = readObjectBytes(objectId, sha, deadline)
        if (!readback.contentEquals(bytes)) {
            throw StoreRefusal(if (versionId == null) StoreFailure.CONFLICT else StoreFailure.HOLD)
        }
        return StoredArchiveObject(objectId, versionId, sha, bytes.size.toLong())
    }

    private fun putObjectIfAbsent(
        client: S3Client,
        key: String,
        bytes: ByteArray,
    ): String? =
        try {
            client
                .putObject(
                    PutObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .ifNoneMatch("*")
                        .contentLength(bytes.size.toLong())
                        .build(),
                    RequestBody.fromBytes(bytes),
                ).versionId()
        } catch (ex: S3Exception) {
            if (ex.statusCode() == HTTP_PRECONDITION_FAILED) null else throw StoreRefusal(StoreFailure.UNAVAILABLE)
        }

    private fun putMultipart(
        objectId: String,
        key: String,
        stream: InputStream,
        deadline: OperationDeadline,
    ): StoredArchiveObject {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val parts = mutableListOf<CompletedPart>()
        var partNum = 1
        val uploadId = startMultipartUpload(key, deadline)
        val chunk = ByteArray(MULTIPART_PART_BYTES)
        while (true) {
            val len = readFully(stream, chunk)
            if (len == 0) break
            digest.update(chunk, 0, len)
            total += len
            val eTag = uploadPart(key, uploadId, partNum, chunk.copyOf(len), deadline)
            parts.add(
                CompletedPart
                    .builder()
                    .partNumber(partNum)
                    .eTag(eTag)
                    .build(),
            )
            partNum++
        }
        val sha = HEX.formatHex(digest.digest())
        val versionId = finishMultipartUpload(key, uploadId, parts, deadline)
        verifyStreamedReadback(key, sha, deadline)
        return StoredArchiveObject(objectId, versionId, sha, total)
    }

    private fun startMultipartUpload(
        key: String,
        deadline: OperationDeadline,
    ): String =
        newClient(deadline).use { client ->
            client
                .createMultipartUpload(
                    CreateMultipartUploadRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .build(),
                ).uploadId()
        }

    private fun uploadPart(
        key: String,
        uploadId: String,
        partNum: Int,
        payload: ByteArray,
        deadline: OperationDeadline,
    ): String =
        newClient(deadline).use { client ->
            client
                .uploadPart(
                    UploadPartRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .uploadId(uploadId)
                        .partNumber(partNum)
                        .contentLength(payload.size.toLong())
                        .build(),
                    RequestBody.fromBytes(payload),
                ).eTag()
        }

    private fun finishMultipartUpload(
        key: String,
        uploadId: String,
        parts: List<CompletedPart>,
        deadline: OperationDeadline,
    ): String? =
        newClient(deadline).use { client ->
            client
                .completeMultipartUpload(
                    CompleteMultipartUploadRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .uploadId(uploadId)
                        .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
                        .build(),
                ).versionId()
        }

    override fun readObjectBytes(
        objectId: String,
        expectedSha256: String?,
        deadline: OperationDeadline,
    ): ByteArray {
        val key = objectKey(sanitizeObjectId(objectId))
        val out = ByteArrayOutputStream()
        streamObject(key, deadline) { buf, len -> out.write(buf, 0, len) }
        val bytes = out.toByteArray()
        if (expectedSha256 != null && SignedManifest.sha256Hex(bytes) != expectedSha256) {
            throw StoreRefusal(StoreFailure.HOLD)
        }
        return bytes
    }

    private fun streamObject(
        key: String,
        deadline: OperationDeadline,
        sink: (ByteArray, Int) -> Unit,
    ) {
        newClient(deadline).use { client ->
            try {
                client
                    .getObject(
                        GetObjectRequest
                            .builder()
                            .bucket(bucket)
                            .key(key)
                            .build(),
                    ).use { resp ->
                        drainStream(resp, deadline, sink)
                    }
            } catch (ex: S3Exception) {
                if (ex.statusCode() == HTTP_NOT_FOUND) throw StoreRefusal(StoreFailure.HOLD)
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }
    }

    private fun drainStream(
        stream: InputStream,
        deadline: OperationDeadline,
        sink: (ByteArray, Int) -> Unit,
    ) {
        val buf = ByteArray(IO_BUFFER)
        while (true) {
            deadline.remaining()
            val n = stream.read(buf)
            if (n < 0) break
            sink(buf, n)
        }
    }

    override fun listPrefix(
        prefix: String,
        deadline: OperationDeadline,
    ): List<String> {
        val base = objectKey("")
        val full = objectKey(sanitizePrefix(prefix))
        val keys = mutableListOf<String>()
        var token: String? = null
        do {
            val resp =
                newClient(deadline).use { client ->
                    client.listObjectsV2(
                        ListObjectsV2Request
                            .builder()
                            .bucket(bucket)
                            .prefix(full)
                            .continuationToken(token)
                            .build(),
                    )
                }
            resp.contents().forEach { obj ->
                if (obj.key().startsWith(base)) keys.add(obj.key().removePrefix(base))
            }
            token = if (resp.isTruncated == true) resp.nextContinuationToken() else null
        } while (token != null)
        return keys.sorted()
    }

    private fun verifyStreamedReadback(
        key: String,
        expectedSha: String,
        deadline: OperationDeadline,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        streamObject(key, deadline) { buf, len -> digest.update(buf, 0, len) }
        if (HEX.formatHex(digest.digest()) != expectedSha) throw StoreRefusal(StoreFailure.HOLD)
    }

    private fun loadChain(
        workspaceId: UUID,
        deadline: OperationDeadline,
    ): List<ArchiveRecord> {
        val items = mutableListOf<ArchiveRecord>()
        var seq = 1L
        while (true) {
            val key = decisionKey(workspaceId, seq)
            val bytes = getOptional(key, deadline) ?: break
            items.add(ArchiveDecisionCodec.decode(bytes, seq))
            seq++
        }
        return items
    }

    private fun getOptional(
        key: String,
        deadline: OperationDeadline,
    ): ByteArray? =
        newClient(deadline).use { client ->
            try {
                client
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
        }

    private fun putConditionalJson(
        key: String,
        bytes: ByteArray,
        deadline: OperationDeadline,
    ): Boolean =
        newClient(deadline).use { client ->
            try {
                client.putObject(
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

    private fun decisionKey(
        workspaceId: UUID,
        seq: Long,
    ): String = scopedKey("publications/$workspaceId/%012d.json".format(seq))

    private fun objectKey(rel: String): String = scopedKey("objects/$rel")

    private fun scopedKey(rel: String): String = if (cleanPrefix.isEmpty()) rel else "$cleanPrefix/$rel"

    private fun readFully(
        stream: InputStream,
        target: ByteArray,
    ): Int {
        var offset = 0
        while (offset < target.size) {
            val n = stream.read(target, offset, target.size - offset)
            if (n < 0) break
            offset += n
        }
        return offset
    }

    companion object {
        val CONNECT_CEILING: Duration = Duration.ofSeconds(5)
        val SOCKET_CEILING: Duration = Duration.ofSeconds(30)
        val TOTAL_CEILING: Duration = Duration.ofSeconds(60)
        private const val MULTIPART_PART_BYTES = 5 * 1024 * 1024
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val MAX_CAS_ATTEMPTS = 8
    }
}

internal sealed interface ArchiveRecord {
    val sequence: Long

    data class Claim(
        val data: ArchivePublicationClaim,
    ) : ArchiveRecord {
        override val sequence: Long get() = data.sequence
    }

    data class Done(
        val data: ArchivePublicationCompletion,
    ) : ArchiveRecord {
        override val sequence: Long get() = data.sequence
    }
}

private fun findMatchingOrConflicting(
    records: List<ArchiveRecord>,
    destination: String,
    previousDigest: String?,
): ClaimDecisionResult? {
    val claims = records.filterIsInstance<ArchiveRecord.Claim>().map { it.data }
    val doneByOp = records.filterIsInstance<ArchiveRecord.Done>().associate { it.data.operationId to it.data }
    // A competing destination claiming the same predecessor refuses code-only page.conflict.
    if (previousDigest != null) {
        val samePrev = claims.firstOrNull { it.previousDigest == previousDigest && it.destination != destination }
        if (samePrev != null) throw StoreRefusal(StoreFailure.CONFLICT)
    }
    val sameDest = claims.firstOrNull { it.destination == destination } ?: return null
    if (sameDest.previousDigest != previousDigest) throw StoreRefusal(StoreFailure.CONFLICT)
    return ClaimDecisionResult(sameDest, doneByOp[sameDest.operationId])
}

internal object ArchiveDecisionCodec {
    fun decode(
        bytes: ByteArray,
        expectedSeq: Long,
    ): ArchiveRecord {
        val doc = WitnessCoordinates.document(bytes)
        val seq = requireNotNull(doc["sequence"] as? Long)
        require(seq == expectedSeq)
        return when (doc["kind"]) {
            "claim" -> {
                ArchiveRecord.Claim(
                    ArchivePublicationClaim(
                        sequence = seq,
                        installationId = UUID.fromString(doc.str("installation_id")),
                        workspaceId = UUID.fromString(doc.str("workspace_id")),
                        destination = doc.str("destination"),
                        previousDigest = doc["previous_digest"] as? String,
                        operationId = UUID.fromString(doc.str("operation_id")),
                        headDigest = doc.str("head_digest"),
                        headEpoch = requireNotNull(doc["head_epoch"] as? Long),
                        headSequence = requireNotNull(doc["head_sequence"] as? Long),
                    ),
                )
            }

            "complete" -> {
                ArchiveRecord.Done(
                    ArchivePublicationCompletion(
                        sequence = seq,
                        installationId = UUID.fromString(doc.str("installation_id")),
                        workspaceId = UUID.fromString(doc.str("workspace_id")),
                        destination = doc.str("destination"),
                        previousDigest = doc["previous_digest"] as? String,
                        operationId = UUID.fromString(doc.str("operation_id")),
                        manifestObjectId = doc.str("manifest_object_id"),
                        manifestVersion = doc["manifest_version"] as? String,
                        manifestSha256 = doc.str("manifest_sha256"),
                    ),
                )
            }

            else -> {
                throw IllegalArgumentException("Unknown archive decision kind")
            }
        }
    }

    private fun Map<*, *>.str(key: String): String = requireNotNull(this[key] as? String).also { require(it.isNotBlank()) }
}

private fun sanitizeObjectId(raw: String): String {
    val clean = raw.trimStart('/')
    require(clean.isNotEmpty() && !clean.contains("..") && !clean.contains("//"))
    return clean
}

private fun sanitizePrefix(raw: String): String {
    val clean = raw.trimStart('/')
    require(!clean.contains("..") && !clean.contains("//"))
    return clean
}

private val HEX = HexFormat.of()
private const val IO_BUFFER = 65_536
