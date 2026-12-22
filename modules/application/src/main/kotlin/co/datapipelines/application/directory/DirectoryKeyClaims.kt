package co.datapipelines.application.directory

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginEmailNormalizer
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import java.util.UUID

/**
 * Claims the two unique keys of the shared login directory (#1337 §A.1): the normalized email first, the
 * `(namespace kind, namespace value, subject)` credential second. A missing key is serialized by a unique insert that
 * waits for a concurrent holder; a held key is re-read under its row lock and joined only when [Claimed] is allowed.
 */
internal object DirectoryKeyClaims {
    fun emailOf(session: DirectoryWriteSession<*>): String =
        LoginEmailNormalizer.normalizeOrNull(session.command.rawEmail)
            ?: session.denied(SharedLoginDirectoryReasons.INVALID_OR_RESERVED_EMAIL)

    fun credentialOf(session: DirectoryWriteSession<*>): VerifiedCredentialInput =
        session.command.credential ?: session.denied(SharedLoginDirectoryReasons.INVALID_CREDENTIAL_INPUT)

    fun claimEmail(
        session: DirectoryWriteSession<*>,
        email: String,
        initialState: DirectoryReservationState,
        mayJoin: (AuthIdentityRow) -> Boolean,
    ): Claimed<AuthIdentityRow> {
        val command = session.command
        val inserted =
            session.repository.insertIdentityIfAbsent(
                id = UUID.randomUUID(),
                normalizedEmail = email,
                side = command.side,
                localAccountId = command.localAccountId,
                state = initialState,
                everActive = initialState == DirectoryReservationState.ACTIVE,
                generation = session.repository.nextGeneration(),
                intentId = command.intentId,
            )
        if (inserted != null) return Claimed(inserted, created = true)
        val existing = session.repository.findIdentityByEmailForUpdate(email)?.takeIf { it.side == command.side && mayJoin(it) }
        return existing?.found() ?: session.conflict(SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE)
    }

    /** Joins an existing binding of the same owner when it is active, or when this exact intent wrote it. */
    fun claimBinding(
        session: DirectoryWriteSession<*>,
        identity: AuthIdentityRow,
        initialState: DirectoryReservationState,
    ): Claimed<AuthIdentityBindingRow> {
        val credential = credentialOf(session)
        val command = session.command
        val inserted =
            session.repository.insertBindingIfAbsent(
                id = UUID.randomUUID(),
                identityId = identity.id,
                side = identity.side,
                localAccountId = identity.localAccountId,
                credential = credential,
                state = initialState,
                everActive = initialState == DirectoryReservationState.ACTIVE,
                generation = session.repository.nextGeneration(),
                intentId = command.intentId,
            )
        if (inserted != null) return Claimed(inserted, created = true)
        val existing =
            session.repository
                .findBindingByCredentialForUpdate(credential.namespaceKind, credential.namespaceValue, credential.subject)
                ?.takeIf { row ->
                    row.side == identity.side &&
                        row.localAccountId == identity.localAccountId &&
                        row.identityId == identity.id &&
                        (row.intentId == command.intentId || row.state == DirectoryReservationState.ACTIVE)
                }
        return existing?.found() ?: session.conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
    }
}
