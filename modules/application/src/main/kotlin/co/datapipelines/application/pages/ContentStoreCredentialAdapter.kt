package co.datapipelines.application.pages

import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/**
 * Runtime purpose resolver and AES-256-GCM envelope adapter for DP Pages content stores (P4 A1, Security).
 *
 * Reads role credentials strictly from the runtime's own process-scoped secret mount directory (never the operator
 * profile) and binds each envelope to `pages-store/v1/<workspace_id>/<binding_id>/<credential_generation>/<role>` as
 * GCM AAD through the existing [CredentialEncryptor].
 */
class ContentStoreCredentialAdapter(
    private val encryptor: CredentialEncryptor,
    private val runtimeMount: Path = DEFAULT_RUNTIME_MOUNT,
) : ContentStoreCredentials {
    override fun resolve(
        role: StoreRole,
        reference: String,
    ): StoreLogin {
        require(SECRET_REF.matches(reference)) { "Invalid runtime credential reference" }
        require(runtimeMount.isAbsolute && runtimeMount.toRealPath() == runtimeMount) { "Runtime secret mount must be canonical" }
        val resolved = runtimeMount.resolve(reference).toRealPath()
        require(resolved.startsWith(runtimeMount) && Files.isRegularFile(resolved, NOFOLLOW_LINKS)) {
            "Runtime credential reference escapes mount"
        }
        val raw = Files.newInputStream(resolved, NOFOLLOW_LINKS).use { it.readNBytes(MAX_SECRET_BYTES + 1) }
        try {
            require(raw.size in 1..MAX_SECRET_BYTES) { "Runtime credential payload size out of bounds" }
            return decodeLogin(raw)
        } finally {
            raw.fill(0)
        }
    }

    override fun encrypt(
        workspaceId: UUID,
        bindingId: UUID,
        credentialGeneration: Long,
        role: StoreRole,
        login: StoreLogin,
    ): ByteArray {
        val aad = ContentStoreContract.credentialAad(workspaceId, bindingId, credentialGeneration, role)
        return login.useSecret { user, secret ->
            val payload = WitnessCoordinates.encode(mapOf("username" to user, "password" to secret)).decodeToString()
            encryptor.encrypt(payload, aad)
        }
    }

    override fun decrypt(
        workspaceId: UUID,
        bindingId: UUID,
        credentialGeneration: Long,
        role: StoreRole,
        envelope: ByteArray,
    ): StoreLogin {
        val aad = ContentStoreContract.credentialAad(workspaceId, bindingId, credentialGeneration, role)
        val plaintext = encryptor.decrypt(envelope, aad)
        val bytes = plaintext.toByteArray(Charsets.UTF_8)
        return try {
            decodeLogin(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun decodeLogin(bytes: ByteArray): StoreLogin {
        val doc = WitnessCoordinates.document(bytes)
        require(doc.keys == LOGIN_KEYS) { "Malformed content-store credential document" }
        val username = requireNotNull(doc["username"] as? String).also { require(it.isNotBlank()) }
        val password = requireNotNull(doc["password"] as? String).also { require(it.isNotEmpty()) }
        return StoreLogin(username, password.toCharArray())
    }

    companion object {
        val DEFAULT_RUNTIME_MOUNT: Path = Path.of("/run/secrets/dp-pages/stores")
        private const val MAX_SECRET_BYTES = 65_536
        private val SECRET_REF = Regex("[A-Za-z0-9_-]+")
        private val LOGIN_KEYS = setOf("username", "password")
    }
}
