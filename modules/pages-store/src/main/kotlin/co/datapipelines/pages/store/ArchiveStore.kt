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
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.model.UploadPartRequest
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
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
        witnessedOperationId: UUID,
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

    /** A completed request for this destination. A competing request is refused here as well, before anything is claimed. */
    fun published(
        workspaceId: UUID,
        destination: String,
        previousDigest: String?,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion?

    /** The completed publication that made exactly these manifest bytes discoverable. */
    fun findCompletion(
        workspaceId: UUID,
        manifestSha256: String,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion?

    /** Create-only. Returns after the stored bytes were read back under the exact identity that the caller receives. */
    fun putImmutableObject(
        objectId: String,
        stream: InputStream,
        contentLength: Long,
        deadline: OperationDeadline,
    ): StoredArchiveObject

    /** Streams one exact version, or the only one when [versionId] is null, and reports what was actually read. */
    fun readObject(
        objectId: String,
        versionId: String?,
        deadline: OperationDeadline,
        sink: OutputStream,
    ): StoredArchiveObject

    fun readObjectBytes(
        objectId: String,
        expectedSha256: String?,
        deadline: OperationDeadline,
        versionId: String? = null,
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        val read = readObject(objectId, versionId, deadline, bytes)
        if (expectedSha256 != null && read.sha256 != expectedSha256) throw StoreRefusal(StoreFailure.HOLD)
        return bytes.toByteArray()
    }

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
        witnessedOperationId: UUID,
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
                    witnessedOperationId,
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
            val existingDone = records.filterIsInstance<ArchiveRecord.Done>().firstOrNull { it.data.destination == claim.destination }
            if (existingDone != null) {
                require(existingDone.data.manifestSha256 == manifestSha256 && existingDone.data.operationId == claim.operationId)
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
        val staged = path.resolveSibling(".${path.fileName}.${UUID.randomUUID()}$STAGED")
        try {
            val incoming = stage(staged, stream, deadline)
            publish(staged, path)
            syncDir(path.parent)
            val stored = readObject(objectId, null, deadline, OutputStream.nullOutputStream())
            if (stored.sha256 != incoming) throw StoreRefusal(StoreFailure.CONFLICT)
            return stored
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    private fun stage(
        staged: Path,
        stream: InputStream,
        deadline: OperationDeadline,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileChannel.open(staged, setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS), PRIVATE).use { ch ->
            pump(stream, deadline) { buffer, read ->
                digest.update(buffer, 0, read)
                val bytes = ByteBuffer.wrap(buffer, 0, read)
                while (bytes.hasRemaining()) check(ch.write(bytes) > 0)
            }
            ch.force(true)
        }
        return HEX.formatHex(digest.digest())
    }

    /** A hard link appears complete or not at all, and never replaces what an earlier request published. */
    private fun publish(
        staged: Path,
        path: Path,
    ) {
        try {
            Files.createLink(path, staged)
        } catch (_: FileAlreadyExistsException) {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw StoreRefusal(StoreFailure.CONFLICT)
        }
    }

    override fun readObject(
        objectId: String,
        versionId: String?,
        deadline: OperationDeadline,
        sink: OutputStream,
    ): StoredArchiveObject {
        deadline.remaining()
        val path = resolveObjectPath(objectId)
        if (versionId != null || !Files.isRegularFile(path, NOFOLLOW_LINKS)) throw StoreRefusal(StoreFailure.HOLD)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        Files.newInputStream(path, NOFOLLOW_LINKS).use { source ->
            pump(source, deadline) { buffer, read ->
                digest.update(buffer, 0, read)
                sink.write(buffer, 0, read)
                total += read
            }
        }
        return StoredArchiveObject(objectId, null, HEX.formatHex(digest.digest()), total)
    }

    override fun published(
        workspaceId: UUID,
        destination: String,
        previousDigest: String?,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion? =
        withLock(workspaceId) { dir ->
            deadline.remaining()
            findMatchingOrConflicting(loadDecisionChain(dir), destination, previousDigest)?.completion
        }

    override fun findCompletion(
        workspaceId: UUID,
        manifestSha256: String,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion? =
        withLock(workspaceId) { dir ->
            deadline.remaining()
            completionOf(loadDecisionChain(dir), manifestSha256)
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
                if (rel.startsWith(clean) && !rel.endsWith(STAGED)) out.add(rel)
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

    private companion object {
        const val STAGED = ".staged"
        val PRIVATE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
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
        witnessedOperationId: UUID,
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
                    witnessedOperationId,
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
            val existing = records.filterIsInstance<ArchiveRecord.Done>().firstOrNull { it.data.destination == claim.destination }
            if (existing != null) {
                require(existing.data.manifestSha256 == manifestSha256 && existing.data.operationId == claim.operationId)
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
        val (incoming, written) =
            if (contentLength > MULTIPART_PART_BYTES) {
                putMultipart(key, stream, partBytes(contentLength), deadline)
            } else {
                val bytes = stream.readAllBytes()
                SignedManifest.sha256Hex(bytes) to newClient(deadline).use { putObjectIfAbsent(it, key, bytes) }
            }
        // A null version means that an earlier request already published this key. Its bytes must be the same ones.
        val stored = readObject(objectId, written, deadline, OutputStream.nullOutputStream())
        if (stored.sha256 != incoming) throw StoreRefusal(if (written == null) StoreFailure.CONFLICT else StoreFailure.HOLD)
        return stored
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
        key: String,
        stream: InputStream,
        partBytes: Int,
        deadline: OperationDeadline,
    ): Pair<String, String?> {
        val digest = MessageDigest.getInstance("SHA-256")
        val parts = mutableListOf<CompletedPart>()
        val uploadId = startMultipartUpload(key, deadline)
        var finished = false
        try {
            val chunk = ByteArray(partBytes)
            while (true) {
                val len = readFully(stream, chunk)
                if (len == 0) break
                digest.update(chunk, 0, len)
                val number = parts.size + 1
                val eTag = uploadPart(key, uploadId, number, chunk.copyOf(len), deadline)
                parts.add(
                    CompletedPart
                        .builder()
                        .partNumber(number)
                        .eTag(eTag)
                        .build(),
                )
            }
            val version = finishMultipartUpload(key, uploadId, parts, deadline)
            finished = version != null
            return HEX.formatHex(digest.digest()) to version
        } finally {
            if (!finished) runCatching { abandonMultipartUpload(key, uploadId, deadline) }
        }
    }

    private fun abandonMultipartUpload(
        key: String,
        uploadId: String,
        deadline: OperationDeadline,
    ) {
        newClient(deadline).use { client ->
            client.abortMultipartUpload { it.bucket(bucket).key(key).uploadId(uploadId) }
        }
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
            try {
                client
                    .completeMultipartUpload(
                        CompleteMultipartUploadRequest
                            .builder()
                            .bucket(bucket)
                            .key(key)
                            .uploadId(uploadId)
                            .ifNoneMatch("*")
                            .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
                            .build(),
                    ).versionId()
            } catch (ex: S3Exception) {
                if (ex.statusCode() == HTTP_PRECONDITION_FAILED) null else throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }

    override fun readObject(
        objectId: String,
        versionId: String?,
        deadline: OperationDeadline,
        sink: OutputStream,
    ): StoredArchiveObject {
        val key = objectKey(sanitizeObjectId(objectId))
        val (version, size) = locate(key, versionId, deadline)
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (offset < size) {
            val end = minOf(offset + RANGE_BYTES, size) - 1
            val part = readRange(key, version, offset, end, deadline)
            if (part.size.toLong() != end - offset + 1) throw StoreRefusal(StoreFailure.UNAVAILABLE)
            digest.update(part)
            sink.write(part)
            offset = end + 1
        }
        return StoredArchiveObject(objectId, version, HEX.formatHex(digest.digest()), size)
    }

    /** An archive without versioning cannot pin what it stored, so nothing in it can support a recovery. */
    private fun locate(
        key: String,
        versionId: String?,
        deadline: OperationDeadline,
    ): Pair<String, Long> {
        val found =
            newClient(deadline).use { client ->
                reading {
                    client.headObject(
                        HeadObjectRequest
                            .builder()
                            .bucket(bucket)
                            .key(key)
                            .versionId(versionId)
                            .build(),
                    )
                }
            }
        val version = found.versionId()
        if (version.isNullOrBlank() || version == UNVERSIONED) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        if (versionId != null && version != versionId) throw StoreRefusal(StoreFailure.HOLD)
        return version to found.contentLength()
    }

    private fun readRange(
        key: String,
        version: String,
        start: Long,
        end: Long,
        deadline: OperationDeadline,
    ): ByteArray =
        newClient(deadline).use { client ->
            reading {
                client
                    .getObject(
                        GetObjectRequest
                            .builder()
                            .bucket(bucket)
                            .key(key)
                            .versionId(version)
                            .range("bytes=$start-$end")
                            .build(),
                    ).use { it.readNBytes(RANGE_BYTES + 1) }
            }
        }

    private fun <T> reading(request: () -> T): T =
        try {
            request()
        } catch (ex: S3Exception) {
            // A malformed or unknown version is a missing object too.
            val missing = ex.statusCode() == HTTP_NOT_FOUND || ex.statusCode() == HTTP_BAD_REQUEST
            throw StoreRefusal(if (missing) StoreFailure.HOLD else StoreFailure.UNAVAILABLE)
        }

    override fun published(
        workspaceId: UUID,
        destination: String,
        previousDigest: String?,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion? = findMatchingOrConflicting(loadChain(workspaceId, deadline), destination, previousDigest)?.completion

    override fun findCompletion(
        workspaceId: UUID,
        manifestSha256: String,
        deadline: OperationDeadline,
    ): ArchivePublicationCompletion? = completionOf(loadChain(workspaceId, deadline), manifestSha256)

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
        private const val MAX_PARTS = 10_000L
        private const val RANGE_BYTES = 8 * 1024 * 1024
        private const val UNVERSIONED = "null"
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_PRECONDITION_FAILED = 412
        private const val MAX_CAS_ATTEMPTS = 8

        /** An upload has at most 10,000 parts, so a base beyond 48 GiB needs larger ones. */
        fun partBytes(contentLength: Long): Int =
            Math.toIntExact(maxOf(MULTIPART_PART_BYTES.toLong(), Math.ceilDiv(contentLength, MAX_PARTS)))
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

private fun completionOf(
    records: List<ArchiveRecord>,
    manifestSha256: String,
): ArchivePublicationCompletion? =
    records.filterIsInstance<ArchiveRecord.Done>().map { it.data }.singleOrNull { it.manifestSha256 == manifestSha256 }

private fun findMatchingOrConflicting(
    records: List<ArchiveRecord>,
    destination: String,
    previousDigest: String?,
): ClaimDecisionResult? {
    val claims = records.filterIsInstance<ArchiveRecord.Claim>().map { it.data }
    val done = records.filterIsInstance<ArchiveRecord.Done>().map { it.data }
    // A competing destination claiming the same predecessor refuses code-only page.conflict.
    if (previousDigest != null) {
        val samePrev = claims.firstOrNull { it.previousDigest == previousDigest && it.destination != destination }
        if (samePrev != null) throw StoreRefusal(StoreFailure.CONFLICT)
    }
    val sameDest = claims.firstOrNull { it.destination == destination } ?: return null
    if (sameDest.previousDigest != previousDigest) throw StoreRefusal(StoreFailure.CONFLICT)
    return ClaimDecisionResult(sameDest, done.firstOrNull { it.destination == destination })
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

private fun pump(
    source: InputStream,
    deadline: OperationDeadline,
    sink: (ByteArray, Int) -> Unit,
) {
    val buffer = ByteArray(IO_BUFFER)
    while (true) {
        deadline.remaining()
        val read = source.read(buffer)
        if (read < 0) break
        sink(buffer, read)
    }
}
