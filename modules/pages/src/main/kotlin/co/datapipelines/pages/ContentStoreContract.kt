package co.datapipelines.pages

import java.util.UUID

/** Content-store role on a workspace binding. */
enum class StoreRole(
    val wire: String,
) {
    READER("reader"),
    WRITER("writer"),
}

/** Static contract for DP Pages managed content stores (B §5, P4 A1). */
object ContentStoreContract {
    const val SCHEMA = 1
    const val WRITER = 1
    const val IDENTITY_FUNCTION = "system_identifier"
    const val PUBLISHED_VIEW = "published_content_view"
    const val MARKER_VIEW = "workspace_marker_view"

    val tables: List<String> =
        listOf(
            "content_store_state",
            "content_records",
            "content_record_revisions",
            "published_content_records",
            "content_create_requests",
            "content_operations",
        )

    val views: List<String> = listOf(PUBLISHED_VIEW, MARKER_VIEW)

    private val identifier = Regex("[a-z_][a-z0-9_]{0,62}")

    /** Safe schema-qualified PostgreSQL relation reference for P4/P5 SQL queries. */
    fun qualified(
        schema: String,
        relation: String,
    ): String {
        require(identifier.matches(schema)) { "Invalid content schema identifier" }
        require(identifier.matches(relation)) { "Invalid content relation identifier" }
        return "\"$schema\".\"$relation\""
    }

    /** Exact GCM AAD string for CredentialEncryptor (1350 A1). */
    fun credentialAad(
        workspaceId: UUID,
        bindingId: UUID,
        credentialGeneration: Long,
        role: StoreRole,
    ): String {
        require(credentialGeneration > 0) { "Credential generation must be positive" }
        return "pages-store/v1/$workspaceId/$bindingId/$credentialGeneration/${role.wire}"
    }
}

/** Resolved role credential pair, kept out of logs and status documents. */
class StoreLogin(
    val username: String,
    password: CharArray,
) : AutoCloseable {
    private val secret = password.copyOf()

    init {
        require(username.isNotBlank() && secret.isNotEmpty())
    }

    fun <T> useSecret(action: (String, String) -> T): T = action(username, String(secret))

    override fun close() {
        secret.fill('\u0000')
    }

    override fun toString(): String = "StoreLogin"
}

/** Pages-owned credential encryption & purpose-resolution port (zero datasource types in Pages). */
interface ContentStoreCredentials {
    fun resolve(
        role: StoreRole,
        reference: String,
    ): StoreLogin

    fun encrypt(
        workspaceId: UUID,
        bindingId: UUID,
        credentialGeneration: Long,
        role: StoreRole,
        login: StoreLogin,
    ): ByteArray

    fun decrypt(
        workspaceId: UUID,
        bindingId: UUID,
        credentialGeneration: Long,
        role: StoreRole,
        envelope: ByteArray,
    ): StoreLogin
}

/** Read-only live ContentMarker probe for an actively bound content store (E-9 / F-4 c1). */
fun interface ContentMarkerProbe {
    fun readMarker(
        scope: ContinuityScope,
        bindingId: UUID,
    ): ContentMarker?
}
