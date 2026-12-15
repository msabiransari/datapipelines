package co.datapipelines.application.admission

import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.typesystem.Dialect
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Immutable snapshot of the registration a writer was verified under (#1285 §A.3).
 *
 * Covers every field that decides WHICH database a connection reaches and as whom. It leaves out the
 * transient secret and the observational last-test result: neither changes the destination.
 */
data class WriterRegistrationPin(
    val workspaceId: UUID,
    val name: String,
    val dialect: Dialect,
    val jdbcUrl: String,
    val username: String?,
    val credentialKind: CredentialKind,
    val isReadonly: Boolean,
    val properties: DatasourceProperties,
) {
    /** Why this registration can never be a protected writer, or null when its shape is acceptable. */
    internal fun shapeProblem(): String? =
        when {
            dialect != Dialect.POSTGRES -> "non_postgresql_dialect"
            !jdbcUrl.startsWith("jdbc:postgresql:") -> "invalid_writer_jdbc_url"
            WriterSettlementVerifier.containsEmbeddedCredentials(jdbcUrl) -> "invalid_writer_jdbc_url"
            isReadonly -> "readonly_writer_registration"
            else -> null
        }

    /** Connection details stay out of logs, exceptions and assertion output. */
    override fun toString(): String = "WriterRegistrationPin(name=$name, workspaceId=$workspaceId)"

    companion object {
        fun capture(
            workspaceId: UUID,
            datasource: Datasource,
        ): WriterRegistrationPin =
            WriterRegistrationPin(
                workspaceId = workspaceId,
                name = datasource.name,
                dialect = datasource.dialect,
                jdbcUrl = datasource.jdbcUrl,
                username = datasource.username,
                credentialKind = datasource.credentialKind,
                isReadonly = datasource.isReadonly,
                properties = datasource.properties,
            )
    }
}

/** Resolved registration binding pinning datasource revision and verified database identity. */
data class RegisteredWriterBinding(
    val datasourceId: String,
    val workspaceId: UUID,
    val registrationName: String,
    val expectedIdentity: WriterDatabaseIdentity? = null,
    val expectedRegistration: WriterRegistrationPin? = null,
)

/** Resolver from immutable `datasource_id` (registration revision binding) to its live writer binding. */
fun interface WriterBindingResolver {
    fun resolve(datasourceId: String): RegisteredWriterBinding?
}

/** The registration and database identity an activated writer is held to. */
data class VerifiedWriterPin(
    val registration: WriterRegistrationPin,
    val identity: WriterDatabaseIdentity,
)

/**
 * Deterministic pause points between writer verification and use. Production wiring keeps [NOOP]; contract
 * tests hold these points to swap the writer, revoke access or burn the deadline in the window they guard.
 */
interface WriterHandoffBarrier {
    /** After the read-only verification passed and before the verified connection is used. */
    fun afterVerification(datasourceId: String) = Unit

    /** Inside the open writer transaction, before the last identity, registration and authority rechecks. */
    fun beforeClaim(decisionId: UUID) = Unit

    /** Immediately after a Stage-2 commit-window permit was persisted and before irreversible writer COMMIT. */
    fun afterCommitPermitAcquired(
        datasourceId: String,
        decisionId: UUID,
        operationKind: String,
    ) = Unit

    companion object {
        val NOOP = object : WriterHandoffBarrier {}
    }
}

/**
 * Per-datasource activation state: the pin an activation established, incompatibility closures ([closedActivations]),
 * restore-hold closures ([heldDatasources]), and verified-but-not-yet-released hold candidates. Separating hold
 * closure from incompatibility closure lets a released restore hold restore service on every replica while preserving
 * incompatibility closures verbatim.
 */
internal class WriterActivations {
    private val establishedPins = ConcurrentHashMap<String, VerifiedWriterPin>()
    private val closedActivations = ConcurrentHashMap<String, String>()
    private val heldDatasources = ConcurrentHashMap<String, Boolean>()
    private val verifiedHoldCandidates = ConcurrentHashMap<String, VerifiedWriterPin>()

    fun establishedPin(datasourceId: String): VerifiedWriterPin? = establishedPins[datasourceId]

    fun isClosed(datasourceId: String): Boolean = closedActivations.containsKey(datasourceId)

    fun isHeld(datasourceId: String): Boolean = heldDatasources.containsKey(datasourceId)

    fun close(
        datasourceId: String,
        reason: String,
    ) {
        closedActivations[datasourceId] = reason
    }

    fun markHeld(datasourceId: String) {
        verifiedHoldCandidates.remove(datasourceId)
        heldDatasources[datasourceId] = true
    }

    fun clearHeld(datasourceId: String) {
        heldDatasources.remove(datasourceId)
    }

    /** Records a verified pin for an upcoming hold release while keeping the activation CLOSED. */
    fun stashVerifiedCandidate(
        datasourceId: String,
        pin: VerifiedWriterPin,
    ): Boolean {
        val established = establishedPins[datasourceId]
        if (established != null && established != pin) return false
        verifiedHoldCandidates[datasourceId] = pin
        return true
    }

    /** Opens a previously stashed verified candidate (if any) and clears hold state after primary release committed. */
    fun releaseHold(datasourceId: String) {
        val candidate = verifiedHoldCandidates.remove(datasourceId)
        if (candidate != null) open(datasourceId, candidate)
        heldDatasources.remove(datasourceId)
    }

    /** Opens the activation under [pin]; returns false without changing the pin when another one is established. */
    fun open(
        datasourceId: String,
        pin: VerifiedWriterPin,
    ): Boolean {
        val winner = establishedPins.putIfAbsent(datasourceId, pin) ?: pin
        if (winner != pin) return false
        closedActivations.remove(datasourceId)
        return true
    }

    /** Operator recovery: forgets the pin. The activation stays closed until it is verified again. */
    fun forget(datasourceId: String) {
        establishedPins.remove(datasourceId)
        verifiedHoldCandidates.remove(datasourceId)
    }
}
