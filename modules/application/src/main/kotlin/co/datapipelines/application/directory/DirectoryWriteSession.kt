package co.datapipelines.application.directory

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryOwnershipReceipt
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.DirectoryWriteContext
import co.datapipelines.auth.SharedLoginDirectoryRepository
import java.util.UUID

/** A typed refusal inside a directory transaction; throwing it rolls every write of the command back (#1337). */
internal class DirectoryRefusal(
    val outcome: DirectoryReservationOutcome<Nothing>,
) : RuntimeException("Shared login directory refusal", null, false, false)

/** A row this command owns, and whether this command inserted it. */
internal data class Claimed<R>(
    val row: R,
    val created: Boolean,
)

/** One command inside its open metadata transaction: its refusals, its side-local write, its receipt and its audit row. */
internal class DirectoryWriteSession<T>(
    val command: DirectoryReservationCommand<T>,
    val repository: SharedLoginDirectoryRepository,
) {
    val correlationId: UUID get() = command.correlationId

    fun conflict(reasonCode: String): Nothing = throw DirectoryRefusal(DirectoryReservationOutcome.Conflict(reasonCode, correlationId))

    fun denied(reasonCode: String): Nothing = throw DirectoryRefusal(DirectoryReservationOutcome.Denied(reasonCode, correlationId))

    /** Runs the side-local write on the locked rows, then answers `Pending` for a pending reservation and `Owned` otherwise. */
    fun complete(
        identity: Claimed<AuthIdentityRow>?,
        binding: Claimed<AuthIdentityBindingRow>?,
        pending: Boolean = false,
    ): DirectoryReservationOutcome<T> {
        val generation = binding?.row?.generation ?: identity?.row?.generation ?: FIRST_GENERATION
        val value = command.sideLocalWrite(contextOf(identity, binding, generation))
        val receipt = receiptOf(identity?.row, binding?.row, generation)
        audit(identity?.row, binding?.row, generation, if (pending) "PENDING" else "ALLOWED")
        return if (pending) {
            DirectoryReservationOutcome.Pending(receipt, value)
        } else {
            DirectoryReservationOutcome.Owned(receipt, value, identity?.created == true, binding?.created == true)
        }
    }

    fun contextOf(
        identity: Claimed<AuthIdentityRow>?,
        binding: Claimed<AuthIdentityBindingRow>?,
        generation: Long,
    ) = DirectoryWriteContext(
        identity = identity?.row,
        binding = binding?.row,
        createdIdentity = identity?.created == true,
        createdBinding = binding?.created == true,
        generation = generation,
        canonicalEmail = identity?.row?.normalizedEmail,
    )

    fun receiptOf(
        identity: AuthIdentityRow?,
        binding: AuthIdentityBindingRow?,
        generation: Long,
        released: Boolean = false,
    ) = DirectoryOwnershipReceipt(
        side = command.side,
        localAccountId = identity?.localAccountId ?: command.localAccountId,
        identityId = identity?.id,
        identityRevision = identity?.revision,
        identityState = identity?.state?.takeUnless { released },
        bindingId = binding?.id,
        bindingRevision = binding?.revision,
        bindingState = binding?.state?.takeUnless { released },
        generation = generation,
        correlationId = correlationId,
    )

    fun audit(
        identity: AuthIdentityRow?,
        binding: AuthIdentityBindingRow?,
        generation: Long,
        outcome: String,
        details: Map<String, Any?> = emptyMap(),
    ) {
        val action = command.intentKind.name.lowercase()
        repository.appendAudit(
            correlationId = correlationId,
            actorSide = command.actorSide,
            actorId = command.actorId,
            action = action,
            targetSide = command.side,
            targetAccountId = identity?.localAccountId ?: command.localAccountId,
            identityId = identity?.id,
            bindingId = binding?.id,
            generation = generation,
            beforeRevision = command.expectedBindingRevision,
            afterRevision = (binding?.revision ?: identity?.revision).takeUnless { outcome == RELEASED },
            outcome = outcome,
            reasonCode = if (outcome == RELEASED) "terminal_never_active_released" else action,
            details = details,
        )
    }

    companion object {
        const val RELEASED = "RELEASED"
        private const val FIRST_GENERATION = 1L
        val SWITCHABLE = setOf(DirectoryReservationState.ACTIVE, DirectoryReservationState.DISABLED)
    }
}

/** Marks a row this command found instead of inserting. */
internal fun <R> R.found(): Claimed<R> = Claimed(this, created = false)
