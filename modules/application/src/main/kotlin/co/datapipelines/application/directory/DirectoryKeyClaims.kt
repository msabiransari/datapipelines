package co.datapipelines.application.directory

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginEmailNormalizer
import co.datapipelines.auth.LoginSide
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

    /**
     * Joins an existing binding of the same owner, when it is active or when this exact intent wrote it. A subject bound
     * through another registration of the same OAuth2 service is not joined; a reviewed OIDC alias is (r11 D1,
     * [VerifiedCredentialInput.mayUseBindingOf]). A credential the upgrade witnessed and nobody holds stays reserved for
     * good, from its former owner too (r14 N1, r15 U1, r16 W2/W3): a person witness keyed by the legacy registration
     * record (`public.auth_directory_legacy_registrations`) refuses under its recorded namespace until the next start
     * writes its tombstone, while an unknown person witness (no record row for its registration ID) refuses the same
     * subject under any namespace of any kind until operator block H records its registration or the row settles as
     * `source_removed`; a Business link witness refuses under its own issuer. The readiness row held `FOR SHARE` keeps
     * that answer true until the insert.
     */
    fun claimBinding(
        session: DirectoryWriteSession<*>,
        identity: AuthIdentityRow,
        initialState: DirectoryReservationState,
    ): Claimed<AuthIdentityBindingRow> {
        val credential = credentialOf(session)
        val command = session.command
        if (identity.side == LoginSide.SYSTEM && holdsAnotherCredential(session, identity, credential)) {
            session.conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        }
        if (session.repository.isWitnessedCredentialUnbound(credential)) {
            session.conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
        }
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
                        credential.mayUseBindingOf(row.providerId) &&
                        row.localAccountId == identity.localAccountId &&
                        row.identityId == identity.id &&
                        (row.intentId == command.intentId || row.state == DirectoryReservationState.ACTIVE)
                }
        return existing?.found() ?: session.conflict(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
    }

    /** A System human has one active credential (V78); the held identity row keeps this answer true until the insert. */
    private fun holdsAnotherCredential(
        session: DirectoryWriteSession<*>,
        identity: AuthIdentityRow,
        credential: VerifiedCredentialInput,
    ): Boolean {
        val active = session.repository.findActiveBindingForAccount(LoginSide.SYSTEM, identity.localAccountId) ?: return false
        return active.namespaceKind != credential.namespaceKind ||
            active.namespaceValue != credential.namespaceValue ||
            active.subject != credential.subject
    }
}
