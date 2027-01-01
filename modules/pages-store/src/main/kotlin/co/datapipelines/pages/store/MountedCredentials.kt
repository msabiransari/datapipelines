package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/** Fixed destinations on the process's read-only mount. Purpose never comes from an argument or a profile. */
internal enum class CredentialPurpose(
    val directory: String,
) {
    OPERATOR("operator"),
    METADATA("metadata"),
    ENROLLMENT_READER("metadata-reader"),
    WITNESS("witness"),
    READER("reader"),
    WRITER("writer"),
    MIGRATOR("migrator"),
    REPLICATION("replication"),
    ARCHIVE("archive"),
    SIGNER("signer"),
}

/** A credential can authenticate only inside the consuming callback. Do not synthesize diagnostic string representations. */
internal class MountedCredentials(
    private val root: Path = Path.of("/run/secrets/dp-pages"),
) {
    init {
        require(root.isAbsolute && root.normalize() == root)
    }

    fun <T> login(
        purpose: CredentialPurpose,
        reference: String,
        operation: (String, String) -> T,
    ): T {
        val bytes = read(purpose, reference)
        try {
            val fields = WitnessCoordinates.document(bytes)
            require(fields.keys == setOf("username", "password"))
            val login = requireNotNull(fields["username"] as? String)
            val password = requireNotNull(fields["password"] as? String)
            require(login.isNotBlank() && password.isNotEmpty())
            return operation(login, password)
        } finally {
            bytes.fill(0)
        }
    }

    /** The operator pin is deployment-owned. Neither registry bytes nor a fresh database selects its identity. */
    fun operator(reference: String): Map<String, Any?> {
        val bytes = read(CredentialPurpose.OPERATOR, reference)
        try {
            return WitnessCoordinates.document(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /** Read raw secret bytes (such as an Ed25519 signing key or S3 credential JSON) inside a zeroing callback. */
    fun <T> withSecretBytes(
        purpose: CredentialPurpose,
        reference: String,
        operation: (ByteArray) -> T,
    ): T {
        val bytes = read(purpose, reference)
        try {
            return operation(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun read(
        purpose: CredentialPurpose,
        reference: String,
    ): ByteArray {
        require(REFERENCE.matches(reference))
        val mount = root.resolve(purpose.directory)
        require(mount.toRealPath() == mount)
        val leaf = mount.resolve(reference).toRealPath()
        require(leaf.startsWith(mount) && Files.isRegularFile(leaf, NOFOLLOW_LINKS))
        return Files.newInputStream(leaf, READ, NOFOLLOW_LINKS).use {
            it.readNBytes(LIMIT + 1).also { bytes -> require(bytes.size in 1..LIMIT) }
        }
    }

    private companion object {
        const val LIMIT = 65_536
        val REFERENCE = Regex("[A-Za-z0-9_-]+")
    }
}
