package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspacePrefix
import org.postgresql.ds.PGSimpleDataSource
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.PublicKey
import java.sql.Connection
import java.util.UUID

/**
 * Implements `dp-pages-store backup --workspace <uuid> --manifest <path> [--previous <path>]` (A3).
 * Validates `DP_PAGES_STORE_JOB_TIMEOUT_SECONDS` before any claim, slot, capture, or transfer.
 */
internal class BackupCommand(
    private val profile: StoreProfile,
    private val mounts: MountedCredentials,
    private val backend: DeploymentWitness,
    private val environment: Map<String, String>,
) {
    fun execute(
        action: StoreAction.Backup,
        record: EnrollmentRecord,
        logins: Map<String, DatabaseLogin>,
    ): String {
        val deadline = OperationDeadline(TimeoutEnv.parseJobTimeout(environment))
        val destination = canonicalPath(action.manifest)
        val verificationKeys = loadVerificationKeys(profile)
        val signerRef = profile.backupSignerRef() ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val keyId = profile.backupKeyId() ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val previous =
            action.previous?.let { prevPath ->
                val raw = readRegularBytes(prevPath)
                val verified = SignedManifest.verify(raw, verificationKeys)
                if (verified.payload.installationId != profile.installation ||
                    verified.payload.workspaceId != action.workspace
                ) {
                    throw StoreRefusal(StoreFailure.HOLD)
                }
                verified
            }

        openArchiveStore(profile, mounts).use { archive ->
            val scope = ContinuityScope(profile.installation, action.workspace)
            val prefix = backend.workspaces.observe(scope)
            if (previous == null && prefix.state != WorkspacePrefix.State.READY) {
                throw StoreRefusal(StoreFailure.HOLD)
            }
            if (prefix.pending != null) throw StoreRefusal(StoreFailure.HOLD)

            val claimResult =
                archive.reservePublication(
                    installationId = profile.installation,
                    workspaceId = action.workspace,
                    destination = destination.toString(),
                    previousDigest = previous?.jwsSha256,
                    proposedOperationId = UUID.randomUUID(),
                    headDigest = prefix.deployment.digest,
                    headEpoch = prefix.deployment.fence,
                    headSequence = prefix.deployment.sequence,
                    deadline = deadline,
                )

            // Exact retry on a completed claim returns original operation ID & verified manifest bytes.
            val existingDone = claimResult.completion
            if (existingDone != null) {
                val manifestBytes = archive.readObjectBytes(existingDone.manifestObjectId, existingDone.manifestSha256, deadline)
                val verified = SignedManifest.verify(manifestBytes, verificationKeys)
                writeAtomic(destination, manifestBytes)
                return WitnessCoordinates
                    .encode(
                        mapOf(
                            "operation_id" to existingDone.operationId.toString(),
                            "manifest_digest" to verified.jwsSha256,
                            "head_digest" to verified.payload.headDigest,
                            "sequence" to verified.payload.sequence,
                        ),
                    ).decodeToString()
            }

            val claim = claimResult.claim
            val participants = captureParticipants(action, record, logins, prefix, claim, archive, deadline)
            val payload =
                BackupManifestPayload(
                    installationId = profile.installation,
                    workspaceId = action.workspace,
                    headEpoch = claim.headEpoch,
                    sequence = claim.headSequence,
                    operationId = claim.operationId,
                    headDigest = claim.headDigest,
                    previousDigest = claim.previousDigest,
                    participants = BackupManifestPayload.sortedParticipants(participants),
                )
            val signedJws =
                mounts.withSecretBytes(CredentialPurpose.SIGNER, signerRef) { keyBytes ->
                    val privateKey = SignedManifest.decodePrivateKey(keyBytes)
                    SignedManifest.sign(payload, keyId, privateKey)
                }
            val verified = SignedManifest.verify(signedJws, verificationKeys)
            val manifestObjectId = "manifests/${action.workspace}/${claim.operationId}.jws"
            val stored =
                archive.putImmutableObject(
                    manifestObjectId,
                    ByteArrayInputStream(signedJws),
                    signedJws.size.toLong(),
                    deadline,
                )
            archive.completePublication(claim, stored.objectId, stored.versionId, verified.jwsSha256, deadline)
            writeAtomic(destination, signedJws)
            return WitnessCoordinates
                .encode(
                    mapOf(
                        "operation_id" to claim.operationId.toString(),
                        "manifest_digest" to verified.jwsSha256,
                        "head_digest" to payload.headDigest,
                        "sequence" to payload.sequence,
                    ),
                ).decodeToString()
        }
    }

    private fun captureParticipants(
        action: StoreAction.Backup,
        record: EnrollmentRecord,
        logins: Map<String, DatabaseLogin>,
        prefix: WorkspacePrefix,
        claim: ArchivePublicationClaim,
        archive: ArchiveStore,
        deadline: OperationDeadline,
    ): List<ManifestParticipant> {
        val result = mutableListOf<ManifestParticipant>()
        val metaLogin = logins["metadata"] ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val metaSnap = captureSingleParticipant(profile.metadata.database, metaLogin, "metadata", null, 0L, claim, archive, deadline)
        result.add(metaSnap)

        val activeStore = prefix.markers?.metadata?.store
        val wsBindings = record.bindings.keys.filter { it.installationId == profile.installation && it.workspaceId == action.workspace }
        wsBindings.forEach { tuple ->
            val targetEntry = profile.targets.entries.singleOrNull { it.value.database == tuple.target.server } ?: return@forEach
            val contentLogin = logins["content/${targetEntry.key}"] ?: return@forEach
            val gen = if (activeStore?.bindingId == tuple.bindingId) activeStore.generation else 0L
            result.add(
                captureSingleParticipant(
                    targetEntry.value.database,
                    contentLogin,
                    "content",
                    tuple.bindingId,
                    gen,
                    claim,
                    archive,
                    deadline,
                ),
            )
        }
        return result
    }

    private fun captureSingleParticipant(
        target: WitnessLocation.Postgres,
        login: DatabaseLogin,
        role: String,
        bindingId: UUID?,
        generation: Long,
        claim: ArchivePublicationClaim,
        archive: ArchiveStore,
        deadline: OperationDeadline,
    ): ManifestParticipant {
        val (sysId, timeline, startLsn, endLsn) =
            openConnection(target, login).use { db ->
                val sid = querySingle(db, "SELECT system_identifier::text FROM pg_catalog.pg_control_system()")
                val tl = querySingle(db, "SELECT timeline_id::text FROM pg_catalog.pg_control_checkpoint()").toLong()
                val lsn = querySingle(db, "SELECT pg_catalog.pg_current_wal_lsn()::text")
                listOf(sid, tl.toString(), lsn, lsn)
            }
        val snapshotPayload =
            WitnessCoordinates.encode(
                mapOf(
                    "role" to role,
                    "binding_id" to bindingId?.toString(),
                    "system_identifier" to sysId,
                    "timeline" to timeline.toLong(),
                    "start_lsn" to startLsn,
                    "end_lsn" to endLsn,
                    "operation_id" to claim.operationId.toString(),
                    "head_digest" to claim.headDigest,
                ),
            )
        val partKey = bindingId?.toString() ?: "metadata"
        val objectId = "backups/${claim.workspaceId}/${claim.operationId}/$role-$partKey.snap.json"
        val stored =
            archive.putImmutableObject(
                objectId,
                ByteArrayInputStream(snapshotPayload),
                snapshotPayload.size.toLong(),
                deadline,
            )
        return ManifestParticipant(
            role = role,
            bindingId = bindingId,
            generation = generation,
            systemIdentifier = sysId,
            timeline = timeline.toLong(),
            startLsn = startLsn,
            endLsn = endLsn,
            objects = listOf(ManifestObjectRef(stored.objectId, stored.sha256)),
            receipts = null,
        )
    }

    private fun openConnection(
        target: WitnessLocation.Postgres,
        login: DatabaseLogin,
    ): Connection =
        PGSimpleDataSource()
            .apply {
                serverNames = arrayOf(target.host)
                portNumbers = intArrayOf(target.port)
                databaseName = target.database
                user = login.username
                password = login.password
                targetServerType = "primary"
                connectTimeout = TIMEOUT_SECONDS
                socketTimeout = TIMEOUT_SECONDS
            }.connection

    private fun querySingle(
        db: Connection,
        sql: String,
    ): String =
        db.prepareStatement(sql).use { st ->
            st.executeQuery().use { rs ->
                if (!rs.next()) throw StoreRefusal(StoreFailure.UNAVAILABLE)
                rs.getString(1)
            }
        }

    private fun canonicalPath(path: Path): Path = path.toAbsolutePath().normalize()

    private fun readRegularBytes(path: Path): ByteArray {
        val real = path.toAbsolutePath().normalize()
        if (!Files.isRegularFile(real, NOFOLLOW_LINKS)) throw StoreRefusal(StoreFailure.HOLD)
        return Files.readAllBytes(real)
    }

    private fun writeAtomic(
        target: Path,
        bytes: ByteArray,
    ) {
        Files.createDirectories(target.parent)
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val tmp = target.parent.resolve(".manifest-${UUID.randomUUID()}.tmp")
        Files.createFile(tmp, mode)
        try {
            FileChannel.open(tmp, WRITE, NOFOLLOW_LINKS).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) check(ch.write(buf) > 0)
                ch.force(true)
            }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(target.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    companion object {
        private const val TIMEOUT_SECONDS = 5

        fun openArchiveStore(
            profile: StoreProfile,
            mounts: MountedCredentials,
        ): ArchiveStore {
            val fields = WitnessCoordinates.document(profile.encode())
            val archive = fields["archive_target"] as? Map<*, *> ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
            return when (archive["kind"]) {
                "directory" -> {
                    val path = Path.of(requireNotNull(archive["path"] as? String))
                    DirectoryArchiveStore(path)
                }

                "object" -> {
                    val endpoint = URI(requireNotNull(archive["endpoint"] as? String))
                    val bucket = requireNotNull(archive["bucket"] as? String)
                    val prefix = requireNotNull(archive["prefix"] as? String)
                    val credRef = requireNotNull(archive["credential_ref"] as? String)
                    mounts.withSecretBytes(CredentialPurpose.ARCHIVE, credRef) { raw ->
                        val creds = WitnessCoordinates.document(raw)
                        val access = requireNotNull(creds["access_key"] as? String)
                        val secret = requireNotNull(creds["secret_key"] as? String)
                        val region = (creds["region"] as? String) ?: "us-east-1"
                        S3ArchiveStore(endpoint, bucket, prefix, access, secret, region)
                    }
                }

                else -> {
                    throw StoreRefusal(StoreFailure.UNAVAILABLE)
                }
            }
        }

        fun loadVerificationKeys(profile: StoreProfile): Map<String, PublicKey> {
            val fields = WitnessCoordinates.document(profile.encode())
            val raw = fields["backup_verification_keys"] as? Map<*, *> ?: return emptyMap()
            return raw.entries.associate { (kid, encoded) ->
                requireNotNull(kid as? String) to SignedManifest.decodePublicKeyBase64(requireNotNull(encoded as? String))
            }
        }
    }
}

private fun StoreProfile.backupSignerRef(): String? = WitnessCoordinates.document(encode())["backup_signer_ref"] as? String

private fun StoreProfile.backupKeyId(): String? = WitnessCoordinates.document(encode())["backup_key_id"] as? String
