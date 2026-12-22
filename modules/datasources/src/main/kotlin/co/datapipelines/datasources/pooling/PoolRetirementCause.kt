package co.datapipelines.datasources.pooling

/**
 * Initiating cause for a pool retirement transition (#1022, design record §2 decision 3 and A4).
 *
 * Wire values are a closed vocabulary emitted as `trigger=<wire>` on `event=lake.generation_retired`
 * and optionally carried on peer invalidation messages (`cause`). No free strings, credentials, or
 * raw error text ever enter this value.
 */
enum class PoolRetirementCause(
    val wire: String,
) {
    /** Committed lake display-projection repair (`LakeProjectionRepair` -> `LakeAppendConfiguration`). */
    PROJECTION_REPAIR("projection_repair"),

    /** In-process H2 restricted user authentication failure (SQLState `28000`). */
    RESTRICTED_AUTH_FAILURE("restricted_auth_failure"),

    /** Datasource definition update through the registry save path. */
    POOL_PROPERTY_CHANGE("pool_property_change"),

    /** Datasource soft-deletion through the registry delete path. */
    DATASOURCE_DELETION("datasource_deletion"),

    /** Boot-time managed lake datasource resynchronization from configuration. */
    MANAGED_RESYNC("managed_resync"),

    /** Bootstrap credential resynchronization after stored credential failed and file credential succeeded. */
    CREDENTIAL_RESYNC("credential_resync"),

    /** Reconnect/boot live-row version reconciliation (`reconcilePools`). */
    REGISTRY_RECONCILE("registry_reconcile"),

    /** Foreign peer invalidation received over the Redis pub/sub channel. */
    PEER_INVALIDATION("peer_invalidation"),

    /** Registered lake table mutation (`LakeTableRegistryService`). */
    LAKE_TABLE_REGISTRY_CHANGE("lake_table_registry_change"),

    /** Managed lake freshness tick detected a moved catalog snapshot. */
    CATALOG_FRESHNESS("catalog_freshness"),

    /** Managed lake generation passed `reads.max-generation-age-seconds` (lease or reaper). */
    MAXIMUM_AGE("maximum_age"),

    /** Managed lake reader pin/lease heartbeat was lost. */
    LOST_READER_LEASE("lost_reader_lease"),

    /** Unattributed local retirement call (e.g. legacy one-argument `retirePool(name)`). */
    UNKNOWN("unknown"),
    ;

    companion object {
        private val BY_WIRE: Map<String, PoolRetirementCause> = entries.associateBy { it.wire }

        /** Resolves an exact wire value, or null when missing or unrecognized. */
        fun fromWireOrNull(value: String?): PoolRetirementCause? = value?.let(BY_WIRE::get)
    }
}

/**
 * Non-SAM observer for actual pool retirement transitions (called once per live-map removal,
 * strictly outside the pool map lock).
 *
 * Deliberately a plain `interface` rather than `fun interface` so `ConnectionPoolManager`'s
 * single-lambda `ConnectionPoolManager { ds -> ... }` factory call shape cannot bind to it.
 */
interface PoolRetirementObserver {
    /** Invoked once after [datasourceName]'s live pool left the map for [cause]. */
    fun onRetired(
        datasourceName: String,
        generation: String?,
        cause: PoolRetirementCause,
    )

    companion object {
        val NONE: PoolRetirementObserver =
            object : PoolRetirementObserver {
                override fun onRetired(
                    datasourceName: String,
                    generation: String?,
                    cause: PoolRetirementCause,
                ) = Unit
            }
    }
}
