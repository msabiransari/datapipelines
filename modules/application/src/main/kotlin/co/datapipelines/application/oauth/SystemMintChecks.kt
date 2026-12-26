package co.datapipelines.application.oauth

import co.datapipelines.auth.LiveBindingPin
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.OauthSystemClientRepository
import co.datapipelines.auth.OauthSystemClientRow
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SystemAdmissionRow
import co.datapipelines.auth.oauth.SystemCeremony
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemCredentialRepository
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.SystemClientPins
import co.datapipelines.authorization.SystemGrantScope
import co.datapipelines.authorization.SystemMintAuthority
import co.datapipelines.authorization.SystemSubject
import java.util.UUID

/** Whom and what the projection was asked about; its answer must be about exactly this. */
internal class SystemMintRequest(
    val client: SystemClientPins,
    val subject: SystemSubject,
    val workspaceId: UUID?,
)

/**
 * The live checks a System code, grant or use shares (#1239 §A.1/§A.2). Each reads primary and, inside a transaction, holds
 * the row it relied on in share mode, so a revocation commits either before the check or after the effect. An entry has no
 * lock of its own: the caller holds the whole System registry first, with `AuthEntryRepository.holdSystemRegistry` or, to
 * mint, with `IssuerSigningKeys.openForMint`, which may have to take the same row exclusively. The order is registry,
 * member, then client and owner, then admission; no caller may change it.
 */
internal class SystemMintChecks(
    private val clients: OauthSystemClientRepository,
    private val credentials: SystemCredentialRepository,
    private val mfa: MfaRepository,
    private val ceremonies: SystemCeremonyRepository,
    private val directory: SharedLoginDirectoryPort?,
    private val entries: EntryRegistry,
) {
    /** The member's account, factor, sign-in and login credential, all live now; returns the sign-in with its fixed end. */
    fun requireLiveSignIn(
        pin: SignInPin,
        login: LoginEvidence,
        denied: OauthError,
    ): SystemCeremony {
        val live = LiveSessionAssurance.checkForShare(mfa, pin.memberId, pin.factorEpoch, pin.ceremonyId)
        if (live !is LiveSessionAuthorityOutcome.Valid) refuse(denied, "sign_in_not_live")
        if (!LiveBindingPin.judge(pin.memberId, login.method, login.bindingPin, directory).admits) {
            refuse(denied, "login_binding_inactive")
        }
        return ceremonies.find(pin.ceremonyId) ?: refuse(denied, "sign_in_not_live")
    }

    /** The registration at exactly [incarnation], with a live owner at the generation it captured. */
    fun requireClient(
        clientId: UUID,
        incarnation: Long?,
        owners: OwnerEpochReader,
        denied: OauthError,
    ): SystemClientPins {
        val row = clients.findForShare(clientId)?.takeIf { it.state == ACTIVE } ?: refuse(denied, "client_not_active")
        if (incarnation != null && row.incarnation != incarnation) refuse(denied, "client_registration_replaced")
        if (!credentials.isActiveHumanForShare(row.ownerUserId)) refuse(denied, "client_owner_inactive")
        val epoch = owners.currentEpoch(RegistrySide.SYSTEM, row.ownerUserId) ?: unavailable("owner_epoch_unreadable")
        if (epoch != row.ownerEpoch) refuse(denied, "client_owner_epoch_advanced")
        return row.pins()
    }

    /** The approved entry, still valid at every pin. */
    fun requireEntry(
        pins: EntryPins,
        denied: OauthError,
    ): ResolvedEntry =
        when (val found = entries.recheck(pins)) {
            is EntryResolution.Resolved -> found.entry
            is EntryResolution.Denied -> refuse(denied, found.reason)
            is EntryResolution.Unavailable -> unavailable(found.reason)
        }

    /** A federated session enters only through its own provider; a password session through the entry's one provider. */
    fun requireProvider(
        login: LoginEvidence,
        entry: EntryPins,
        denied: OauthError,
    ) {
        val matches =
            when (login.method) {
                LoginMethod.OIDC -> login.providerPin?.id == entry.providerId
                LoginMethod.PWD -> login.providerPin == null
            }
        if (!matches) refuse(denied, "provider_mismatch")
    }

    /**
     * Compares the projection's answer with the stored admission it names. The projection decides; a stored admission that
     * is ended, moved, of another subject or another ceiling means its answer is stale, and nothing is minted on it. An
     * answer about anything but [asked], or with no action left, mints nothing either.
     */
    fun requireAdmission(
        authority: SystemMintAuthority,
        asked: SystemMintRequest,
        denied: OauthError,
    ) {
        val answers = authority.client == asked.client && authority.subject == asked.subject
        val selected = asked.workspaceId == null || asked.workspaceId == authority.workspaceId
        if (!answers || !selected) refuse(denied, "projection_answered_another_request")
        if (authority.actions.isEmpty()) refuse(denied, "no_eligible_action")
        val row = credentials.findAdmissionForShare(authority.admissionId) ?: refuse(denied, "admission_missing")
        if (!row.backs(authority)) refuse(denied, "admission_mismatch")
        val workspace = authority.workspaceId
        if (workspace != null && !credentials.isActiveWorkspaceForShare(workspace)) refuse(denied, "workspace_not_active")
    }

    companion object {
        const val ACTIVE = "ACTIVE"

        /** An omitted `scope` accepts the one the admission has; a named one must be exactly that. */
        fun requireScope(
            requested: String?,
            granted: SystemGrantScope,
        ) {
            if (requested != null && requested != granted.wire) refuse(OauthError.INVALID_SCOPE, "scope_not_granted")
        }
    }
}

internal fun OauthSystemClientRow.pins() =
    SystemClientPins(
        clientId = id,
        profile = profile,
        kind = kind,
        resource = resource,
        incarnation = incarnation,
        ownerUserId = ownerUserId,
        ownerEpoch = ownerEpoch,
    )

private fun SystemAdmissionRow.backs(authority: SystemMintAuthority): Boolean =
    active && revision == authority.admissionRevision && clientId == authority.client.clientId &&
        subjectUserId == authority.subject.userId && scope == authority.scope.wire &&
        workspaceId == authority.workspaceId && roleCeiling == authority.role
