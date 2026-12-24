package co.datapipelines.application.registry

import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.DISABLED
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.NS
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.REVOKED
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.business.BusinessClientAudienceRow
import co.datapipelines.auth.business.BusinessClientRedirectRow
import co.datapipelines.auth.business.BusinessClientRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.WriteFenceTargets
import java.time.Instant
import java.util.UUID

/**
 * The Business provider-binding and client commands (#1293 round 2, R2-D4, R2-D6, R2-D10). Each plan reads its rows
 * (`FOR UPDATE` when locked) and decides; only `apply` writes. Nothing is deleted: a dropped redirect or audience becomes
 * `DISABLED` and closes its own authority, and listing it again restores the same row.
 */
internal class BusinessClientPlans(
    private val authProviderRepo: AuthProviderRepository,
    private val identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    private val support: BusinessAuthRegistrySupport,
    private val entries: BusinessEntryRepository?,
    private val clock: () -> Instant,
) {
    // ------------------------------------------------------------------ provider bindings

    /** The installation row is locked before `public.auth_providers` (R2-D2's lock order). */
    fun createBinding(
        cmd: ProviderBindingCreateCmd,
        locked: Boolean,
    ): RegistryPlan<BusinessProviderBindingRow> {
        if (!locked) return routeOnly()
        val provider = authProviderRepo.findProviderByIdForShare(cmd.providerId) ?: return notFound("provider_not_found")
        val client = registryRepo.findClientForShare(cmd.clientId) ?: return notFound("client_not_found")
        val audience = cmd.audience.trim()
        return when {
            !provider.isEligibleForBusiness(clock()) -> {
                conflict("provider_not_eligible")
            }

            !client.isActive -> {
                conflict("client_inactive")
            }

            client.kind == CONFIDENTIAL -> {
                conflict("confidential_client_no_provider_binding")
            }

            !registryRepo.hasApprovedAudience(client.id, audience) -> {
                conflict("audience_not_approved")
            }

            else -> {
                RegistryPlan.Write(closure = null) {
                    val created =
                        registryRepo.insertProviderBinding(
                            UUID.randomUUID(),
                            provider.id,
                            client.id,
                            audience,
                            cmd.label.trim(),
                            ACTIVE,
                        )
                    RegistryWrite(created, pin(BusinessReductionTarget.PROVIDER_BINDING, created.id, created.state, created.revision))
                }
            }
        }
    }

    fun updateBinding(
        id: UUID,
        cmd: ProviderBindingUpdateCmd,
        locked: Boolean,
    ): RegistryPlan<BusinessProviderBindingRow> {
        val hint = if (cmd.state == ACTIVE) findBinding(id, locked = false) ?: return notFound(BINDING_NOT_FOUND) else null
        val parentRefusal = hint?.let { bindingParentsRefusal(it, locked) }
        // The routing pass (locked = false) takes no row lock; only the pass under the anchor does (R5-D11).
        val row = (if (locked || hint == null) findBinding(id, locked) else hint) ?: return notFound(BINDING_NOT_FOUND)
        if (hint != null && !hint.sameAuthority(row)) {
            return conflict(RegistryCommandEngine.LOCK_SET_DRIFT)
        }
        return updateBindingPlan(row, cmd, parentRefusal)
    }

    private fun BusinessProviderBindingRow.sameAuthority(other: BusinessProviderBindingRow): Boolean =
        providerId == other.providerId && clientId == other.clientId && audience == other.audience

    private fun updateBindingPlan(
        row: BusinessProviderBindingRow,
        cmd: ProviderBindingUpdateCmd,
        parentRefusal: RegistryPlan.Refuse?,
    ): RegistryPlan<BusinessProviderBindingRow> {
        val stale = terminalOrStale(row.state, row.revision, cmd.expectedRevision)
        val target = cmd.state ?: row.state
        val label = cmd.label?.trim()?.ifEmpty { row.label } ?: row.label
        val restoring = row.state == DISABLED && target == ACTIVE
        return when {
            stale != null -> stale
            target == row.state && label == row.label -> RegistryPlan.Unchanged(row)
            restoring && parentRefusal != null -> parentRefusal
            else -> bindingWrite(row, target, label)
        }
    }

    /** A disable closes the binding's authority; a restore reopens its fence once settled (R2-D4, R2-D6). */
    private fun bindingWrite(
        row: BusinessProviderBindingRow,
        target: String,
        label: String,
    ): RegistryPlan<BusinessProviderBindingRow> {
        val authority = ClosureScope.Authority.providerBinding(NS, row.providerId, row.clientId, row.audience)
        val closure = if (row.state == ACTIVE && target == DISABLED) businessClosure(authority) else null
        val restoring = row.state == DISABLED && target == ACTIVE
        val reopen = if (restoring) setOf(WriteFenceTargets.providerBinding(NS, row.providerId, row.clientId, row.audience)) else emptySet()
        return RegistryPlan.Write(closure, reopen) {
            bindingWritten(requireNotNull(registryRepo.updateProviderBinding(row.id, label, target)))
        }
    }

    fun revokeBinding(
        id: UUID,
        cmd: RevokeByRevisionCmd,
        locked: Boolean,
    ): RegistryPlan<BusinessProviderBindingRow> {
        val row = findBinding(id, locked) ?: return notFound(BINDING_NOT_FOUND)
        terminalOrStale(row.state, row.revision, cmd.expectedRevision, ALREADY_REVOKED)?.let { return it }
        val authority = ClosureScope.Authority.providerBinding(NS, row.providerId, row.clientId, row.audience)
        val closure = if (row.state == ACTIVE) businessClosure(authority) else null
        return RegistryPlan.Write(closure) { bindingWritten(requireNotNull(registryRepo.updateProviderBinding(id, row.label, REVOKED))) }
    }

    private fun bindingParentsRefusal(
        row: BusinessProviderBindingRow,
        locked: Boolean,
    ): RegistryPlan.Refuse? {
        val provider =
            if (locked) authProviderRepo.findProviderByIdForShare(row.providerId) else authProviderRepo.findProviderById(row.providerId)
        val client = if (locked) registryRepo.findClientForShare(row.clientId) else registryRepo.findClient(row.clientId)
        return when {
            provider == null || !provider.isEligibleForBusiness(clock()) -> conflict("provider_not_eligible")
            client == null || !client.isActive -> conflict("client_inactive")
            else -> null
        }
    }

    private fun findBinding(
        id: UUID,
        locked: Boolean,
    ): BusinessProviderBindingRow? = if (locked) registryRepo.findProviderBindingForUpdate(id) else registryRepo.findProviderBinding(id)

    private fun bindingWritten(row: BusinessProviderBindingRow) =
        RegistryWrite(row, pin(BusinessReductionTarget.PROVIDER_BINDING, row.id, row.state, row.revision))

    // ------------------------------------------------------------------ clients

    fun createClient(
        cmd: ClientCreateCmd,
        kind: BusinessClientKind,
        locked: Boolean,
    ): RegistryPlan<ClientProfileView> {
        if (!locked) return routeOnly()
        val audiences = trimDistinct(cmd.audiences)
        val redirects = trimDistinct(cmd.redirects)
        val confidential = kind == BusinessClientKind.CONFIDENTIAL
        return RegistryPlan.Write(closure = null) {
            val created =
                registryRepo.insertClientProfile(
                    id = UUID.randomUUID(),
                    code = cmd.code.trim(),
                    displayName = cmd.displayName.trim(),
                    kind = kind.wire,
                    state = ACTIVE,
                    pkceMethod = if (confidential) null else "S256",
                    tokenEndpointAuthMethod = if (confidential) "private_key_jwt" else "none",
                    browserOrigin = if (kind == BusinessClientKind.BROWSER) cmd.browserOrigin?.trim() else null,
                    defaultAudience = cmd.defaultAudience?.trim()?.takeIf { it.isNotEmpty() } ?: audiences.firstOrNull(),
                )
            redirects.forEach { registryRepo.insertClientRedirect(created.id, kind.wire, it) }
            audiences.forEach { registryRepo.insertClientAudience(created.id, it) }
            clientWritten(created)
        }
    }

    fun updateClient(
        id: UUID,
        cmd: ClientUpdateCmd,
        locked: Boolean,
    ): RegistryPlan<ClientProfileView> {
        val row = findClient(id, locked) ?: return notFound(CLIENT_NOT_FOUND)
        terminalOrStale(row.state, row.revision, cmd.expectedRevision)?.let { return it }
        val change = ClientChange.of(row, cmd, redirectsOf(id, locked), audiencesOf(id, locked))
        val invalid =
            with(change) {
                val origin = cmd.browserOrigin?.trim() ?: browserOrigin
                // R5-D7: the native approved-origin rule applies to the redirects this PUT submits.
                support.validateClientProfile(row.code, displayName, kind, origin, redirects, audiences, cmd.redirects != null)
            }
        return when {
            invalid != null -> RegistryPlan.Refuse(invalid)
            change.isEmpty() -> RegistryPlan.Unchanged(support.clientProfileOf(row))
            movesLiveEntry(row, change) -> conflict(CLIENT_ENTRIES_MUST_BE_ENDED)
            else -> clientWrite(row, change)
        }
    }

    /**
     * Whether [change] moves the origin of a client with a live entry, or drops a redirect a live entry returns to (#1338).
     * An entry pins neither value, so a value moved away and back would revive its old pins; the administrator ends the
     * entry first, and an ended entry never lives again. The locked plan reads this under the client row lock every entry
     * bind and end also takes. An entry whose approval was withdrawn is still live until it ends.
     */
    private fun movesLiveEntry(
        row: BusinessClientRow,
        change: ClientChange,
    ): Boolean {
        val originMoves = change.browserOrigin != row.browserOrigin
        if (entries == null || (!originMoves && change.droppedRedirects.isEmpty())) return false
        val returns = entries.liveReturnsOfClient(row.id)
        return if (originMoves) returns.isNotEmpty() else change.droppedRedirects.any { it.exactUri in returns }
    }

    /** At most one authority closes per command, and never one closes while another reopens (R2-D4). */
    private fun clientWrite(
        row: BusinessClientRow,
        change: ClientChange,
    ): RegistryPlan<ClientProfileView> {
        val closures = closuresOf(row, change)
        val reopen = reopenOf(row, change)
        return when {
            closures.size > 1 || (closures.isNotEmpty() && reopen.isNotEmpty()) -> {
                conflict(SystemProviderPlans.ONE_AUTHORITY_PER_COMMAND)
            }

            else -> {
                RegistryPlan.Write(
                    closures.singleOrNull()?.first,
                    reopen,
                ) { applyClientChange(row, change, closures.singleOrNull()?.second) }
            }
        }
    }

    /** Each closure with the pin of the row whose state it records: the client, or the dropped audience or redirect. */
    private fun closuresOf(
        row: BusinessClientRow,
        change: ClientChange,
    ): List<Pair<RegistryClosure, PinSource>> {
        if (row.state == ACTIVE && change.state == DISABLED) {
            return listOf(businessClosure(ClosureScope.Authority(NS, AuthorityKind.CLIENT, row.id.toString())) to PinSource.Client)
        }
        val redirects =
            change.droppedRedirects.map {
                val hex = RegistryDigests.sha256Hex(it.exactUri)
                businessClosure(ClosureScope.Authority.clientRedirect(NS, row.id, hex)) to PinSource.Redirect(it.id)
            }
        val audiences =
            change.droppedAudiences.map {
                businessClosure(ClosureScope.Authority.clientAudience(NS, row.id, it.audience)) to PinSource.Audience(it.id)
            }
        return redirects + audiences
    }

    private fun reopenOf(
        row: BusinessClientRow,
        change: ClientChange,
    ): Set<FenceTarget> =
        buildSet {
            if (row.state == DISABLED && change.state == ACTIVE) add(WriteFenceTargets.client(NS, row.id.toString()))
            change.restoredRedirects.forEach { add(JdbcClientRegistry.redirectFenceOf(row.id, it.exactUri)) }
            change.restoredAudiences.forEach { add(WriteFenceTargets.clientAudience(NS, row.id, it.audience)) }
        }

    private fun applyClientChange(
        row: BusinessClientRow,
        change: ClientChange,
        pinSource: PinSource?,
    ): RegistryWrite<ClientProfileView> {
        val updated =
            requireNotNull(
                registryRepo.updateClientProfile(row.id, change.displayName, change.state, change.browserOrigin, change.defaultAudience),
            )
        val written = mutableMapOf<UUID, BusinessReductionPin>()
        change.droppedRedirects.forEach { r ->
            registryRepo.setClientRedirectState(r.id, DISABLED)?.let {
                written[r.id] =
                    pin(BusinessReductionTarget.CLIENT_REDIRECT, it.id, it.state, it.revision)
            }
        }
        change.droppedAudiences.forEach { a ->
            registryRepo.setClientAudienceState(a.id, DISABLED)?.let {
                written[a.id] =
                    pin(BusinessReductionTarget.CLIENT_AUDIENCE, it.id, it.state, it.revision)
            }
        }
        change.restoredRedirects.forEach { registryRepo.setClientRedirectState(it.id, ACTIVE) }
        change.restoredAudiences.forEach { registryRepo.setClientAudienceState(it.id, ACTIVE) }
        change.newRedirects.forEach { registryRepo.insertClientRedirect(row.id, change.kind.wire, it) }
        change.newAudiences.forEach { registryRepo.insertClientAudience(row.id, it) }
        if (change.state == DISABLED) identityRepo.endSessionsOfClient(row.id)
        val profile = support.clientProfileOf(updated)
        val pin =
            when (pinSource) {
                is PinSource.Redirect -> written.getValue(pinSource.rowId)
                is PinSource.Audience -> written.getValue(pinSource.rowId)
                PinSource.Client, null -> pin(BusinessReductionTarget.CLIENT_PROFILE, updated.id, updated.state, updated.revision)
            }
        return RegistryWrite(profile, pin)
    }

    fun revokeClient(
        id: UUID,
        cmd: RevokeByRevisionCmd,
        locked: Boolean,
    ): RegistryPlan<ClientProfileView> {
        val row = findClient(id, locked) ?: return notFound(CLIENT_NOT_FOUND)
        terminalOrStale(row.state, row.revision, cmd.expectedRevision, ALREADY_REVOKED)?.let { return it }
        val closure = if (row.state == ACTIVE) businessClosure(ClosureScope.Authority(NS, AuthorityKind.CLIENT, id.toString())) else null
        return RegistryPlan.Write(closure) {
            val revoked =
                requireNotNull(registryRepo.updateClientProfile(id, row.displayName, REVOKED, row.browserOrigin, row.defaultAudience))
            registryRepo.revokeClientRedirects(id)
            registryRepo.revokeClientAudiences(id)
            identityRepo.endSessionsOfClient(id)
            clientWritten(revoked)
        }
    }

    private fun findClient(
        id: UUID,
        locked: Boolean,
    ): BusinessClientRow? = if (locked) registryRepo.findClientForUpdate(id) else registryRepo.findClient(id)

    private fun redirectsOf(
        id: UUID,
        locked: Boolean,
    ): List<BusinessClientRedirectRow> =
        (if (locked) registryRepo.listClientRedirectsForUpdate(id) else registryRepo.listClientRedirects(id)).filter { it.state != REVOKED }

    private fun audiencesOf(
        id: UUID,
        locked: Boolean,
    ): List<BusinessClientAudienceRow> =
        (if (locked) registryRepo.listClientAudiencesForUpdate(id) else registryRepo.listClientAudiences(id)).filter { it.state != REVOKED }

    private fun clientWritten(row: BusinessClientRow) =
        RegistryWrite(support.clientProfileOf(row), pin(BusinessReductionTarget.CLIENT_PROFILE, row.id, row.state, row.revision))

    private sealed interface PinSource {
        data object Client : PinSource

        data class Redirect(
            val rowId: UUID,
        ) : PinSource

        data class Audience(
            val rowId: UUID,
        ) : PinSource
    }

    private val BusinessClientRow.isActive: Boolean get() = enabled && state == ACTIVE

    companion object {
        const val BINDING_NOT_FOUND = "provider_binding_not_found"
        const val CLIENT_NOT_FOUND = "client_not_found"
        const val ALREADY_REVOKED = "already_revoked"
        const val REVISION_MISMATCH = "revision_mismatch"
        const val CLIENT_ENTRIES_MUST_BE_ENDED = "client_entries_must_be_ended"
        private const val CONFIDENTIAL = "confidential"

        fun trimDistinct(values: List<String>): List<String> = values.map(String::trim).filter { it.isNotEmpty() }.distinct()

        fun pin(
            target: BusinessReductionTarget,
            id: UUID,
            state: String,
            revision: Long,
        ) = BusinessReductionPin(target, id, state, revision)

        fun businessClosure(authority: ClosureScope.Authority) = RegistryClosure(authority, ResolvedTargetScope.BusinessWide(NS))

        fun <T> routeOnly(): RegistryPlan<T> = RegistryPlan.Write(closure = null) { error("A create is applied only under the locks") }

        fun notFound(reason: String) = RegistryPlan.Refuse(BusinessRegistryErrors.notFound(reason))

        fun conflict(reason: String) = RegistryPlan.Refuse(BusinessRegistryErrors.conflict(reason, reason))

        /** REVOKED is terminal; a stale revision is a conflict. */
        fun terminalOrStale(
            state: String,
            revision: Long,
            expected: Long,
            revokedReason: String = "revoked_is_terminal",
        ): RegistryPlan.Refuse? =
            when {
                state == REVOKED -> conflict(revokedReason)
                revision != expected -> conflict(REVISION_MISMATCH)
                else -> null
            }
    }
}

/** What a client `PUT` changes, against the client's current non-revoked redirect and audience rows. */
internal data class ClientChange(
    val kind: BusinessClientKind,
    val state: String,
    val displayName: String,
    val browserOrigin: String?,
    val defaultAudience: String?,
    val redirects: List<String>,
    val audiences: List<String>,
    val droppedRedirects: List<BusinessClientRedirectRow>,
    val restoredRedirects: List<BusinessClientRedirectRow>,
    val newRedirects: List<String>,
    val droppedAudiences: List<BusinessClientAudienceRow>,
    val restoredAudiences: List<BusinessClientAudienceRow>,
    val newAudiences: List<String>,
    private val unchangedProfile: Boolean,
) {
    fun isEmpty(): Boolean =
        unchangedProfile &&
            droppedRedirects.isEmpty() && restoredRedirects.isEmpty() && newRedirects.isEmpty() &&
            droppedAudiences.isEmpty() && restoredAudiences.isEmpty() && newAudiences.isEmpty()

    companion object {
        fun of(
            row: BusinessClientRow,
            cmd: ClientUpdateCmd,
            redirectRows: List<BusinessClientRedirectRow>,
            audienceRows: List<BusinessClientAudienceRow>,
        ): ClientChange {
            val kind = BusinessClientKind.fromWire(row.kind)
            val activeRedirects = redirectRows.filter { it.state == ACTIVE }.map { it.exactUri }
            val activeAudiences = audienceRows.filter { it.state == ACTIVE }.map { it.audience }
            val redirects = cmd.redirects?.let(BusinessClientPlans::trimDistinct) ?: activeRedirects
            val audiences = cmd.audiences?.let(BusinessClientPlans::trimDistinct) ?: activeAudiences
            val profile = profileOf(row, cmd, kind)
            return ClientChange(
                kind = kind,
                state = profile.state,
                displayName = profile.displayName,
                browserOrigin = profile.browserOrigin,
                defaultAudience = profile.defaultAudience,
                redirects = redirects,
                audiences = audiences,
                droppedRedirects = redirectRows.filter { it.state == ACTIVE && it.exactUri !in redirects },
                restoredRedirects = redirectRows.filter { it.state == DISABLED && it.exactUri in redirects },
                newRedirects = redirects.filter { uri -> redirectRows.none { it.exactUri == uri } },
                droppedAudiences = audienceRows.filter { it.state == ACTIVE && it.audience !in audiences },
                restoredAudiences = audienceRows.filter { it.state == DISABLED && it.audience in audiences },
                newAudiences = audiences.filter { a -> audienceRows.none { it.audience == a } },
                unchangedProfile = profile == Profile(row.state, row.displayName, row.browserOrigin, row.defaultAudience),
            )
        }

        private fun profileOf(
            row: BusinessClientRow,
            cmd: ClientUpdateCmd,
            kind: BusinessClientKind,
        ) = Profile(
            state = cmd.state ?: row.state,
            displayName = cmd.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: row.displayName,
            browserOrigin = if (kind == BusinessClientKind.BROWSER) (cmd.browserOrigin?.trim() ?: row.browserOrigin) else null,
            defaultAudience = cmd.defaultAudience?.trim()?.takeIf { it.isNotEmpty() } ?: row.defaultAudience,
        )
    }

    /** The scalar part of a client: equal to the stored row's when the `PUT` changes none of it. */
    private data class Profile(
        val state: String,
        val displayName: String,
        val browserOrigin: String?,
        val defaultAudience: String?,
    )
}
