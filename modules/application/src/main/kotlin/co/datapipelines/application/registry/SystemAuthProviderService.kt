package co.datapipelines.application.registry

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthRegistryStateRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderMetadataException
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.UserRepository
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.dao.DataAccessException
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.UUID

/** Collaborators used to prepare and refresh provider metadata for [SystemAuthProviderService]. */
class SystemProviderMetadataDeps(
    val authProperties: AuthProperties,
    val metadataHttpClient: ProviderMetadataHttpClient,
    val secretSealer: SecretSealer,
    val objectMapper: ObjectMapper,
)

/**
 * System-side administration of the shared identity provider registry (#1293).
 *
 * Every command runs through the one [RegistryCommandEngine]: the registry singleton is locked first, the super admin is
 * re-read under it, and a change that ends a provider's trust goes through the transition service of the one
 * [AuthorityTransitionRuntime], which production declares inactive, so such a change is refused there with
 * `transition_runtime_unavailable` (R2-D3). Metadata is fetched before the transaction and applied only if the locked row's
 * revision is the one it was fetched for (R2-D6).
 */
class SystemAuthProviderService(
    private val repository: AuthProviderRepository,
    userRepository: UserRepository,
    private val mfaRepository: MfaRepository,
    metadata: SystemProviderMetadataDeps,
    transactionManager: PlatformTransactionManager,
    authority: AuthorityTransitionRuntime,
    private val digester: RegistryRequestDigester,
    /** #1338 r6 S1: a provider session's directory binding, checked with the caller. Null only in slice tests. */
    private val sharedLoginDirectory: SharedLoginDirectoryPort?,
    private val clock: () -> Instant = Instant::now,
    namespaceAdapter: ProviderNamespaceAdapter = ProviderNamespaceAdapter.DEFAULT,
    entryRepository: AuthEntryRepository? = null,
) {
    private val entryPlans = entryRepository?.let { SystemEntryPlans(repository, it, authority) }
    private val entryRows = entryRepository
    private val metadataHttpClient = metadata.metadataHttpClient
    private val engine = RegistryCommandEngine(transactionManager, authority)
    private val preparer =
        SystemAuthProviderPreparer(
            metadata.authProperties,
            metadata.metadataHttpClient,
            metadata.secretSealer,
            metadata.objectMapper,
            clock,
        )
    private val plans =
        SystemProviderPlans(
            repository,
            userRepository,
            metadata.authProperties,
            metadata.metadataHttpClient,
            metadata.secretSealer,
            preparer,
            clock,
            namespaceAdapter,
            entryPlans,
        )

    fun listProviders(
        actor: AuthenticatedPrincipal,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<ProviderListView> =
        read(actor) {
            val state = repository.readRegistryState()
            val items = repository.listProviders(limit.coerceIn(1, MAX_PAGE_SIZE), offset.coerceAtLeast(0)).map(preparer::toView)
            RegistryCommandOutcome.Applied(
                ProviderListView(
                    registryRevision = state.registryRevision,
                    initialized = state.initialized,
                    configDriftDetected = state.configDriftDetected,
                    configDriftSummary = state.configDriftSummary,
                    providers = items,
                ),
            )
        }

    fun getProvider(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
    ): RegistryCommandOutcome<ProviderDetailView> =
        read(actor) {
            val state = repository.readRegistryState()
            val row = repository.findProviderById(providerId)
            if (row == null) {
                SystemRegistryErrors.notFound(PROVIDER_NOT_FOUND)
            } else {
                RegistryCommandOutcome.Applied(
                    ProviderDetailView(state.registryRevision, preparer.toView(row), repository.listProviderVersions(providerId)),
                )
            }
        }

    fun readStateSummary(): AuthRegistryStateRow = repository.readRegistryState()

    // ------------------------------------------------------------------ entry approvals (#1338)

    /** One page of this provider's entry approvals, both sides, by immutable id; authorized before any lookup. */
    fun listEntryApprovals(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cursor: String?,
    ): RegistryCommandOutcome<EntryPage<EntryApprovalView>> =
        read(actor) {
            val plans = entryPlans ?: return@read SystemRegistryErrors.unavailable(ENTRY_STORE_UNAVAILABLE)
            val rows = requireNotNull(entryRows)
            val provider = repository.findProviderById(providerId) ?: return@read SystemRegistryErrors.notFound(PROVIDER_NOT_FOUND)
            val after =
                when (val decoded = EntryCursors.decode(cursor, EntryCursors.APPROVALS, providerId)) {
                    EntryCursors.Decoded.Invalid -> return@read SystemRegistryErrors.invalid(INVALID_CURSOR, INVALID_CURSOR)
                    EntryCursors.Decoded.First -> null
                    is EntryCursors.Decoded.After -> decoded.lastId
                }
            val page = rows.pageApprovals(providerId, after, EntryCursors.PAGE_SIZE)
            RegistryCommandOutcome.Applied(
                EntryCursors.page(page, EntryCursors.APPROVALS, providerId, { it.approvalId }) { plans.view(it, provider.trustRevision) },
            )
        }

    /** Records one exact origin and return approval under the provider's current trust revision (#1338). */
    fun approveEntry(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: EntryApproveCommand,
    ): RegistryCommandOutcome<EntryApprovalView> {
        preflight(actor)?.let { return it }
        val plans = entryPlans ?: return SystemRegistryErrors.unavailable(ENTRY_STORE_UNAVAILABLE)
        val canonical = canonicalApproval(cmd) ?: return SystemRegistryErrors.invalid(ORIGIN_INVALID, ORIGIN_INVALID)
        return plans.approveInputRefusal(canonical) ?: runApprove(actor, providerId, canonical, plans)
    }

    /** A browser approval with its origin in canonical form; null when that origin is not one exact HTTPS origin. */
    private fun canonicalApproval(cmd: EntryApproveCommand): EntryApproveCommand? =
        if (cmd.kind == KIND_BROWSER) EntryInputRules.canonicalOrigin(cmd.origin)?.let { cmd.copy(origin = it) } else cmd

    private fun runApprove(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        canonical: EntryApproveCommand,
        plans: SystemEntryPlans,
    ): RegistryCommandOutcome<EntryApprovalView> {
        val command =
            RegistryCommand(
                kind = KIND_ENTRY_APPROVE,
                targetId = providerId.toString(),
                idempotencyKey = keyOf(canonical.idempotencyKey),
                requestDigest = digester.digest(KIND_ENTRY_APPROVE, providerId.toString(), canonical),
                expectedRevision = canonical.expectedProviderRevision,
                correlationId = canonical.correlationId,
            ) { locked -> plans.approve(providerId, canonical, actor.userId, locked) }
        return engine.run(ledger(actor, canonical.correlationId), command)
    }

    /** Withdraws one approval of this provider; its closure ends every lineage that entered through it (#1338). */
    fun withdrawEntry(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: EntryWithdrawCommand,
    ): RegistryCommandOutcome<EntryApprovalView> {
        preflight(actor)?.let { return it }
        val plans = entryPlans ?: return SystemRegistryErrors.unavailable(ENTRY_STORE_UNAVAILABLE)
        return plans.withdrawInputRefusal(cmd) ?: runWithdraw(actor, providerId, cmd, plans)
    }

    private fun runWithdraw(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: EntryWithdrawCommand,
        plans: SystemEntryPlans,
    ): RegistryCommandOutcome<EntryApprovalView> {
        // The audit row names the approval only when it is one of this provider's: an approval's provider never changes,
        // so this unlocked read cannot go stale. An unknown or foreign id audits with no approval and answers not found.
        val auditedApproval =
            try {
                entryRows?.findApproval(cmd.approvalId)?.takeIf { it.providerId == providerId }?.approvalId
            } catch (_: DataAccessException) {
                return SystemRegistryErrors.unavailable(PRIMARY_UNAVAILABLE)
            }
        val command =
            RegistryCommand(
                kind = KIND_ENTRY_WITHDRAW,
                targetId = providerId.toString(),
                idempotencyKey = keyOf(cmd.idempotencyKey),
                requestDigest = digester.digest(KIND_ENTRY_WITHDRAW, providerId.toString(), cmd),
                expectedRevision = cmd.expectedProviderRevision,
                correlationId = cmd.correlationId,
                auditApprovalId = auditedApproval,
            ) { locked -> plans.withdraw(providerId, cmd, locked) }
        return engine.run(ledger(actor, cmd.correlationId), command)
    }

    fun listEligibleProvidersForBusinessView(): List<BusinessVisibleProviderSummary> {
        val now = clock()
        return repository
            .listEligibleBusinessProviders()
            .filter { it.isEligibleForBusiness(now) }
            .map {
                BusinessVisibleProviderSummary(
                    id = it.id,
                    registrationId = it.registrationId,
                    displayName = it.displayName,
                    issuerUri = requireNotNull(it.issuerUri),
                    state = it.state,
                    revision = it.revision,
                )
            }
    }

    /** Active System-enabled providers' picture hosts for the avatar proxy allowlist (#1293). */
    fun activeSystemPictureHosts(): Set<String> =
        repository
            .listActiveSystemProviders()
            .flatMap { it.pictureHosts }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun createProvider(
        actor: AuthenticatedPrincipal,
        cmd: ProviderCreateCommand,
    ): RegistryCommandOutcome<ProviderView> {
        // An outbound metadata fetch is made only for a caller who is a live super admin at that moment.
        (preflight(actor) ?: plans.createInputRefusal(cmd))?.let { return it }
        val ledger = ledger(actor, cmd.correlationId)
        lateinit var prepared: PreparedCreate
        val command =
            RegistryCommand(
                kind = KIND_CREATE,
                targetId = null,
                idempotencyKey = keyOf(cmd.idempotencyKey),
                requestDigest = digester.digest(KIND_CREATE, null, cmd),
                expectedRevision = 1L,
                correlationId = cmd.correlationId,
                successStatus = RegistryCommandOutcome.HTTP_CREATED,
            ) { locked -> plans.create(prepared, locked) }
        engine.storedAnswer(ledger, command)?.let { return it }
        prepared =
            try {
                preparer.prepareNewProvider(actor, cmd.registrationId.trim(), cmd)
            } catch (e: ProviderMetadataException) {
                return SystemRegistryErrors.invalid(e.reasonCode, e.message ?: e.reasonCode)
            }
        return engine.run(ledger, command)
    }

    fun updateProvider(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: ProviderUpdateCommand,
    ): RegistryCommandOutcome<ProviderView> {
        preflight(actor)?.let { return it }
        plans.updateInputRefusal(cmd)?.let { return it }
        val refresh = fetchRefresh(providerId, cmd)
        val command =
            RegistryCommand(
                kind = KIND_UPDATE,
                targetId = providerId.toString(),
                idempotencyKey = keyOf(cmd.idempotencyKey),
                requestDigest = digester.digest(KIND_UPDATE, providerId.toString(), cmd),
                expectedRevision = cmd.expectedRevision,
                correlationId = cmd.correlationId,
            ) { locked -> plans.update(providerId, cmd, refresh, locked) }
        return engine.run(ledger(actor, cmd.correlationId), command)
    }

    fun revokeProvider(
        actor: AuthenticatedPrincipal,
        providerId: UUID,
        cmd: ProviderRevokeCommand,
    ): RegistryCommandOutcome<ProviderView> {
        preflight(actor)?.let { return it }
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            return SystemRegistryErrors.invalid("invalid_revoke_request", "expected_revision and reason are required")
        }
        val command =
            RegistryCommand(
                kind = KIND_REVOKE,
                targetId = providerId.toString(),
                idempotencyKey = keyOf(cmd.idempotencyKey),
                requestDigest = digester.digest(KIND_REVOKE, providerId.toString(), cmd),
                expectedRevision = cmd.expectedRevision,
                correlationId = cmd.correlationId,
            ) { locked -> plans.revoke(providerId, cmd, locked) }
        return engine.run(ledger(actor, cmd.correlationId), command)
    }

    /**
     * Fetches refreshed OIDC metadata before any transaction (R2-D6). The fetch is pinned to the revision it read; the
     * locked plan applies it only if the row still has that revision, and a failed fetch writes nothing but its audit row.
     */
    private fun fetchRefresh(
        providerId: UUID,
        cmd: ProviderUpdateCommand,
    ): MetadataRefresh {
        if (!cmd.refreshMetadata) return MetadataRefresh.None
        val row =
            try {
                repository.findProviderById(providerId)
            } catch (_: DataAccessException) {
                null
            }
        if (row == null || row.protocol != AuthProviderRow.PROTOCOL_OIDC || row.revision != cmd.expectedRevision) {
            return MetadataRefresh.None
        }
        val origins = cmd.approvedOrigins?.map(metadataHttpClient::canonicalizeOrigin)?.sorted() ?: row.approvedOrigins
        return try {
            val pinned =
                metadataHttpClient.fetchOidcMetadata(
                    expectedIssuerUri = requireNotNull(row.issuerUri),
                    discoveryUri = requireNotNull(row.discoveryUri),
                    approvedOrigins = origins.toSet(),
                )
            MetadataRefresh.Fetched(pinned, row.revision)
        } catch (e: ProviderMetadataException) {
            MetadataRefresh.Failed(e.reasonCode)
        }
    }

    private fun <T> read(
        actor: AuthenticatedPrincipal,
        block: () -> RegistryCommandOutcome<T>,
    ): RegistryCommandOutcome<T> =
        try {
            SystemRegistryLedger.liveSuperAdminRefusal(mfaRepository, sharedLoginDirectory, actor, forShare = false) ?: block()
        } catch (_: DataAccessException) {
            SystemRegistryErrors.unavailable(PRIMARY_UNAVAILABLE)
        }

    private fun preflight(actor: AuthenticatedPrincipal): RegistryCommandOutcome.Rejected? =
        try {
            SystemRegistryLedger.liveSuperAdminRefusal(mfaRepository, sharedLoginDirectory, actor, forShare = false)
        } catch (_: DataAccessException) {
            SystemRegistryErrors.unavailable(PRIMARY_UNAVAILABLE)
        }

    private fun ledger(
        actor: AuthenticatedPrincipal,
        correlationId: UUID,
    ) = SystemRegistryLedger(repository, mfaRepository, sharedLoginDirectory, actor, correlationId)

    private fun keyOf(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val KIND_CREATE = "provider.create"
        const val KIND_UPDATE = "provider.update"
        const val KIND_REVOKE = "provider.revoke"
        const val KIND_ENTRY_APPROVE = "entry.approve"
        const val KIND_ENTRY_WITHDRAW = "entry.withdraw"
        const val PROVIDER_NOT_FOUND = "provider_not_found"
        const val INVALID_CURSOR = "invalid_cursor"
        const val ENTRY_STORE_UNAVAILABLE = "entry_store_unavailable"
        private const val ORIGIN_INVALID = "entry_origin_invalid"
        private const val KIND_BROWSER = "browser"
        private const val PRIMARY_UNAVAILABLE = "primary_unavailable"
        private const val MAX_PAGE_SIZE = 200
    }
}
