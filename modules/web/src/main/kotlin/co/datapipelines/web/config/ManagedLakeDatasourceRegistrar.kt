package co.datapipelines.web.config

import co.datapipelines.auth.UserService
import co.datapipelines.datasources.BootstrapDatasourceRegistrar
import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceGrantFence
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.LakeHttpBounds
import co.datapipelines.datasources.MANAGED_DIALECT_KEY
import co.datapipelines.datasources.ManagedLakeSync
import co.datapipelines.lake.LakeBootCheck
import co.datapipelines.lake.LakeProperties
import co.datapipelines.lake.definitions.LakeApplyRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.util.unit.DataSize
import java.time.Duration
import java.util.UUID

/**
 * #818 (dp-lake P5, design record §6 "Relationship to the existing LAKE datasource") — the managed lake IS a LAKE
 * datasource, created at boot when `datapipelines.lake.enabled=true` and RE-SYNCED from configuration at every
 * boot (credential rotation = config change + restart). Unlike the bootstrap file's create-if-absent registrar,
 * this one rewrites a drifted row, because configuration owns it.
 *
 * ## Ordering
 * `@PostConstruct`, like [LakeCatalogStartupCheck]: it runs during singleton creation, after Flyway (the
 * registry's JDBC templates depend on it) and after the lake boot check (the [LakeCatalogStartupCheck]
 * constructor dependency guarantees that bean's `@PostConstruct` already ran). Every `SmartInitializingSingleton`,
 * the bootstrap datasource registration included, runs later, so a bootstrap file naming the lake finds the
 * managed row and skips it as already present. Definition applies run on requests, after the server starts.
 *
 * ## What it writes
 * One row named `lake.name`: dialect LAKE, `dialect.catalog.kind = s3`, `dialect.managed = true`, read-only,
 * the store's region and endpoint as [EgressStoreTarget] derives them (#862: declared always, so the engine dials
 * exactly the authority the boot probe checks and the proxy allowlists), the store's URL style,
 * `memory_limit = reads.memory-limit`, and — when
 * `reads.egress-proxy` is set — `egress_proxy` (#845), which the adapter turns into `SET http_proxy` ahead of the
 * §15a lockdown. Adding or changing that key RESYNCs the row on the next boot. The URL is the anonymous
 * in-memory engine, so the §15a lock on each generation reaches no other pool. The credential is the reader
 * pair, else the writer pair, through the registry's encrypted credential path, never `properties.dialect`.
 * Neither pair set means the instance's credential chain (`CredentialKind.NONE`).
 *
 * Then, every boot: the backfill of registry rows for tables defined while no datasource row existed, and the
 * grant to every workspace (record D3: the lake is server-level). A workspace created through the product is
 * granted in its own creation transaction ([grantTo], #823), so it never exists without the lake; [regrant]
 * repeats the grant on the freshness tick as the REPAIR path (a workspace inserted by SQL, a grant an operator
 * deleted by hand, a grant that predates this registrar). The tick's grant runs over the repository the tick
 * passes in (its statement-bounded one, #818b A) and as the system actor this registrar provisioned at boot, so
 * the tick issues exactly one statement and provisions nothing. Neither path writes an audit row: the server
 * granting its own datasource is not a person's act, and a creation is covered by `auth.workspace.created`.
 *
 * `enabled=false`: nothing is written, and an existing managed row stays where it is (record §6). The managed
 * catalog bean then reports every managed table unavailable (`lake.disabled`).
 */
class ManagedLakeDatasourceRegistrar(
    private val lakeProperties: ObjectProvider<LakeProperties>,
    private val registry: DatasourceRegistry,
    private val grants: DatasourceGrantRepository,
    private val applyRepository: ObjectProvider<LakeApplyRepository>,
    private val userService: UserService,
    /** Held only for ordering: Spring finishes this bean, its boot check included, before constructing the registrar. */
    @Suppress("unused") private val bootCheck: LakeCatalogStartupCheck,
    /** #1349 A2: each missing grant of a Pages member is its own fenced operation; a refusing one waits for a later pass. */
    private val grantFence: DatasourceGrantFence = DatasourceGrantFence.NONE,
) {
    private val log = LoggerFactory.getLogger(ManagedLakeDatasourceRegistrar::class.java)

    /** The system actor [register] provisioned; null until it ran with the lake enabled (then [regrant] does nothing). */
    @Volatile private var systemActor: UUID? = null

    /**
     * #1349 A2: the managed definition write (one write over its owner and every grantee) was refused by a Pages workspace
     * hold or unavailable continuity, so it, its registry backfill and the bulk grant repair wait for a restart after
     * reconciliation. Workspace creation still grants the stored managed definition.
     */
    @Volatile var syncDeferred: Boolean = false
        private set

    /** The Pages member the previous repair pass attempted last; the next pass starts after it (#1349 A2). */
    @Volatile private var memberCursor: UUID? = null

    @PostConstruct
    fun register() {
        val properties = lakeProperties.ifAvailable?.takeIf { it.enabled } ?: return
        // #845 D4: the egress proxy answers, declares the configured max-age and reaches the store, or the boot stops
        // here (lake.boot.egress_proxy) before anything is written.
        ManagedLakeEgressCheck.verify(properties)
        val actor = userService.provisionSystemActor().id
        systemActor = actor
        val desired = desiredDatasource(properties)
        val sync =
            try {
                registry.syncManagedLake(desired, actor)
            } catch (refusal: DatapipelinesException) {
                if (refusal.code !in BootstrapDatasourceRegistrar.Summary.PAGES_REFUSALS) throw refusal
                deferSync(desired.name, refusal.code)
                return
            }
        syncDeferred = false
        when (sync) {
            ManagedLakeSync.NAME_TAKEN -> {
                error(
                    "${NAME_TAKEN.id}: ${NAME_TAKEN.summary} — '${desired.name}' is held by another datasource (live or " +
                        "deleted); rename it, or set datapipelines.lake.name to a free name",
                )
            }

            ManagedLakeSync.CREATED -> {
                log.info(
                    "event=lake.managed_datasource_registered datasource={} credential_kind={} " +
                        "message=\"managed lake datasource created from configuration\"",
                    desired.name,
                    desired.credentialKind.wire,
                )
            }

            ManagedLakeSync.RESYNCED -> {
                log.info(
                    "event=lake.managed_datasource_resynced datasource={} credential_kind={} " +
                        "message=\"managed lake datasource rewritten from configuration; its pools retire\"",
                    desired.name,
                    desired.credentialKind.wire,
                )
            }

            ManagedLakeSync.UNCHANGED -> {
                // Configuration and the stored row agree: nothing to write, nothing to log.
            }
        }
        val backfilled = applyRepository.ifAvailable?.backfillRegistryRows(desired.name, actor) ?: 0
        if (backfilled > 0) {
            log.info(
                "event=lake.managed_registry_backfilled datasource={} rows={} " +
                    "message=\"registry rows written for tables defined before the managed datasource existed\"",
                desired.name,
                backfilled,
            )
        }
        grantEveryWorkspace(desired.name, actor)
    }

    /**
     * #823 (owner ruling 2026-11-07) — the managed lake granted to ONE workspace, as the boot-provisioned system actor,
     * through this registrar's own repository so the INSERT joins the transaction the caller is in (workspace creation's).
     * Idempotent: returns true when a row was created, false when the grant existed, the lake is disabled, or [register]
     * has not provisioned the actor. It takes no datasource name and no actor — the one thing it can grant is the managed
     * lake, and the grantor is the server, never the principal creating the workspace. Not logged: a creation that
     * grants is the norm (`WorkspaceService.create` logs `managed_lake_granted`); the event below reports repairs.
     */
    fun grantTo(workspaceId: UUID): Boolean {
        val properties = lakeProperties.ifAvailable?.takeIf { it.enabled } ?: return false
        val actor = systemActor ?: return false
        return grants.grant(properties.name, workspaceId, actor)
    }

    /**
     * The freshness tick's half (record §10, D3): grant the managed lake to workspaces created since the last
     * pass, through [tickGrants] (the tick's bounded repository), as the boot-provisioned system actor. One
     * INSERT; nothing when the lake is disabled or [register] has not provisioned the actor.
     */
    fun regrant(tickGrants: DatasourceGrantRepository) {
        val properties = lakeProperties.ifAvailable?.takeIf { it.enabled } ?: return
        val actor = systemActor ?: return
        // #1349 A2: the bulk repair waits for the definition sync it depends on; the tick retries grants only.
        if (syncDeferred) return
        grantEveryWorkspace(properties.name, actor, tickGrants)
    }

    /**
     * The repair: planned nonmembers in one bulk statement first, then each Pages member's grant as its own fenced
     * operation (#1349 A2). On the tick ([DatasourceGrantRepository.repairBudget] set) the member loop runs inside what
     * the bulk repair left of the same budget, every member grant nested in that deadline, and a member not reached is
     * deferred to the next pass, which starts after the last member this pass attempted.
     */
    private fun grantEveryWorkspace(
        name: String,
        actor: UUID,
        through: DatasourceGrantRepository = grants,
    ) {
        val started = System.nanoTime()
        var planned: Set<UUID>? = null
        val members = grantFence.members { through.ungranted(name).also { planned = it.toSet() } }
        // Planned nonmembers only, rechecked under their locks; stock (nothing planned) repairs every workspace as before.
        val nonmembers = planned?.minus(members)
        var granted =
            if (nonmembers == null) {
                through.grantToEveryWorkspace(name, actor)
            } else {
                through.grantToEveryWorkspace(name, actor, nonmembers, grantFence::unjoined)
            }
        val deadline = if (members.isEmpty()) null else through.repairBudget?.let { started + it.toNanos() }
        val deferred = mutableMapOf<UUID, String>()
        for (workspaceId in rotated(members)) {
            val remaining = deadline?.let { it - System.nanoTime() }
            if (remaining != null && remaining <= 0) {
                deferred[workspaceId] = DEFERRED_BUDGET
                continue
            }
            memberCursor = workspaceId
            granted += memberGrant(name, actor, workspaceId, through, remaining, deferred)
        }
        logRepair(name, granted, deferred)
    }

    /** One member's fenced grant (1 when it wrote a row); a refusal or a failed statement defers only this workspace. */
    private fun memberGrant(
        name: String,
        actor: UUID,
        workspaceId: UUID,
        through: DatasourceGrantRepository,
        remaining: Long?,
        deferred: MutableMap<UUID, String>,
    ): Int {
        val grant = { grantFence.around(name, workspaceId) { through.grant(name, workspaceId, actor) } }
        return try {
            val created = if (remaining == null) grant() else through.writes.guard.withinOneDeadline(Duration.ofNanos(remaining), grant)
            if (created) 1 else 0
        } catch (refusal: DatapipelinesException) {
            deferred[workspaceId] = refusal.code
            0
        } catch (failure: DataAccessException) {
            // A failed statement of this workspace's own transaction: rolled back, nothing written.
            deferred[workspaceId] = failure.javaClass.simpleName
            0
        }
    }

    /** [members] in identifier order, starting after the member the previous pass attempted last. */
    private fun deferSync(
        name: String,
        code: String,
    ) {
        syncDeferred = true
        log.warn(
            "event=lake.managed_sync_deferred datasource={} code={} " +
                "message=\"managed lake definition write deferred by a Pages workspace refusal; its registry backfill and " +
                "grant repair wait. After reconciliation or recovery of the workspace, restart to rerun the sync\"",
            name,
            code,
        )
    }

    private fun rotated(members: Set<UUID>): List<UUID> {
        val ordered = members.sorted()
        val cursor = memberCursor ?: return ordered
        val (before, after) = ordered.partition { it <= cursor }
        return after + before
    }

    private fun logRepair(
        name: String,
        granted: Int,
        deferred: Map<UUID, String>,
    ) {
        if (deferred.isNotEmpty()) {
            log.warn(
                "event=lake.managed_grant_deferred datasource={} workspaces={} codes={} " +
                    "message=\"managed lake grant deferred for Pages workspaces; the next pass retries\"",
                name,
                deferred.size,
                deferred.values.toSortedSet().joinToString(","),
            )
        }
        if (granted > 0) {
            log.info(
                "event=lake.managed_datasource_granted datasource={} workspaces={} " +
                    "message=\"managed lake granted to workspaces that did not see it\"",
                name,
                granted,
            )
        }
    }

    companion object {
        /** The anonymous in-memory DuckDB engine: every owner instance is its own engine (LakeInstanceOwner). */
        const val MANAGED_JDBC_URL = "jdbc:duckdb::memory:"

        private const val BYTES_PER_MB = 1024L * 1024L

        /** The deferral reason of a member the pass's budget did not reach. */
        private const val DEFERRED_BUDGET = "budget"

        /** The catalogued boot refusal this registrar raises (configuration.md §7). */
        private val NAME_TAKEN = LakeBootCheck.Refusal.DATASOURCE_NAME_TAKEN

        /** The row configuration owns, credential included (plaintext here; the registry encrypts it). */
        internal fun desiredDatasource(properties: LakeProperties): Datasource {
            val storage = properties.storage
            val reader = storage.readerAccessKey.isNotBlank() && storage.readerSecretKey.isNotBlank()
            val (username, secret) =
                when {
                    reader -> storage.readerAccessKey to storage.readerSecretKey
                    storage.hasStaticCredentials -> storage.accessKey to storage.secretKey
                    else -> null to null
                }
            // #862: the secret carries the DERIVED endpoint and the EFFECTIVE region, always — one form covers
            // engine, boot probe and proxy renderer ([EgressStoreTarget], probe A: the engine would resolve a
            // blank endpoint itself to s3.<region>.amazonaws.com; declaring it keeps every consumer on the same
            // authority the proxy allowlists). Blank endpoint ⇒ the regional AWS https form.
            val target =
                EgressStoreTarget.derive(
                    endpoint = storage.endpoint,
                    region = storage.region,
                    bucket = storage.bucket,
                    pathStyle = storage.pathStyle,
                )
            val dialect =
                buildMap<String, Any?> {
                    put("catalog.kind", LakeProperties.KIND_S3)
                    put(MANAGED_DIALECT_KEY, "true")
                    put("region", target.region)
                    put("endpoint", target.duckdbEndpoint)
                    put("url_style", if (storage.pathStyle) "path" else "vhost")
                    put("memory_limit", duckdbSize(properties.reads.memoryLimit))
                    // #845: the egress proxy the adapter points `http_proxy` at; absent when configuration sets none.
                    properties.reads.egressProxy
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let { put(LakeHttpBounds.EGRESS_PROXY_KEY, it) }
                }
            return Datasource(
                name = properties.name,
                displayName = "Managed lake",
                description = "The server's managed lake (datapipelines.lake.*): created and re-synced at boot, not editable.",
                dialect = Dialect.LAKE,
                jdbcUrl = MANAGED_JDBC_URL,
                username = username,
                credentialKind = if (secret == null) CredentialKind.NONE else CredentialKind.PASSWORD,
                secret = secret,
                properties = DatasourceProperties(dialect = dialect),
                isReadonly = true,
                ownerWorkspaceId = null,
            )
        }

        /** A DuckDB `memory_limit` literal the adapter's grammar admits: whole MB when exact, else KB. */
        private fun duckdbSize(size: DataSize): String =
            if (size.toBytes() % BYTES_PER_MB == 0L) "${size.toMegabytes()}MB" else "${size.toKilobytes()}KB"
    }
}
