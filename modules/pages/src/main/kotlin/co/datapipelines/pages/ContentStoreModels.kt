package co.datapipelines.pages

import co.datapipelines.typesystem.DatapipelinesException
import java.time.Instant
import java.util.UUID

/** Physical coordinates and roles for a provisioned DP Pages content store. */
data class ContentStoreTarget(
    val host: String,
    val port: Int,
    val database: String,
    val schema: String,
    val systemIdentifier: String,
    val readerRole: String,
    val writerRole: String,
) {
    init {
        require(host.isNotBlank() && port in 1..MAX_PORT)
        require(database.isNotBlank() && schema.isNotBlank())
        require(systemIdentifier.toULongOrNull()?.toString() == systemIdentifier && systemIdentifier != "0")
        require(readerRole.isNotBlank() && writerRole.isNotBlank() && readerRole != writerRole)
    }

    private companion object {
        const val MAX_PORT = 65_535
    }
}

/** Active or retired workspace content-store row from `site_content_stores`. */
data class ContentStoreBinding(
    val workspaceId: UUID,
    val bindingId: UUID,
    val databaseIdentity: String,
    val schemaName: String,
    val schemaLevel: Int,
    val readerEnvelope: ByteArray,
    val writerEnvelope: ByteArray,
    val credentialGeneration: Long,
    val epoch: Long,
    val retiredAt: Instant? = null,
) {
    init {
        require(databaseIdentity.isNotBlank() && schemaName.isNotBlank())
        require(schemaLevel > 0 && credentialGeneration > 0 && epoch >= 0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ContentStoreBinding) return false
        return workspaceId == other.workspaceId &&
            bindingId == other.bindingId &&
            databaseIdentity == other.databaseIdentity &&
            schemaName == other.schemaName &&
            schemaLevel == other.schemaLevel &&
            readerEnvelope.contentEquals(other.readerEnvelope) &&
            writerEnvelope.contentEquals(other.writerEnvelope) &&
            credentialGeneration == other.credentialGeneration &&
            epoch == other.epoch &&
            retiredAt == other.retiredAt
    }

    override fun hashCode(): Int {
        var result = workspaceId.hashCode()
        result = 31 * result + bindingId.hashCode()
        result = 31 * result + databaseIdentity.hashCode()
        result = 31 * result + schemaName.hashCode()
        result = 31 * result + schemaLevel
        result = 31 * result + readerEnvelope.contentHashCode()
        result = 31 * result + writerEnvelope.contentHashCode()
        result = 31 * result + credentialGeneration.hashCode()
        result = 31 * result + epoch.hashCode()
        result = 31 * result + (retiredAt?.hashCode() ?: 0)
        return result
    }
}

/** Input for the authorized store-setting service (B §4 `store` setting). */
data class ContentStoreAttachRequest(
    val workspaceId: UUID,
    val siteId: UUID,
    val expectedRevision: Long,
    val bindingId: UUID,
    val host: String,
    val port: Int,
    val database: String,
    val schema: String,
    val readerSecretRef: String,
    val writerSecretRef: String,
) {
    init {
        require(expectedRevision > 0)
        require(host.isNotBlank() && port in 1..MAX_PORT)
        require(database.isNotBlank() && schema.isNotBlank())
        require(readerSecretRef.isNotBlank() && writerSecretRef.isNotBlank() && readerSecretRef != writerSecretRef)
    }

    private companion object {
        const val MAX_PORT = 65_535
    }
}

/** Verified result of A1's short-lived reader and writer probes against a content target. */
data class ContentStoreProbeResult(
    val systemIdentifier: String,
    val schemaVersion: Int,
    val checksum: String,
    val marker: ContentMarker,
    val readerRole: String,
    val writerRole: String,
)

/** One durable `content_operations` receipt row (B §5, P4 A1). */
data class ContentOperationReceipt(
    val operationId: UUID,
    val reservedSequence: Long,
    val committedEpoch: Long,
    val outcome: OperationOutcome,
    val auditActor: String? = null,
    val clientId: String? = null,
    val delegatedActor: String? = null,
    val commandId: String? = null,
    val decisionId: UUID? = null,
    val commandDigest: String? = null,
    val recordId: UUID? = null,
    val resultRevision: Long? = null,
    val refusalCode: String? = null,
    val receiptRef: UUID = operationId,
) {
    init {
        require(reservedSequence > 0 && committedEpoch >= 0 && receiptRef == operationId)
        require(resultRevision == null || (outcome == OperationOutcome.COMMITTED && resultRevision > 0))
        require(refusalCode == null || outcome == OperationOutcome.REFUSED)
    }
}

/** One durable six-key create receipt row in `content_create_requests` (B 359, P4 A1). */
data class ContentCreateReceipt(
    val bindingId: UUID,
    val siteId: UUID,
    val recordType: String,
    val stableActor: String,
    val channelActorRevision: String,
    val idempotencyKey: String,
    val commandDigest: String,
    val recordId: UUID,
    val originalRevision: Long,
) {
    init {
        require(recordType.isNotBlank() && stableActor.isNotBlank())
        require(channelActorRevision.isNotBlank() && idempotencyKey.isNotBlank())
        require(originalRevision > 0)
    }
}

/** Pool saturation within the request deadline (429 `page.busy`, Retry-After 1 s; B 394, 434). */
class ContentStoreBusyException(
    val retryAfterSeconds: Long = 1L,
    message: String = "Content store pool exhausted",
    cause: Throwable? = null,
) : DatapipelinesException(
        PagesErrorCodes.PAGE_BUSY,
        message,
        mapOf("retry_after_seconds" to retryAfterSeconds),
        cause,
    )

/** Unreachable target, disposed pool generation, or static connection-limit refusal (503 `page.unavailable`; B 394). */
class ContentStoreUnavailableException(
    message: String = "Content store unavailable",
    cause: Throwable? = null,
) : DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, message, emptyMap(), cause)
