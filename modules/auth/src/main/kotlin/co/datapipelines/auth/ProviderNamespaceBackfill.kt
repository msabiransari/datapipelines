package co.datapipelines.auth

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/**
 * The offline namespace backfill (#1337 A.1 Roles, r3 D2): the migration login writes the namespace row of every provider
 * that has none at its current trust revision, with the same resolver and the same adapter the importer and System
 * provider management use. It runs at start-up after the public migration and the one-time import, before Business V2/V3
 * and the directory reconciliation, with writers excluded. A provider that already has a row keeps it: an initialized
 * registry stays authoritative, and a restart rewrites nothing.
 */
class ProviderNamespaceBackfill(
    private val repository: AuthProviderRepository,
    transactionManager: PlatformTransactionManager,
    private val adapter: ProviderNamespaceAdapter = ProviderNamespaceAdapter.DEFAULT,
    private val clock: () -> Instant = Instant::now,
) {
    private val tx = TransactionTemplate(transactionManager)

    /** Returns the number of namespace rows written; zero when every provider already has one. */
    fun run(): Int =
        requireNotNull(
            tx.execute {
                repository.lockRegistryStateForUpdate()
                repository.findProvidersWithoutNamespace().map(::backfill).size
            },
        )

    private fun backfill(provider: AuthProviderRow): AuthProviderNamespaceRow {
        val pinned = repository.findPinnedMetadata(provider.id, provider.currentVersion)
        val resolution = AuthProviderNamespaceResolver.resolveNamespace(null, provider, adapter.evidenceFor(provider, pinned))
        val row = repository.upsertProviderNamespace(AuthProviderNamespaceResolver.toNamespaceRow(provider, resolution, clock()))
        repository.appendAudit(
            correlationId = UUID.randomUUID(),
            actorUserId = null,
            providerId = provider.id,
            action = ACTION,
            outcome = "ALLOWED",
            reasonCode = "namespace_backfilled",
            beforeRevision = provider.revision,
            afterRevision = provider.revision,
            details = mapOf("namespace_kind" to row.namespaceKind.wire, "namespace_state" to row.state),
        )
        return row
    }

    companion object {
        const val ACTION = "provider.namespace_backfill"
    }
}
