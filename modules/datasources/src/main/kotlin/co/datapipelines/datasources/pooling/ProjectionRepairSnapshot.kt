package co.datapipelines.datasources.pooling

import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRow
import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.ManagedLakeTable
import co.datapipelines.datasources.MetadataTargetPolicy

/**
 * One consistent read-only metadata snapshot used to decide whether a committed projection repair
 * requires retiring a live managed lake generation (#1022, A4).
 */
class ProjectionRepairSnapshot(
    val row: DatasourceRow?,
    val registeredTables: List<LakeRegisteredTable>,
    val managedTables: List<ManagedLakeTable>,
)

/** Outcome of a bounded snapshot read for projection-repair comparison. */
sealed interface ProjectionRepairReadResult {
    /** A consistent metadata snapshot completed within the caller wait budget. */
    data class Available(
        val snapshot: ProjectionRepairSnapshot,
    ) : ProjectionRepairReadResult

    /** The read could not complete within budget or failed; callers must fall back to mandatory retirement. */
    data class Failed(
        val reason: String,
    ) : ProjectionRepairReadResult
}

/**
 * Bounded read-only provider for [ProjectionRepairSnapshot] (#1022).
 *
 * `datasources` stays Spring-transaction-free and worker-free; the assembling layer (`web`)
 * supplies one lifecycle-owned bounded reader shared by local and peer callbacks.
 */
fun interface ProjectionRepairSnapshotProvider {
    fun read(datasourceName: String): ProjectionRepairReadResult

    companion object {
        /** Mandatory-retirement fallback when no snapshot reader is wired. */
        val UNAVAILABLE: ProjectionRepairSnapshotProvider =
            ProjectionRepairSnapshotProvider { ProjectionRepairReadResult.Failed("unavailable") }
    }
}

/**
 * Immutable build-time comparison baseline captured from the exact [DatasourceRow], registered
 * table list and managed catalog snapshot used to build one live managed lake generation (#1022).
 *
 * Stores no plaintext secret and never decrypts credentials: encrypted credential bytes are cloned
 * on capture and compared by content (including null). Observation-only `lastTest`, `lastError`,
 * and managed display-projection `lake_tables.location` are excluded.
 */
class ProjectionRepairBaseline private constructor(
    val normalizedDatasource: Datasource,
    val username: String?,
    val credentialKind: CredentialKind,
    private val credentialEncrypted: ByteArray?,
    val externalRegistrations: Map<TableKey, ExternalRegistrationSpec>,
    val managedTables: Map<TableKey, ManagedTableComparisonSpec>,
) {
    /** Qualified table key `(namespace, name)`. */
    data class TableKey(
        val namespace: List<String>,
        val name: String,
    )

    /** External `lake_tables` inputs that affect view planning (excluding observation-only `lastError`). */
    data class ExternalRegistrationSpec(
        val format: String,
        val location: String,
        val partitionColumn: String?,
    )

    /** Authoritative managed catalog, lifecycle, disabled-state and planner inputs (excluding `lastError`). */
    data class ManagedTableComparisonSpec(
        val format: String,
        val partitionColumn: String?,
        val metadataLocation: String?,
        val status: String?,
        val deprecationMessage: String?,
        val lakeDisabled: Boolean,
        val unavailableReason: String?,
    )

    /**
     * Returns true ONLY when [snapshot] proves that [generation] already matches the current
     * datasource configuration, credentials, policy allow-check, external registrations, managed
     * catalog snapshot, lifecycle states and disabled-lake mapping.
     *
     * Row timestamp (`DatasourceRow.updatedAt`) is intentionally excluded here and applied separately
     * under the pool map's atomic update on a positive match.
     */
    fun matches(
        generation: ManagedLakeGeneration,
        snapshot: ProjectionRepairSnapshot,
        metadataTargets: MetadataTargetPolicy,
    ): Boolean {
        val row = snapshot.row ?: return false
        val normalized = normalizeDatasource(row)
        return !row.isDeleted &&
            isAllowedTarget(metadataTargets, normalized) &&
            normalized == normalizedDatasource &&
            row.username == username &&
            row.credentialKind == credentialKind &&
            credentialEncrypted.contentEquals(row.credentialEncrypted) &&
            externalRegistrationsOf(snapshot.registeredTables) == externalRegistrations &&
            generation.staleTableCount(snapshot.managedTables) == 0 &&
            managedTablesOf(snapshot.managedTables) == managedTables
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun isAllowedTarget(
        metadataTargets: MetadataTargetPolicy,
        datasource: Datasource,
    ): Boolean =
        try {
            metadataTargets.requireAllowed(datasource)
            true
        } catch (_: RuntimeException) {
            false
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProjectionRepairBaseline) return false
        return normalizedDatasource == other.normalizedDatasource &&
            username == other.username &&
            credentialKind == other.credentialKind &&
            credentialEncrypted.contentEquals(other.credentialEncrypted) &&
            externalRegistrations == other.externalRegistrations &&
            managedTables == other.managedTables
    }

    override fun hashCode(): Int {
        var result = normalizedDatasource.hashCode()
        result = 31 * result + (username?.hashCode() ?: 0)
        result = 31 * result + credentialKind.hashCode()
        result = 31 * result + (credentialEncrypted?.contentHashCode() ?: 0)
        result = 31 * result + externalRegistrations.hashCode()
        result = 31 * result + managedTables.hashCode()
        return result
    }

    /** Never prints encrypted credential bytes. */
    override fun toString(): String =
        "ProjectionRepairBaseline(datasource=${normalizedDatasource.name}, " +
            "credentialKind=${credentialKind.wire}, " +
            "credentialPresent=${credentialEncrypted != null}, " +
            "externalCount=${externalRegistrations.size}, " +
            "managedCount=${managedTables.size})"

    companion object {
        /** Builds an immutable baseline from the exact inputs consumed by a managed pool build. */
        fun fromBuild(
            row: DatasourceRow,
            registeredTables: List<LakeRegisteredTable>,
            managedTables: List<ManagedLakeTable>,
        ): ProjectionRepairBaseline =
            ProjectionRepairBaseline(
                normalizedDatasource = normalizeDatasource(row),
                username = row.username,
                credentialKind = row.credentialKind,
                credentialEncrypted = row.credentialEncrypted?.copyOf(),
                externalRegistrations = externalRegistrationsOf(registeredTables),
                managedTables = managedTablesOf(managedTables),
            )

        private fun normalizeDatasource(row: DatasourceRow): Datasource {
            val projected = row.toDatasource(secret = null)
            return projected.copy(
                secret = null,
                lastTest = null,
                introspectionIncludeSchemas = Datasource.normalizeIncludeSchemas(projected.introspectionIncludeSchemas),
            )
        }

        private fun externalRegistrationsOf(registeredTables: List<LakeRegisteredTable>): Map<TableKey, ExternalRegistrationSpec> =
            registeredTables
                .filter { !it.managed }
                .associate { table ->
                    TableKey(table.namespace.toList(), table.name) to
                        ExternalRegistrationSpec(
                            format = table.format,
                            location = table.location,
                            partitionColumn = table.partitionColumn,
                        )
                }

        private fun managedTablesOf(managedTables: List<ManagedLakeTable>): Map<TableKey, ManagedTableComparisonSpec> =
            managedTables.associate { table ->
                TableKey(table.namespace.toList(), table.name) to
                    ManagedTableComparisonSpec(
                        format = table.format,
                        partitionColumn = table.partitionColumn,
                        metadataLocation = table.metadataLocation,
                        status = table.status,
                        deprecationMessage = table.deprecationMessage,
                        lakeDisabled = table.lakeDisabled,
                        unavailableReason = table.unavailableReason,
                    )
            }
    }
}
