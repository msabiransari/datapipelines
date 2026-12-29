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
        val signerRef = requirePresent(profile.backupSignerRef())
        val keyId = requirePresent(profile.backupKeyId())
        val previous = verifyPreviousManifest(action, verificationKeys)

        openArchiveStore(profile, mounts).use { archive ->
            val prefix = observeReadyPrefix(action.workspace, previous != null)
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
            claimResult.completion?.let { done ->
                return replayCompletedManifest(archive, done, destination, verificationKeys, deadline)
            }
            val claim = claimResult.claim
            val participants = captureParticipants(action, record, logins, prefix, claim, archive, deadline)
            return publishNewManifest(archive, claim, participants, signerRef, keyId, verificationKeys, destination, deadline)
        }
    }

    private fun verifyPreviousManifest(
        action: StoreAction.Backup,
        verificationKeys: Map<String, PublicKey>,
    ): VerifiedManifest? =
        action.previous?.let { prevPath ->
            val verified = SignedManifest.verify(readRegularBytes(prevPath), verificationKeys)
            val sameScope =
                verified.payload.installationId == profile.installation &&
                    verified.payload.workspaceId == action.workspace
            if (!sameScope) throw StoreRefusal(StoreFailure.HOLD)
            verified
        }

    private fun observeReadyPrefix(
        workspaceId: UUID,
        hasPrevious: Boolean,
    ): WorkspacePrefix {
        val prefix = backend.workspaces.observe(ContinuityScope(profile.installation, workspaceId))
        val invalid = (!hasPrevious && prefix.state != WorkspacePrefix.State.READY) || prefix.pending != null
        if (invalid) throw StoreRefusal(StoreFailure.HOLD)
        return prefix
    }

    private fun replayCompletedManifest(
        archive: ArchiveStore,
        existingDone: ArchivePublicationCompletion,
        destination: Path,
        verificationKeys: Map<String, PublicKey>,
        deadline: OperationDeadline,
    ): String {
        val manifestBytes = archive.readObjectBytes(existingDone.manifestObjectId, existingDone.manifestSha256, deadline)
        val verified = SignedManifest.verify(manifestBytes, verificationKeys)
        writeAtomic(destination, manifestBytes)
        return encodeBackupReply(existingDone.operationId, verified.jwsSha256, verified.payload.headDigest, verified.payload.sequence)
    }

    @Suppress("LongParameterList")
    private fun publishNewManifest(
        archive: ArchiveStore,
        claim: ArchivePublicationClaim,
        participants: List<ManifestParticipant>,
        signerRef: String,
        keyId: String,
        verificationKeys: Map<String, PublicKey>,
        destination: Path,
        deadline: OperationDeadline,
    ): String {
        val payload =
            BackupManifestPayload(
                installationId = profile.installation,
                workspaceId = claim.workspaceId,
                headEpoch = claim.headEpoch,
                sequence = claim.headSequence,
                operationId = claim.operationId,
                headDigest = claim.headDigest,
                previousDigest = claim.previousDigest,
                participants = BackupManifestPayload.sortedParticipants(participants),
            )
        val signedJws =
            mounts.withSecretBytes(CredentialPurpose.SIGNER, signerRef) { keyBytes ->
                SignedManifest.sign(payload, keyId, SignedManifest.decodePrivateKey(keyBytes))
            }
        val verified = SignedManifest.verify(signedJws, verificationKeys)
        val manifestObjectId = "manifests/${claim.workspaceId}/${claim.operationId}.jws"
        val stored = archive.putImmutableObject(manifestObjectId, ByteArrayInputStream(signedJws), signedJws.size.toLong(), deadline)
        archive.completePublication(claim, stored.objectId, stored.versionId, verified.jwsSha256, deadline)
        writeAtomic(destination, signedJws)
        return encodeBackupReply(claim.operationId, verified.jwsSha256, payload.headDigest, payload.sequence)
    }

    private fun encodeBackupReply(
        operationId: UUID,
        manifestDigest: String,
        headDigest: String,
        sequence: Long,
    ): String =
        WitnessCoordinates
            .encode(
                mapOf(
                    "operation_id" to operationId.toString(),
                    "manifest_digest" to manifestDigest,
                    "head_digest" to headDigest,
                    "sequence" to sequence,
                ),
            ).decodeToString()

    private fun requirePresent(value: String?): String = value ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    private data class ParticipantSpec(
        val target: WitnessLocation.Postgres,
        val login: DatabaseLogin,
        val role: String,
        val bindingId: UUID?,
        val generation: Long,
    )

    private data class ControlPosition(
        val sysId: String,
        val timeline: Long,
        val lsn: String,
    )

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
        val metaSpec = ParticipantSpec(profile.metadata.database, metaLogin, "metadata", null, 0L)
        result.add(captureSingleParticipant(metaSpec, claim, archive, deadline))

        val activeStore = prefix.markers?.metadata?.store
        val wsBindings = record.bindings.keys.filter { it.installationId == profile.installation && it.workspaceId == action.workspace }
        wsBindings.forEach { tuple ->
            val targetEntry = profile.targets.entries.singleOrNull { it.value.database == tuple.target.server } ?: return@forEach
            val contentLogin = logins["content/${targetEntry.key}"] ?: return@forEach
            val gen = if (activeStore?.bindingId == tuple.bindingId) activeStore.generation else 0L
            val spec = ParticipantSpec(targetEntry.value.database, contentLogin, "content", tuple.bindingId, gen)
            result.add(captureSingleParticipant(spec, claim, archive, deadline))
        }
        return result
    }

    private fun captureSingleParticipant(
        spec: ParticipantSpec,
        claim: ArchivePublicationClaim,
        archive: ArchiveStore,
        deadline: OperationDeadline,
    ): ManifestParticipant {
        val pos =
            openConnection(spec.target, spec.login).use { db ->
                ControlPosition(
                    sysId = querySingle(db, "SELECT system_identifier::text FROM pg_catalog.pg_control_system()"),
                    timeline = querySingle(db, "SELECT timeline_id::text FROM pg_catalog.pg_control_checkpoint()").toLong(),
                    lsn = querySingle(db, "SELECT pg_catalog.pg_current_wal_lsn()::text"),
                )
            }
        val snapshotPayload =
            WitnessCoordinates.encode(
                mapOf(
                    "role" to spec.role,
                    "binding_id" to spec.bindingId?.toString(),
                    "system_identifier" to pos.sysId,
                    "timeline" to pos.timeline,
                    "start_lsn" to pos.lsn,
                    "end_lsn" to pos.lsn,
                    "operation_id" to claim.operationId.toString(),
                    "head_digest" to claim.headDigest,
                ),
            )
        val partKey = spec.bindingId?.toString() ?: "metadata"
        val objectId = "backups/${claim.workspaceId}/${claim.operationId}/${spec.role}-$partKey.snap.json"
        val stored =
            archive.putImmutableObject(
                objectId,
                ByteArrayInputStream(snapshotPayload),
                snapshotPayload.size.toLong(),
                deadline,
            )
        return ManifestParticipant(
            role = spec.role,
            bindingId = spec.bindingId,
            generation = spec.generation,
            systemIdentifier = pos.sysId,
            timeline = pos.timeline,
            startLsn = pos.lsn,
            endLsn = pos.lsn,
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
