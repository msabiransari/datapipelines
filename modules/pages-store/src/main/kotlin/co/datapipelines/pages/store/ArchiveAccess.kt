package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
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
import java.util.UUID

/** Opens the one archive a profile names. Its credential authenticates only inside the mounted callback. */
internal object ArchiveAccess {
    fun open(
        profile: StoreProfile,
        mounts: MountedCredentials,
    ): ArchiveStore {
        val archive = profile.document()["archive_target"] as? Map<*, *> ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        return when (archive["kind"]) {
            "directory" -> {
                DirectoryArchiveStore(Path.of(archive.field("path")))
            }

            "object" -> {
                mounts.withSecretBytes(CredentialPurpose.ARCHIVE, archive.field("credential_ref")) { raw ->
                    val credential = WitnessCoordinates.document(raw)
                    val region = (credential["region"] as? String) ?: "us-east-1"
                    val access = credential.field("access_key")
                    val secret = credential.field("secret_key")
                    S3ArchiveStore(URI(archive.field("endpoint")), archive.field("bucket"), archive.field("prefix"), access, secret, region)
                }
            }

            else -> {
                throw StoreRefusal(StoreFailure.UNAVAILABLE)
            }
        }
    }

    private fun Map<*, *>.field(key: String): String = requireNotNull(this[key] as? String)
}

/** The installation's own signing and verification keys. A manifest that these do not verify proves nothing. */
internal class ManifestTrust(
    private val profile: StoreProfile,
) {
    private val keys: Map<String, PublicKey> =
        (profile.document()["backup_verification_keys"] as? Map<*, *>).orEmpty().entries.associate { (id, encoded) ->
            requireNotNull(id as? String) to SignedManifest.decodePublicKeyBase64(requireNotNull(encoded as? String))
        }

    /** Reads one operator file without following a link. */
    fun open(
        path: Path,
        workspace: UUID,
    ): VerifiedManifest {
        val file = path.toAbsolutePath().normalize()
        requireHistory(Files.isRegularFile(file, NOFOLLOW_LINKS))
        return verify(Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }, workspace)
    }

    fun verify(
        bytes: ByteArray,
        workspace: UUID,
    ): VerifiedManifest {
        val verified =
            try {
                require(bytes.size <= LIMIT)
                SignedManifest.verify(bytes, keys)
            } catch (_: Exception) {
                throw StoreRefusal(StoreFailure.HOLD)
            }
        val payload = verified.payload
        requireHistory(payload.installationId == profile.installation && payload.workspaceId == workspace)
        return verified
    }

    /** The new signature has to verify under the published keys, or nobody could ever use the backup. */
    fun sign(
        payload: BackupManifestPayload,
        mounts: MountedCredentials,
    ): VerifiedManifest {
        val signed =
            mounts.withSecretBytes(CredentialPurpose.SIGNER, setting("backup_signer_ref")) { key ->
                SignedManifest.sign(payload, setting("backup_key_id"), SignedManifest.decodePrivateKey(key))
            }
        return SignedManifest.verify(signed, keys)
    }

    /** Refuses before any claim or capture when the profile cannot sign at all. */
    fun requireSigner() {
        if (setting("backup_key_id") !in keys) throw StoreRefusal(StoreFailure.UNAVAILABLE)
        setting("backup_signer_ref")
    }

    private fun setting(key: String) = profile.document()[key] as? String ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)

    private companion object {
        const val LIMIT = 1_048_576
    }
}

/** Replaces one private file in a single durable step. */
internal object PrivateFile {
    private val MODE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

    fun publish(
        target: Path,
        bytes: ByteArray,
    ) {
        Files.createDirectories(target.parent)
        val staged = target.parent.resolve(".manifest-${UUID.randomUUID()}.tmp")
        Files.createFile(staged, MODE)
        try {
            FileChannel.open(staged, WRITE, NOFOLLOW_LINKS).use { file ->
                val content = ByteBuffer.wrap(bytes)
                while (content.hasRemaining()) check(file.write(content) > 0)
                file.force(true)
            }
            Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(target.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
        } finally {
            Files.deleteIfExists(staged)
        }
    }
}

private fun StoreProfile.document(): Map<String, Any?> = WitnessCoordinates.document(encode())
