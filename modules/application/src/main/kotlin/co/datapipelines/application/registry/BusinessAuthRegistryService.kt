package co.datapipelines.application.registry

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.business.BusinessRegistryAccess
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.ACTIVE
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.DISABLED
import co.datapipelines.application.registry.BusinessAuthRegistrySupport.Companion.MAX_PAGE
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.business.BusinessAdmissionScopeRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.BusinessSeedPins
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.dao.DataAccessException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * Business administration of the five registry collections (#1293): provider bindings, clients, services with their
 * keys, admissions and tenant bindings.
 *
 * Every read and command re-derives the caller from stored rows (R2-D7); every command runs through the one
 * [RegistryCommandEngine] with the installation row as its anchor, and a change that ends an authority goes through the
 * transition service of the one [AuthorityTransitionRuntime] (R2-D2, R2-D3).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class BusinessAuthRegistryService(
    authProviderRepo: AuthProviderRepository,
    private val installationRepo: BusinessInstallationRepository,
    identityRepo: BusinessIdentityRepository,
    private val registryRepo: BusinessProviderRegistryRepository,
    metadataHttpClient: ProviderMetadataHttpClient,
    objectMapper: ObjectMapper,
    transactionManager: PlatformTransactionManager,
    authority: AuthorityTransitionRuntime,
    private val access: BusinessRegistryAccess,
    private val digester: RegistryRequestDigester,
    clock: () -> Instant = Instant::now,
    trustedOrigins: BusinessTrustedOrigins = BusinessTrustedOrigins(),
    entryRepository: BusinessEntryRepository? = null,
    entryApprovals: AuthEntryRepository? = null,
    r5Verifier: R5HostVerifier = R5HostVerifier.FAIL_CLOSED,
) {
    private val tx = TransactionTemplate(transactionManager)
    private val engine = RegistryCommandEngine(transactionManager, authority)
    private val support = BusinessAuthRegistrySupport(registryRepo, metadataHttpClient, objectMapper, trustedOrigins)
    private val clients = BusinessClientPlans(authProviderRepo, identityRepo, registryRepo, support, entryRepository, clock)
    private val services = BusinessServicePlans(identityRepo, registryRepo)
    private val admissions = BusinessAdmissionPlans(installationRepo, identityRepo, registryRepo, access)
    private val targetAccess = BusinessRegistryTargetAccess(identityRepo, registryRepo)
    private val entryPlans =
        if (entryRepository != null && entryApprovals != null) {
            BusinessEntryPlans(authProviderRepo, entryApprovals, registryRepo, installationRepo, entryRepository, trustedOrigins, clock)
        } else {
            null
        }

    /** The private writer #1298's R5 host adapter calls inside its own transaction; null without the entry store (#1338). */
    val entryWriter: EntryWriter? = entryPlans?.let { plans -> entryRepository?.let { JdbcEntryWriter(it, plans, r5Verifier) } }

    /** The recorded-closure reader #1298 uses at repair; null without the entry store (#1338). */
    val entryClosure: EntryClosure? = entryRepository?.let { entries -> JdbcEntryClosure(entries) { authority.fenceKey(it).bytes() } }

    // ------------------------------------------------------------------ 1. provider-bindings

    fun listProviderBindings(
        caller: BusinessBrowserPrincipal,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<BusinessProviderBindingRow>> =
        readList(caller, PROVIDERS) { registryRepo.listProviderBindings(page(limit), offset.coerceAtLeast(0)) }

    fun getProviderBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> =
        readItem(caller, PROVIDERS, BusinessClientPlans.BINDING_NOT_FOUND) { registryRepo.findProviderBinding(id) }

    fun createProviderBinding(
        caller: BusinessBrowserPrincipal,
        cmd: ProviderBindingCreateCmd,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> {
        if (cmd.audience.isBlank() ||
            cmd.label.isBlank()
        ) {
            return BusinessRegistryErrors.invalid("invalid_binding", "audience and label are required")
        }
        return execute(
            caller,
            PROVIDERS,
            BusinessScope.BUSINESS,
            "provider_binding.create",
            null,
            cmd.idempotencyKey,
            cmd,
            1L,
            CREATED,
        ) { _, locked ->
            clients.createBinding(cmd, locked)
        }
    }

    fun updateProviderBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: ProviderBindingUpdateCmd,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> {
        revisionAndState(cmd.expectedRevision, cmd.state)?.let { return it }
        return execute(
            caller,
            PROVIDERS,
            BusinessScope.BUSINESS,
            "provider_binding.update",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
        ) { _, locked ->
            clients.updateBinding(id, cmd, locked)
        }
    }

    fun revokeProviderBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessProviderBindingRow> {
        revokeInput(cmd)?.let { return it }
        return execute(
            caller,
            PROVIDERS,
            BusinessScope.BUSINESS,
            "provider_binding.revoke",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
        ) { _, locked ->
            clients.revokeBinding(id, cmd, locked)
        }
    }

    // ------------------------------------------------------------------ 2. clients

    fun listClients(
        caller: BusinessBrowserPrincipal,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<ClientProfileView>> =
        readList(caller, CLIENTS) { registryRepo.listClients(page(limit), offset.coerceAtLeast(0)).map(support::clientProfileOf) }

    fun getClient(
        caller: BusinessBrowserPrincipal,
        id: UUID,
    ): RegistryCommandOutcome<ClientProfileView> =
        readItem(caller, CLIENTS, BusinessClientPlans.CLIENT_NOT_FOUND) { registryRepo.findClient(id)?.let(support::clientProfileOf) }

    fun createClient(
        caller: BusinessBrowserPrincipal,
        cmd: ClientCreateCmd,
    ): RegistryCommandOutcome<ClientProfileView> {
        val kind =
            runCatching { BusinessClientKind.fromWire(cmd.kind.trim()) }.getOrNull()
                ?: return BusinessRegistryErrors.invalid("invalid_client_kind", "kind must be browser, native, or confidential")
        val redirects = BusinessClientPlans.trimDistinct(cmd.redirects)
        val audiences = BusinessClientPlans.trimDistinct(cmd.audiences)
        return execute(
            caller,
            CLIENTS,
            BusinessScope.BUSINESS,
            "client.create",
            null,
            cmd.idempotencyKey,
            cmd,
            1L,
            CREATED,
            prepareFresh = {
                support.validateClientProfile(
                    cmd.code.trim(),
                    cmd.displayName.trim(),
                    kind,
                    cmd.browserOrigin?.trim(),
                    redirects,
                    audiences,
                )
            },
        ) { _, locked ->
            clients.createClient(cmd, kind, locked)
        }
    }

    fun updateClient(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: ClientUpdateCmd,
    ): RegistryCommandOutcome<ClientProfileView> {
        revisionAndState(cmd.expectedRevision, cmd.state)?.let { return it }
        return execute(
            caller,
            CLIENTS,
            BusinessScope.BUSINESS,
            "client.update",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
        ) { _, locked ->
            clients.updateClient(id, cmd, locked)
        }
    }

    fun revokeClient(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<ClientProfileView> {
        revokeInput(cmd)?.let { return it }
        return execute(
            caller,
            CLIENTS,
            BusinessScope.BUSINESS,
            "client.revoke",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
        ) { _, locked ->
            clients.revokeClient(id, cmd, locked)
        }
    }

    // ------------------------------------------------------------------ 2a. client entries (#1338)

    /** One page of this client's entry bindings; authorization comes before the client lookup. */
    fun listClientEntries(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cursor: String?,
    ): RegistryCommandOutcome<EntryPage<ClientEntryView>> {
        val plans = entryPlans ?: return BusinessRegistryErrors.unavailable(ENTRY_STORE_UNAVAILABLE)
        return read(caller, CLIENTS, BusinessScope.BUSINESS) {
            when (val decoded = EntryCursors.decode(cursor, EntryCursors.ENTRIES, clientId)) {
                EntryCursors.Decoded.Invalid -> {
                    BusinessRegistryErrors.invalid(INVALID_CURSOR, INVALID_CURSOR)
                }

                else -> {
                    val after = (decoded as? EntryCursors.Decoded.After)?.lastId
                    plans.page(clientId, after)?.let { RegistryCommandOutcome.Applied(it) }
                        ?: BusinessRegistryErrors.notFound(BusinessClientPlans.CLIENT_NOT_FOUND)
                }
            }
        }
    }

    fun bindClientEntry(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: ClientEntryBindCommand,
    ): RegistryCommandOutcome<ClientEntryView> {
        val plans = entryPlans ?: return BusinessRegistryErrors.unavailable(ENTRY_STORE_UNAVAILABLE)
        plans.bindInputRefusal(cmd)?.let { return it }
        return execute(
            caller,
            CLIENTS,
            BusinessScope.BUSINESS,
            KIND_ENTRY_BIND,
            clientId,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedClientRevision,
        ) { context, locked ->
            plans.bind(clientId, cmd, context, locked)
        }
    }

    fun endClientEntry(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: ClientEntryEndCommand,
    ): RegistryCommandOutcome<ClientEntryView> {
        val plans = entryPlans ?: return BusinessRegistryErrors.unavailable(ENTRY_STORE_UNAVAILABLE)
        plans.endInputRefusal(cmd)?.let { return it }
        return execute(
            caller,
            CLIENTS,
            BusinessScope.BUSINESS,
            BusinessEntryPlans.KIND_ENTRY_END,
            clientId,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedClientRevision,
        ) { context, locked ->
            plans.end(clientId, cmd, context, locked)
        }
    }

    // ------------------------------------------------------------------ 3. services & service_keys

    fun listServices(
        caller: BusinessBrowserPrincipal,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<ServiceProfileView>> =
        readList(caller, SERVICES) {
            registryRepo.listServiceMappings(page(limit), offset.coerceAtLeast(0)).map {
                ServiceProfileView(it, registryRepo.listServiceKeys(it.clientId))
            }
        }

    fun getService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
    ): RegistryCommandOutcome<ServiceProfileView> =
        readItem(caller, SERVICES, BusinessServicePlans.SERVICE_NOT_FOUND) {
            services.load(clientId)
        }

    fun createService(
        caller: BusinessBrowserPrincipal,
        cmd: ServiceCreateCmd,
    ): RegistryCommandOutcome<ServiceProfileView> {
        cmd.initialKey?.let(support::validateServiceKeyInput)?.let { return it }
        var keyDigest: String? = null
        return execute(
            caller,
            SERVICES,
            BusinessScope.BUSINESS,
            "service.create",
            null,
            cmd.idempotencyKey,
            cmd,
            1L,
            CREATED,
            prepareFresh = support.prepareManagedKey(cmd.initialKey) { keyDigest = it },
        ) { _, locked ->
            services.create(cmd, locked, keyDigest)
        }
    }

    fun updateService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: ServiceUpdateCmd,
    ): RegistryCommandOutcome<ServiceProfileView> {
        revisionAndState(cmd.expectedRevision, null)?.let { return it }
        cmd.addKey?.let(support::validateServiceKeyInput)?.let { return it }
        var keyDigest: String? = null
        return execute(
            caller,
            SERVICES,
            BusinessScope.BUSINESS,
            "service.update",
            clientId,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
            prepareFresh = support.prepareManagedKey(cmd.addKey) { keyDigest = it },
        ) { _, locked ->
            services.update(clientId, cmd, locked, keyDigest)
        }
    }

    fun revokeService(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<ServiceProfileView> {
        revokeInput(cmd)?.let { return it }
        return execute(
            caller,
            SERVICES,
            BusinessScope.BUSINESS,
            "service.revoke",
            clientId,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
        ) { _, locked ->
            services.revoke(clientId, cmd, locked)
        }
    }

    // ------------------------------------------------------------------ 4. admissions

    fun listAdmissions(
        caller: BusinessBrowserPrincipal,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<BusinessClientAdmissionRow>> =
        readList(caller, PRINCIPALS) { registryRepo.listClientAdmissions(page(limit), offset.coerceAtLeast(0)) }

    fun getAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> =
        readItem(caller, PRINCIPALS, BusinessAdmissionPlans.ADMISSION_NOT_FOUND) { registryRepo.findClientAdmissionById(id) }

    fun createAdmission(
        caller: BusinessBrowserPrincipal,
        cmd: AdmissionCreateCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> {
        if (cmd.audience.isBlank()) return BusinessRegistryErrors.invalid("invalid_audience", "audience is required")
        return execute(
            caller,
            PRINCIPALS,
            BusinessScope.BUSINESS,
            "admission.create",
            null,
            cmd.idempotencyKey,
            cmd,
            1L,
            CREATED,
            authorizeTarget = { targetAccess.admissionSubject(it, cmd.principalId) },
        ) { context, locked ->
            admissions.createAdmission(cmd, context, locked)
        }
    }

    fun updateAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: AdmissionUpdateCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> {
        revisionAndState(cmd.expectedRevision, cmd.status, required = true)?.let { return it }
        return execute(
            caller,
            PRINCIPALS,
            BusinessScope.BUSINESS,
            "admission.update",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
            authorizeTarget = { targetAccess.admission(it, id) },
        ) { context, locked ->
            admissions.updateAdmission(id, cmd, context, locked)
        }
    }

    fun revokeAdmission(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessClientAdmissionRow> {
        revokeInput(cmd)?.let { return it }
        return execute(
            caller,
            PRINCIPALS,
            BusinessScope.BUSINESS,
            "admission.revoke",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
            authorizeTarget = { targetAccess.admission(it, id) },
        ) { _, locked ->
            admissions.revokeAdmission(id, cmd, locked)
        }
    }

    // ------------------------------------------------------------------ 5. tenant-bindings

    /** Only the bindings within the caller's stored scope; the filter is in the query (R2-D7). */
    fun listTenantBindings(
        caller: BusinessBrowserPrincipal,
        admissionId: UUID? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): RegistryCommandOutcome<List<BusinessAdmissionScopeRow>> =
        read(caller, TENANTS, scope = null) { ledger ->
            val (all, tenants) = ledger.coverage()
            RegistryCommandOutcome.Applied(
                registryRepo.listAdmissionScopes(admissionId, all, tenants, page(limit), offset.coerceAtLeast(0)),
            )
        }

    fun getTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> =
        read(caller, TENANTS, scope = null) { ledger ->
            val row = registryRepo.findAdmissionScope(id)?.takeIf { ledger.covers(BusinessAdmissionPlans.scopeOf(it)) }
            row?.let { RegistryCommandOutcome.Applied(it) }
                ?: BusinessRegistryErrors.notFound(BusinessAdmissionPlans.TENANT_BINDING_NOT_FOUND)
        }

    fun createTenantBinding(
        caller: BusinessBrowserPrincipal,
        cmd: TenantBindingCreateCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> {
        val kind =
            runCatching { BusinessScopeKind.fromWire(cmd.scope.trim()) }.getOrNull()
                ?: return BusinessRegistryErrors.invalid("invalid_scope", "scope must be tenant or business")
        if ((kind == BusinessScopeKind.TENANT) != (cmd.tenantId != null)) {
            return BusinessRegistryErrors.invalid("invalid_scope_tenant", "tenant_id is required iff scope is tenant")
        }
        val scope = cmd.tenantId?.let(BusinessScope::tenant) ?: BusinessScope.BUSINESS
        return execute(caller, TENANTS, scope, "tenant_binding.create", null, cmd.idempotencyKey, cmd, 1L, CREATED) { context, locked ->
            admissions.createTenantBinding(cmd, scope, context, locked)
        }
    }

    fun updateTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: TenantBindingUpdateCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> {
        revisionAndState(cmd.expectedRevision, cmd.state, required = true)?.let { return it }
        return execute(
            caller,
            TENANTS,
            null,
            "tenant_binding.update",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
            authorizeTarget = { targetAccess.tenantBinding(it, id) },
        ) { context, locked ->
            admissions.updateTenantBinding(id, cmd, context, locked)
        }
    }

    fun revokeTenantBinding(
        caller: BusinessBrowserPrincipal,
        id: UUID,
        cmd: RevokeByRevisionCmd,
    ): RegistryCommandOutcome<BusinessAdmissionScopeRow> {
        revokeInput(cmd)?.let { return it }
        return execute(
            caller,
            TENANTS,
            null,
            "tenant_binding.revoke",
            id,
            cmd.idempotencyKey,
            cmd,
            cmd.expectedRevision,
            authorizeTarget = { targetAccess.tenantBinding(it, id) },
        ) { _, locked ->
            admissions.revokeTenantBinding(id, cmd, locked)
        }
    }

    // ------------------------------------------------------------------ the one path

    private fun <T> execute(
        caller: BusinessBrowserPrincipal,
        permissionCode: String,
        scope: BusinessScope?,
        kind: String,
        targetId: UUID?,
        idempotencyKey: String?,
        body: Any,
        expectedRevision: Long,
        successStatus: Int = RegistryCommandOutcome.HTTP_OK,
        authorizeTarget: (BusinessRegistryLedger) -> RegistryCommandOutcome.Rejected? = { null },
        prepareFresh: (() -> RegistryCommandOutcome.Rejected?)? = null,
        plan: (BusinessPlanContext, Boolean) -> RegistryPlan<T>,
    ): RegistryCommandOutcome<T> {
        val ledger = BusinessRegistryLedger(installationRepo, access, caller, permissionCode, scope)
        val digest = digester.digest(kind, targetId?.toString(), body)
        val context = BusinessPlanContext(ledger, digest, digester.digest(kind, targetId?.toString(), body, setOf(APPROVAL_FIELD)))
        val command =
            RegistryCommand(
                kind = kind,
                targetId = targetId?.toString(),
                idempotencyKey = idempotencyKey?.trim()?.takeIf { it.isNotEmpty() },
                requestDigest = digest,
                expectedRevision = expectedRevision,
                correlationId = caller.correlationId,
                successStatus = successStatus,
                verifyTarget = { authorizeTarget(ledger) },
            ) { locked -> plan(context, locked) }
        if (prepareFresh != null) {
            engine.storedAnswer(ledger, command)?.let { return it }
            prepareFresh()?.let { return it }
        }
        return engine.run(ledger, command)
    }

    private fun <T> read(
        caller: BusinessBrowserPrincipal,
        permissionCode: String,
        scope: BusinessScope?,
        block: (BusinessRegistryLedger) -> RegistryCommandOutcome<T>,
    ): RegistryCommandOutcome<T> =
        try {
            requireNotNull(
                tx.execute {
                    val ledger = BusinessRegistryLedger(installationRepo, access, caller, permissionCode, scope)
                    ledger.readRefusal() ?: block(ledger)
                },
            )
        } catch (_: DataAccessException) {
            BusinessRegistryErrors.unavailable(PRIMARY_UNAVAILABLE)
        }

    private fun <T> readList(
        caller: BusinessBrowserPrincipal,
        permissionCode: String,
        block: () -> List<T>,
    ): RegistryCommandOutcome<List<T>> = read(caller, permissionCode, BusinessScope.BUSINESS) { RegistryCommandOutcome.Applied(block()) }

    private fun <T> readItem(
        caller: BusinessBrowserPrincipal,
        permissionCode: String,
        notFoundReason: String,
        block: () -> T?,
    ): RegistryCommandOutcome<T> =
        read(caller, permissionCode, BusinessScope.BUSINESS) {
            block()?.let { RegistryCommandOutcome.Applied(it) } ?: BusinessRegistryErrors.notFound(notFoundReason)
        }

    private fun revisionAndState(
        expectedRevision: Long,
        state: String?,
        required: Boolean = false,
    ): RegistryCommandOutcome.Rejected? =
        when {
            expectedRevision < 1L -> {
                BusinessRegistryErrors.invalid("invalid_revision", "expected_revision must be positive")
            }

            (required || state != null) && state !in setOf(ACTIVE, DISABLED) -> {
                BusinessRegistryErrors.invalid("invalid_state", "state must be ACTIVE or DISABLED")
            }

            else -> {
                null
            }
        }

    private fun revokeInput(cmd: RevokeByRevisionCmd): RegistryCommandOutcome.Rejected? =
        if (cmd.expectedRevision < 1L || cmd.reason.isBlank()) {
            BusinessRegistryErrors.invalid("invalid_revoke", "expected_revision and reason required")
        } else {
            null
        }

    private fun page(limit: Int) = limit.coerceIn(1, MAX_PAGE)

    private companion object {
        const val PROVIDERS = BusinessSeedPins.PROVIDERS_CONFIGURE_CODE
        const val CLIENTS = BusinessSeedPins.CLIENTS_MANAGE_CODE
        const val SERVICES = BusinessSeedPins.SERVICES_MANAGE_CODE
        const val PRINCIPALS = BusinessSeedPins.PRINCIPALS_MANAGE_CODE
        const val TENANTS = BusinessSeedPins.TENANTS_MANAGE_CODE
        const val CREATED = RegistryCommandOutcome.HTTP_CREATED

        /** The field an approval's change digest leaves out (R2-D8). */
        const val APPROVAL_FIELD = "approvalId"
        const val PRIMARY_UNAVAILABLE = "primary_unavailable"
        const val ENTRY_STORE_UNAVAILABLE = "entry_store_unavailable"
        const val INVALID_CURSOR = "invalid_cursor"
        const val KIND_ENTRY_BIND = "client_entry.bind"
    }
}
