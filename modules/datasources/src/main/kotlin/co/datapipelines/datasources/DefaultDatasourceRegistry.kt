package co.datapipelines.datasources

import co.datapipelines.datasources.crypto.CredentialDecryptionException
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.datasources.pooling.ConnectionPoolManager
import co.datapipelines.datasources.pooling.LakeViewInit
import co.datapipelines.datasources.pooling.ManagedGenerationPins
import co.datapipelines.datasources.pooling.ManagedLakeGeneration
import co.datapipelines.datasources.pooling.PoolCloser
import co.datapipelines.datasources.pooling.PoolLifecycleMetrics
import co.datapipelines.datasources.pooling.PoolRetirementCause
import co.datapipelines.datasources.pooling.PoolRetirementObserver
import co.datapipelines.datasources.pooling.ProjectionRepairBaseline
import co.datapipelines.datasources.pooling.ProjectionRepairReadResult
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider
import co.datapipelines.datasources.pooling.ReapOutcome
import co.datapipelines.datasources.pooling.StaleRetirement
import co.datapipelines.persistence.FailureShape
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariDataSource
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The production [DatasourceRegistry]: validation + encryption + persistence + pooling + the
 * §7.4 audit trail wired together (datasources.md §6).
 *
 * ## Credential handling (§7.4)
 *
 * A password is encrypted with [CredentialEncryptor] on the way in — bound to the datasource
 * name as GCM associated data — and **decrypted exactly once per pool build**, never per lease.
 * The pool manager's factory is the only decrypt point on the hot path: it reloads the row and
 * decrypts inside `computeIfAbsent`, so the plaintext materializes once when a datasource's pool
 * is first built and lives only inside HikariCP for the pool's lifetime. [get]/[list] return
 * datasources with `password = null` — the plaintext never leaves this class except into a pool.
 *
 * Every one of those decryption points writes a [DatasourceAuditEvent] to the injected
 * [DatasourceAuditSink]; nothing is written per lease, because no lease decrypts anything.
 *
 * ## Caching (§6.3)
 *
 * Datasource metadata is served from [DatasourceMetadataCache] and invalidated on every save and
 * delete. The pool-build path deliberately does **not** read the cache: it needs the encrypted
 * credential, which the cache never holds.
 *
 * ## Cross-instance pool invalidation (§5.7, 050/R1, 094)
 *
 * Every save/delete RETIRES the local pool synchronously — out of the map at once, closed when
 * it has drained (§5.2) — and then hands the datasource name to [invalidation] so peer instances
 * retire theirs too; without it, a replica serves a stale pool (old credentials, old URL) until
 * restart (ARCH-AUDIT M3). Local retirement never waits on the channel: this instance's pool is
 * unreachable the moment save returns, and the publisher must not rely on receiving its own
 * message back.
 *
 * [reconcilePools] is the backstop the channel cannot be: a peer that was disconnected when the
 * message went out never receives it, so on boot and on every (re)subscription it compares the
 * `updated_at` its live pools were built from against the rows and retires the stale ones. That
 * is a QUERY, not a queue — no Redis key, no TTL, nothing to expire wrong (094 ruling 3).
 */
@Suppress("TooManyFunctions") // the registry IS the surface; 109 §A's preflight + broken-tables reads pushed it past the ceiling
class DefaultDatasourceRegistry(
    private val repository: DatasourceRepository,
    private val encryptor: CredentialEncryptor,
    private val validator: DatasourceValidator = DatasourceValidator(),
    private val references: DatasourceReferences = DatasourceReferences.NONE,
    private val auditSink: DatasourceAuditSink = DatasourceAuditSink.NONE,
    private val cache: DatasourceMetadataCache = DatasourceMetadataCache(),
    private val invalidation: PoolInvalidationPublisher = PoolInvalidationPublisher.NONE,
    private val lakeTables: LakeTableCatalog = LakeTableCatalog.NONE,
    /**
     * 109 §A — the write seam for per-table view-creation outcomes, recorded from inside the
     * pool build on TRANSITIONS only (the `LakeInstanceInitializer` compares against the state
     * the pool was built with). The assembling layer implements it over
     * `LakeTableRepository.recordViewOutcome`.
     */
    private val lakeViewRecorder: LakeViewOutcomeRecorder = LakeViewOutcomeRecorder.NONE,
    /**
     * The deployment's bundled DuckDB extension directory (089 §D, configuration.md §3.25),
     * bound once from `datapipelines.duckdb.extension-directory` at wiring. Forwarded to every
     * connect path this class builds — the pool factory below AND [probe] — so a bundled,
     * egress-free deployment never issues an `INSTALL`, on a test-connection click either.
     */
    private val duckdbExtensionDirectory: String? = null,
    /**
     * The deployment's operator default `memory_limit` for every LAKE engine build (153,
     * configuration.md §3.25), bound once from `datapipelines.duckdb.memory-limit` at wiring
     * and forwarded to the pool factory, [probe] and [preflightLakeTable] alongside
     * [duckdbExtensionDirectory] — the same three call sites, the same reason: a bundled or
     * memory-tuned deployment must see the identical adapter on a test-connection click and a
     * table pre-flight, not just on the live pool.
     */
    private val duckdbMemoryLimit: String? = null,
    private val poolMetrics: PoolLifecycleMetrics = PoolLifecycleMetrics.NONE,
    private val retireCeiling: Duration = ConnectionPoolManager.DEFAULT_RETIRE_CEILING,
    /** #824 — a retired MANAGED generation's ceiling, forwarded to the pool manager; [retireCeiling] when unset. */
    private val managedRetireCeiling: Duration = retireCeiling,
    /**
     * #204 L4 — the declared file roots, re-checked at EVERY pool build against every
     * `InProcessFile` row. The save-time validator holds the same instance for the same rule
     * (wired beside it in `DomainConfiguration.datasourceRegistry`); this is the second gate:
     * a row saved under a root whose file has since moved, been replaced by an outside symlink,
     * or whose root left the configuration, refuses its next pool build with the SAME catalogued
     * code the update gate throws. Default [DatasourceFileRoots.EMPTY] — an unconfigured
     * deployment refuses every file-backed build, the same fail-closed posture the validator's
     * own default has at registration.
     */
    private val fileRoots: DatasourceFileRoots = DatasourceFileRoots.EMPTY,
    /**
     * #818 (dp-lake P5, record §10) — the managed lake's catalog read. The managed datasource's
     * generations are planned from it: ONE read per build, the generation's whole snapshot (#818b B).
     * The freshness tick passes its own bounded read instead ([refreshManagedGenerations]). The
     * assembling layer implements it over `ManagedLakeTableRepository`.
     *
     * [lakeTables] must then be the registry PROJECTION (`lake_tables` as stored), never a port that
     * itself reads this catalog: the build takes only its external rows, and the executor's broken-view
     * check reads it at CONNECT, where a catalog read would make a catalog outage refuse a node the
     * live generation can serve.
     */
    private val managedLake: ManagedLakeCatalog = ManagedLakeCatalog.NONE,
    /** #818 RULING 4 item 1 — `reads.max-generation-age-seconds`; null when no lake is configured. */
    private val maxGenerationAge: Duration? = null,
    /** #819 — `reads.max-retired-generations` (K), forwarded to the pool manager; null when no lake is configured. */
    private val maxRetiredGenerations: Int? = null,
    /**
     * #818d (record §10 RULING 4 amended, item 6) — who closes a pool the reaper's pass has taken off its retiring
     * queue, forwarded to the pool manager. The assembling layer injects the deadline closer (the `dp-pool-close`
     * threads); the default closes on the caller's thread, this module's tests and a plain library caller.
     */
    private val poolCloser: PoolCloser = PoolCloser.SYNCHRONOUS,
    private val generationPins: ManagedGenerationPins = ManagedGenerationPins.NONE,
    /**
     * #1236 — the rule that no datasource reaches the metadata database or uses its logins (§5.9), re-checked
     * before EVERY connection this registry opens: the pool factory, the probe and the bootstrap resync. The
     * validator holds the same instance for the save-time half; a row can predate the rule or bypass the save.
     */
    private val metadataTargets: MetadataTargetPolicy = MetadataTargetPolicy.NONE,
    private val retirementObserver: PoolRetirementObserver = PoolRetirementObserver.NONE,
) : DatasourceRegistry {
    private val log = org.slf4j.LoggerFactory.getLogger(DefaultDatasourceRegistry::class.java)

    /** #818 — the managed datasource's read rules over [managedLake]. */
    private val managedReads = ManagedLakeReads(managedLake)

    /** #1352 — per-instance deduplicated log state for certification_missing and certification_unreadable. */
    private val certificationEvents = CertificationEventTracker()

    /**
     * Decrypts inside the pool-build factory only (§7.4). `computeIfAbsent` runs this at most
     * once per datasource, so the credential is decrypted once per pool build, not per lease —
     * and the `pool_build` audit event is emitted exactly there, on the same at-most-once path.
     *
     * Row-version bookkeeping (`row.updatedAt`) and the managed build baseline (#1022) are bound
     * directly to the built pool instance inside [ConnectionPoolManager], so publication,
     * projection-repair suppression, reconciliation and retirement share the same per-key atomic
     * map operation.
     */
    private val poolManager =
        ConnectionPoolManager(
            poolFactory = { datasource ->
                val row =
                    requireNotNull(repository.findByName(datasource.name)) {
                        "datasource '${datasource.name}' not found for pool build"
                    }
                metadataTargets.requireAllowed(row.toDatasource())
                audit(DatasourceAuditEvents.POOL_BUILD, datasource.name, DatasourceAuditEvent.SYSTEM_ACTOR)
                val withCredential = row.toDatasource(decryptOrNull(row))
                val builtViews = lakeViewInit(row, withCredential)
                ConnectionPoolManager.buildHikariPool(
                    withCredential,
                    duckdbExtensionDirectory = duckdbExtensionDirectory,
                    duckdbMemoryLimit = duckdbMemoryLimit,
                    lakeViews = builtViews.viewInit,
                    fileRoots = fileRoots,
                    onRestrictedAuthFailure = { retirePool(datasource.name, PoolRetirementCause.RESTRICTED_AUTH_FAILURE) },
                    projectionRepairBaseline = builtViews.baseline,
                    builtRowVersion = row.updatedAt,
                )
            },
            retireCeiling = retireCeiling,
            managedRetireCeiling = managedRetireCeiling,
            maxGenerationAge = maxGenerationAge,
            maxRetiredGenerations = maxRetiredGenerations,
            closer = poolCloser,
            pins = generationPins,
            metrics = poolMetrics,
            retirementObserver = retirementObserver,
        )

    private data class BuiltLakeViews(
        val viewInit: LakeViewInit?,
        val baseline: ProjectionRepairBaseline?,
    )

    /**
     * 109 §A — the pool build's per-table-isolated view init for a LAKE datasource; null for
     * every other dialect and for a tableless registry, where the pool stays byte-identical to
     * the pre-109 build. The recorder callback keys the outcome by the registry's
     * (datasource, namespace, table) triple.
     */
    private fun lakeViewInit(
        row: DatasourceRow,
        datasource: Datasource,
    ): BuiltLakeViews {
        if (datasource.dialect != Dialect.LAKE) return BuiltLakeViews(null, null)
        if (datasource.isManagedLake()) return managedLakeViewInit(row, datasource)
        val tables = lakeTables.registeredTables(datasource.name)
        if (tables.isEmpty()) return BuiltLakeViews(null, null)
        val plan =
            LakeViewStatements.planForTables(
                tables,
                DialectAdapters.forDialect(datasource.dialect),
                // 089 §F: a registered Iceberg table prepends the iceberg extension loads,
                // honoring §D's bundled-directory mode — the adapter's catalog.kind-keyed
                // list cannot see the registry; this seam can.
                duckdbExtensionDirectory,
            )
        refuseAllRefusedRegistry(datasource.name, plan)
        return BuiltLakeViews(
            viewInit =
                LakeViewInit(
                    datasourceName = datasource.name,
                    plan = plan,
                    recorder = { name, namespace, table, error -> lakeViewRecorder.record(name, namespace, table, error) },
                ),
            baseline = null,
        )
    }

    /**
     * #818 (record §10 "One snapshot per generation") — the managed datasource's view init, ALWAYS
     * built, even with no table, because the generation carries the snapshot the age bound and the
     * freshness tick judge, and the §15a filesystem lock. #1022 captures the immutable
     * [ProjectionRepairBaseline] from the exact [row], registered tables and managed catalog list
     * consumed here.
     */
    private fun managedLakeViewInit(
        row: DatasourceRow,
        datasource: Datasource,
    ): BuiltLakeViews {
        val managed = managedReads.read(datasource.name)
        val registered = lakeTables.registeredTables(datasource.name)
        val tables = managedReads.plannerInput(datasource.name, registered, managed)
        val plan = LakeViewStatements.planForTables(tables, DialectAdapters.forDialect(datasource.dialect), duckdbExtensionDirectory)
        return BuiltLakeViews(
            viewInit =
                LakeViewInit(
                    datasourceName = datasource.name,
                    plan = plan,
                    recorder = { name, namespace, table, error -> lakeViewRecorder.record(name, namespace, table, error) },
                    managed = ManagedLakeGeneration(datasource.name, managed),
                ),
            baseline = ProjectionRepairBaseline.fromBuild(row, registered, managed),
        )
    }

    /**
     * 158 (#129) — the refuse-at-the-entry-point half of the all-refused registry: when EVERY
     * registered table was emission-refused, no view and no schema exists and the search-path
     * postlude is empty ([LakeViewStatements.planForTables] emits it only for a healthy
     * namespace), so a built pool would serve nothing and say why nowhere. Instead each refusal
     * is recorded on its registry row (the operator's per-table answer, transition-guarded
     * against the row the plan was built from) and the pool build is refused with the
     * catalogued [DatasourceErrorCodes.LAKE_NO_HEALTHY_TABLES] naming every table and its
     * reason — the same all-tables-down signal the dangling postlude used to deliver as a
     * cryptic engine error on the first physical connection, now actionable and recorded.
     * A PARTIAL refusal still builds: 109 §A's per-table isolation is exactly that case.
     */
    private fun refuseAllRefusedRegistry(
        datasourceName: String,
        plan: LakeViewPlan,
    ) {
        val refused = plan.views.filter { it.sql == null }
        if (refused.size != plan.views.size) return
        refused.forEach { view ->
            if (view.table.lastError != view.emissionError) {
                recordRefusal(datasourceName, view)
            }
        }
        throw DatapipelinesException(
            DatasourceErrorCodes.LAKE_NO_HEALTHY_TABLES,
            "Lake datasource '$datasourceName' cannot build a pool: every registered table was refused " +
                "at the SQL-emission boundary — " +
                refused.joinToString("; ") { "${it.qualifiedName}: ${it.emissionError}" } +
                ". Repair or unregister the named tables; the pool builds when at least one table's view can be emitted.",
            mapOf(
                "datasource" to datasourceName,
                "refused_tables" to refused.map { it.qualifiedName },
            ),
        )
    }

    /** One refusal's bookkeeping write: the recorder is an injected seam — its fault must not mask the refusal itself. */
    @Suppress("TooGenericExceptionCaught")
    private fun recordRefusal(
        datasourceName: String,
        view: LakeViewPlan.View,
    ) {
        try {
            lakeViewRecorder.record(datasourceName, view.table.namespace, view.table.name, view.emissionError)
        } catch (e: RuntimeException) {
            log.warn(
                "event=lake.view_outcome_record_failed datasource={} table={} error={} sql_state={} " +
                    "message=\"the emission refusal could not be recorded; the pool build is refused regardless\"",
                datasourceName,
                view.qualifiedName,
                FailureShape.cause(e),
                FailureShape.sqlState(e),
            )
        }
    }

    /**
     * 109 §A — the registration pre-flight: on a SCRATCH connection built exactly like the
     * pool's (the same adapter init, the same bundled-extension posture), create the candidate
     * table's view and read one row through it. Returns null when the table is readable, else
     * the bounded engine/emission error text the caller surfaces in its refusal — the table is
     * refused BEFORE storing rather than failing every connect after it.
     */
    override fun preflightLakeTable(
        datasource: Datasource,
        table: LakeRegisteredTable,
    ): String? {
        if (datasource.dialect != Dialect.LAKE) return null
        // The caller (the REST/MCP register surface) holds the REDACTED entity — getVisible
        // strips the secret — while the scratch pool must carry exactly the credential the
        // real pool builds with. Re-read the row and decrypt it here, the pool factory's own
        // path; a row that vanished mid-request falls back to the passed entity (NONE-kind
        // lakes have no credential to re-attach, and the engine refusal is the answer either
        // way).
        val withCredential =
            repository.findByName(datasource.name)?.let { it.toDatasource(decryptOrNull(it)) }
                ?: datasource
        return LakeTablePreflight.check(withCredential, table, duckdbExtensionDirectory, duckdbMemoryLimit)
    }

    /** 109 §A — the executor's pre-execution read: the datasource's registered tables whose view creation last FAILED. */
    override fun lakeBrokenTables(datasourceName: String): List<LakeBrokenTable> =
        lakeTables
            .registeredTables(datasourceName)
            .filter { it.lastError != null }
            .map { LakeBrokenTable(it.namespace, it.name, requireNotNull(it.lastError)) }

    override fun list(dialect: Dialect?): List<Datasource> = repository.findAll(dialect).map { it.toDatasource() }

    /** Workspaces design §5.3 — the repository's SQL predicate is the single visibility authority. */
    override fun listVisible(
        dialect: Dialect?,
        workspaceId: UUID,
    ): List<Datasource> = repository.findAllVisible(workspaceId, dialect).map { it.toDatasource() }

    override fun get(name: String): Datasource? = cache.get(name) { repository.findByName(it)?.toDatasource() }

    /**
     * Served from the §6.3 cache like [get] (025 C4, the 022 review's perf note): this is
     * the control plane's hot path — every REST GET and every save-time validation — and
     * was the one registry read going straight to the repository. Keyed (workspaceId,
     * name); misses never cached; invalidated with the name across every workspace.
     */
    override fun getVisible(
        name: String,
        workspaceId: UUID,
    ): Datasource? = cache.getVisible(workspaceId, name) { repository.findVisibleByName(it, workspaceId)?.toDatasource() }

    /**
     * The D10 channel made structural: one direct indexed PK read past the §6.3 cache — the
     * pool-build path bypasses it for the same reason (a state the cache may not have seen
     * yet is the state this question is asking about). Save-time validation's principal-less
     * fallback path reads this (044 F4). Password stays null: no live read ever carries the
     * credential — the flag-only [isReadonlyLive] is the hot-path twin that doesn't even
     * fetch it.
     */
    override fun getLive(name: String): Datasource? = repository.findByName(name)?.toDatasource()

    /**
     * Save-time validation's principal read (044 F4): the live twin of [getVisible] — same
     * repository predicate, no cache in front of it, so a row-level flag flip (either
     * direction) is honored by the next save instead of by the next cache expiry.
     */
    override fun getVisibleLive(
        name: String,
        workspaceId: UUID,
    ): Datasource? = repository.findVisibleByName(name, workspaceId)?.toDatasource()

    /**
     * The executor backstop's read (workspaces §6 layer 2a, 020 F7): one flag-only indexed PK
     * read per write-shaped node — the full-row fetch this replaces decrypted nothing but did
     * carry the credential ciphertext and two `properties_json` parses across the wire per
     * node. The `null`-means-absent mapping is the repository's ([DatasourceRepository.isReadonly]).
     */
    override fun isReadonlyLive(name: String): Boolean? = repository.isReadonly(name)

    override fun exists(name: String): Boolean = repository.exists(name)

    /**
     * The dry-run path — validates exactly what [save] would persist: the NORMALIZED form
     * (R5 F6; save validates the normalized copy, so a validate() that checked the raw
     * caller-supplied input could disagree with save's verdict on the same entity — the
     * asymmetry a dry-run endpoint would surface). Same reason it reads the STORED KIND (087):
     * §3.4's kind-change rule is checked against the row, so a dry run that did not read it
     * would report VALID for an update `save` is about to refuse.
     */
    override fun validate(datasource: Datasource): ValidationResult {
        val existing = repository.findByName(datasource.name)
        return validator.validate(
            datasource.copy(introspectionIncludeSchemas = Datasource.normalizeIncludeSchemas(datasource.introspectionIncludeSchemas)),
            isCreate = existing == null,
            storedKind = existing?.credentialKind,
        )
    }

    /**
     * §3.3: the allowlist's lowercase normalization happens HERE — the single write-path
     * boundary every programmatic save crosses (REST create/update today, any future MCP
     * create tool tomorrow), so no write path can store a mixed-case entry that would
     * silently never match (matching lowercases the reported schema and compares stored
     * entries verbatim). The REST bind still normalizes as defense in depth, but it is no
     * longer load-bearing.
     */
    override fun save(
        datasource: Datasource,
        actor: UUID,
    ): Datasource {
        val toPersist =
            datasource.copy(
                introspectionIncludeSchemas = Datasource.normalizeIncludeSchemas(datasource.introspectionIncludeSchemas),
            )
        // #841 (G0): the read, the validation against it and the write run under the datasource's prerequisite key
        // and its affected workspaces, in one metadata transaction; the pool/cache/peer side effects run after commit.
        return repository.writes.definition(toPersist.name, listOf(toPersist.ownerWorkspaceId)) { persist(toPersist, actor) }
    }

    /** [save]'s body, under the writer guard. */
    private fun persist(
        toPersist: Datasource,
        actor: UUID,
    ): Datasource {
        // ONE read of the live row, answering two questions: is this a create, and what kind does
        // the row currently hold. §3.4's rule that a kind CHANGE needs a secret can only be
        // checked against what is already there, and the previous `exists()` probe answered only
        // the first — so this replaces it rather than joining it.
        val existing = repository.findByName(toPersist.name)
        val isCreate = existing == null
        refuseManagedWrite(toPersist.name, stored = existing?.toDatasource(), incoming = toPersist)
        validator.validate(toPersist, isCreate, existing?.credentialKind).orThrow()
        cache.invalidate(toPersist.name)
        return if (isCreate) {
            // CredentialKind.NONE stores NULL — there is nothing to encrypt, and V13's CHECK
            // makes that the only legal blob for it. Every other kind is required by the
            // validator that just ran, so the requireNotNull is a defect assertion, not a rule.
            val encrypted =
                if (toPersist.credentialKind == CredentialKind.NONE) {
                    null
                } else {
                    encryptor.encrypt(
                        requireNotNull(toPersist.secret) { "credential secret required on create" },
                        toPersist.name,
                    )
                }
            repository.create(toPersist, encrypted, actor).toDatasource()
        } else {
            val encrypted = toPersist.secret?.let { encryptor.encrypt(it, toPersist.name) }
            val row =
                repository.update(toPersist, encrypted)
                    ?: error("datasource '${toPersist.name}' vanished during update")
            // Retire the old pool; it rebuilds lazily on the next lease under the new config
            // (§5.2). Deliberately not eager — a save must not require the database to be
            // reachable (§5.4) — and deliberately not a close: an execution mid-statement
            // against the old row finishes on the connection it already holds (094). The audit
            // event is conditional on a pool having existed: §7.4 audits credential
            // *decryption*, and retiring nothing decrypted nothing (the subsequent lazy build
            // emits its own `pool_build`). #841: after the guarded transaction COMMITS.
            repository.writes.afterCommit {
                if (retirePool(toPersist.name, PoolRetirementCause.POOL_PROPERTY_CHANGE)) {
                    audit(DatasourceAuditEvents.POOL_REBUILD, toPersist.name, actor.toString())
                }
                cache.invalidate(toPersist.name)
                // Cross-instance fan-out (§5.7, 050/R1): AFTER the row write committed
                // and beside the synchronous local eviction above. The publisher's own instance
                // does not act on its own message — local eviction stays THIS synchronous call.
                invalidation.publish(toPersist.name, PoolRetirementCause.POOL_PROPERTY_CHANGE)
            }
            row.toDatasource()
        }
    }

    /**
     * §6.2's in-use guard, over the ANY-VERSION scan (061/T79). The refusal carries one entry
     * per referencing NODE — with the pipeline VERSION whose body holds it — because a
     * reference that lives only in a released v1 is exactly the one the old
     * `current_version`-only join could not see, and the operator's next move is to go and
     * change that node in that version. #873 §F.3 e adds the parameter-set selectors, by the
     * same any-version rule.
     */
    override fun delete(name: String): DeleteResult =
        // #841 (G0): the managed check, the in-use scan and the soft delete under the datasource's prerequisite key
        // and its affected workspaces, in one metadata transaction; the side effects after commit.
        repository.writes.definition(name) {
            refuseManagedWrite(name, stored = repository.findByName(name)?.toDatasource(), incoming = null)
            val referencing = references.referencesTo(name)
            // #873 §F.3 e: a parameter-set selector locks the name too — the same refusal, both families listed.
            val referencingSets = references.parameterSetReferencesTo(name)
            val referencingDashboards = references.dashboardReferencesTo(name)
            if (referencing.isNotEmpty() || referencingSets.isNotEmpty() || referencingDashboards.isNotEmpty()) {
                return@definition DeleteResult(
                    deleted = false,
                    name = name,
                    errorCode = DatasourceErrorCodes.IN_USE,
                    references = referencing,
                    parameterSetReferences = referencingSets,
                    dashboardReferences = referencingDashboards,
                )
            }
            val deleted = repository.softDelete(name)
            if (deleted) {
                repository.writes.afterCommit {
                    retirePool(name, PoolRetirementCause.DATASOURCE_DELETION)
                    cache.invalidate(name)
                    // Same §5.7 contract as update: peers learn the row is gone and drop their pools,
                    // so a soft-deleted datasource stops serving queries on every instance (M3's
                    // soft-delete tail), not just the one that happened to take the DELETE.
                    invalidation.publish(name, PoolRetirementCause.DATASOURCE_DELETION)
                }
            }
            DeleteResult(deleted = deleted, name = name)
        }

    /**
     * #818 (record §6) — the ONE chokepoint below every surface (UI form, REST PUT/POST/DELETE): the
     * managed lake datasource is the server's, re-synced from configuration at every boot, so no
     * caller edits or deletes it, and no caller creates a row that claims to be it. The registrar
     * writes through [syncManagedLake], which never passes here.
     */
    private fun refuseManagedWrite(
        name: String,
        stored: Datasource?,
        incoming: Datasource?,
    ) {
        if (stored?.isManagedLake() != true && incoming?.isManagedLake() != true) return
        throw DatapipelinesException(
            DatasourceErrorCodes.MANAGED,
            "Datasource '$name' is the managed lake: the server owns it and re-creates it from its lake " +
                "configuration at every start, so it can't be edited or deleted here.",
            mapOf("datasource" to name),
        )
    }

    /**
     * #818 A1 — the registrar's privileged write: create the managed row, or re-sync it to
     * [datasource] (the configuration), or report that a row which is NOT the managed one holds the
     * name. Validated like every save (the adapter's own rules); never passes [refuseManagedWrite].
     *
     * Unlike `BootstrapDatasourceRegistrar.register` (create-if-absent, never update), this OVERWRITES
     * a managed row that drifted, because configuration is the managed row's only source. The stored
     * secret is compared decrypted, as the bootstrap credential resync compares it ([decryptStored]),
     * so an unchanged boot writes nothing and bumps no `updated_at`. A change retires the local pool
     * and publishes to peers, the three steps every save runs.
     */
    override fun syncManagedLake(
        datasource: Datasource,
        actor: UUID,
    ): ManagedLakeSync {
        require(datasource.isManagedLake()) { "syncManagedLake writes only the managed lake datasource" }
        val existing = repository.findByName(datasource.name)
        return when {
            existing == null -> createManagedLake(datasource, actor)
            !existing.toDatasource().isManagedLake() -> ManagedLakeSync.NAME_TAKEN
            isInSync(existing, datasource) -> ManagedLakeSync.UNCHANGED
            else -> resyncManagedLake(datasource, existing.credentialKind)
        }
    }

    /** Whether the stored managed row already carries everything [desired] configures, its decrypted secret included. */
    private fun isInSync(
        stored: DatasourceRow,
        desired: Datasource,
    ): Boolean = ManagedLakeReads.sameManagedShape(stored.toDatasource(), desired) && decryptStored(stored) == desired.secret

    /** [syncManagedLake]'s create branch: a name held by a soft-deleted row is taken, and a peer's concurrent insert is re-judged. */
    private fun createManagedLake(
        datasource: Datasource,
        actor: UUID,
    ): ManagedLakeSync {
        val name = datasource.name
        if (repository.existsIncludingDeleted(name)) return ManagedLakeSync.NAME_TAKEN
        validator.validate(datasource, isCreate = true, storedKind = null).orThrow()
        val encrypted = datasource.secret?.let { encryptor.encrypt(it, name) }
        try {
            repository.create(datasource, encrypted, actor)
        } catch (e: DatapipelinesException) {
            // A peer booting at the same instant won the insert: re-judge its row.
            if (e.code != DatasourceErrorCodes.DUPLICATE_NAME) throw e
            return if (repository.findByName(name)?.toDatasource()?.isManagedLake() == true) {
                ManagedLakeSync.UNCHANGED
            } else {
                ManagedLakeSync.NAME_TAKEN
            }
        }
        cache.invalidate(name)
        return ManagedLakeSync.CREATED
    }

    /** [syncManagedLake]'s drift branch: the row is rewritten from configuration, and its pool retires here and on peers. */
    private fun resyncManagedLake(
        datasource: Datasource,
        storedKind: CredentialKind,
    ): ManagedLakeSync {
        val name = datasource.name
        validator.validate(datasource, isCreate = false, storedKind = storedKind).orThrow()
        repository.update(datasource, datasource.secret?.let { encryptor.encrypt(it, name) })
            ?: error("datasource '$name' vanished during the managed re-sync")
        if (retirePool(name, PoolRetirementCause.MANAGED_RESYNC)) {
            audit(DatasourceAuditEvents.POOL_REBUILD, name, DatasourceAuditEvent.SYSTEM_ACTOR)
        }
        cache.invalidate(name)
        invalidation.publish(name, PoolRetirementCause.MANAGED_RESYNC)
        return ManagedLakeSync.RESYNCED
    }

    /**
     * #818 RULING 4 item 2 — the freshness tick's body: for each live MANAGED generation, one read of
     * [catalog] compared with the snapshot the generation was built from; a stale generation is retired
     * (`lake.generation_stale`), and the next lease builds from the catalog. Never touches any other
     * pool. A failed read, a statement cancelled at the caller's bound included (`sql_state=57014`),
     * retires nothing: the live generation serves until its age bound. #819 D3: neither does a stale generation
     * while the retired generations still holding their engine are at `reads.max-retired-generations`
     * (`lake.freshness_tick_capped`, WARN); the live generation serves until its age bound.
     *
     * @return how many generations were retired.
     */
    @Suppress("TooGenericExceptionCaught") // a failed read is logged and skipped; the age bound still holds
    override fun refreshManagedGenerations(catalog: ManagedLakeCatalog): Int {
        var retired = 0
        poolManager.liveManagedGenerations().forEach { (name, pool) ->
            val generation = pool.managedGeneration ?: return@forEach
            val current =
                try {
                    catalog.managedTables(name)
                } catch (e: RuntimeException) {
                    log.warn(
                        "event=lake.freshness_read_failed datasource={} sql_state={} error=\"{}\" " +
                            "message=\"freshness tick skipped; the live generation serves until its age bound\"",
                        name,
                        FailureShape.sqlState(e),
                        deepestThrowableMessage(e).take(MAX_LOGGED_CAUSE_CHARS),
                    )
                    return@forEach
                }
            val stale = generation.staleTableCount(current)
            if (stale == 0) return@forEach
            when (poolManager.retireStaleGeneration(name, pool, stale)) {
                StaleRetirement.Retired -> {
                    retired++
                    log.info(
                        "event=lake.generation_stale datasource={} tables_stale={} " +
                            "message=\"managed lake generation retired: the catalog moved since it was built\"",
                        name,
                        stale,
                    )
                }

                // #819 D3: at the retired-generation cap the tick waits; the manager logged the WARN and counted it.
                StaleRetirement.NotLive, is StaleRetirement.Capped -> {}
            }
        }
        return retired
    }

    /** #818 — the instant [name]'s live pool was built, or null when none is live (the age bound's input; P8). */
    override fun generationBuiltAt(name: String): Instant? = poolManager.generationBuiltAt(name)

    /** #818 — the snapshot [name]'s live managed generation was built from, or null (the tick's input; P8). */
    override fun liveManagedGeneration(name: String): ManagedLakeGeneration? = poolManager.liveManagedGenerations()[name]?.managedGeneration

    /** Legacy unattributed local retirement — attributes `unknown` (#1022). */
    override fun retirePool(name: String): Boolean = retirePool(name, PoolRetirementCause.UNKNOWN)

    /** Cause-aware pool retirement (#1022). */
    override fun retirePool(
        name: String,
        cause: PoolRetirementCause,
    ): Boolean = poolManager.retire(name, cause)

    /**
     * #1022 (A4) — compares a live managed generation against a fresh consistent metadata snapshot
     * outside the pool map lock and applies the decision atomically against the exact observed
     * pool instance and recorded row version. Zero comparison SQL is issued when no live managed
     * generation exists.
     */
    override fun retirePoolAfterProjectionRepair(
        name: String,
        snapshotProvider: ProjectionRepairSnapshotProvider,
        cause: PoolRetirementCause,
    ): Boolean {
        val observed = poolManager.observeLivePool(name) ?: return false
        val generation = observed.pool.managedGeneration ?: return poolManager.retire(name, cause)
        val baseline = observed.pool.projectionRepairBaseline
        val observedVersion = observed.rowVersion
        val verifiedUpdatedAt =
            if (baseline != null && observedVersion != null) {
                verifySnapshotUpdatedAt(name, generation, baseline, snapshotProvider)
            } else {
                null
            }
        return if (verifiedUpdatedAt != null && observedVersion != null) {
            poolManager.suppressProjectionRepair(name, observed.pool, observedVersion, verifiedUpdatedAt)
            false
        } else {
            poolManager.retireIfUnchanged(name, observed.pool, observedVersion, cause)
        }
    }

    private fun verifySnapshotUpdatedAt(
        name: String,
        generation: ManagedLakeGeneration,
        baseline: ProjectionRepairBaseline,
        snapshotProvider: ProjectionRepairSnapshotProvider,
    ): Instant? =
        when (val result = snapshotProvider.read(name)) {
            is ProjectionRepairReadResult.Available -> {
                result.snapshot
                    .takeIf { baseline.matches(generation, it, metadataTargets) }
                    ?.row
                    ?.updatedAt
            }

            is ProjectionRepairReadResult.Failed -> {
                null
            }
        }

    /** The assembling layer's scheduled tick (§5.2): close what has drained, and what is over its ceiling. */
    override fun reapRetiredPools(): ReapOutcome = poolManager.reapRetiring()

    /**
     * §5.7's reconcile — run on boot and on every (re)subscription to the invalidation channel.
     *
     * Observes each live pool's identity and recorded row version first, reads `liveRowVersions()`,
     * and retires only when the pool is still that exact live instance at that exact version
     * (#1022), so a stale reconcile observation cannot evict a replacement or a newer verified
     * generation.
     *
     * @return how many pools were retired.
     */
    override fun reconcilePools(): Int {
        val observed = poolManager.observeLivePools()
        if (observed.isEmpty()) return 0
        val liveVersions = repository.liveRowVersions()
        var retired = 0
        observed.forEach { entry ->
            val builtFrom = entry.rowVersion ?: return@forEach
            val current = liveVersions[entry.name]
            if (current != builtFrom &&
                poolManager.retireIfUnchanged(entry.name, entry.pool, builtFrom, PoolRetirementCause.REGISTRY_RECONCILE)
            ) {
                retired++
                log.info(
                    "event=datasource.pool_reconciled datasource={} reason=\"{}\" " +
                        "message=\"a pool built from a row this instance never saw change was retired\"",
                    entry.name,
                    if (current == null) "row deleted" else "row updated",
                )
            }
        }
        return retired
    }

    override fun poolFor(datasource: Datasource): ConnectionPool = poolManager.poolFor(datasource)

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    override fun resolveCertifiedPool(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        metadataTimeoutSeconds: Int?,
    ): CertifiedPoolOutcome = resolveCertifiedPoolInternal(name, workspaceId, expectedIncarnationId, metadataTimeoutSeconds) { true }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun resolveCertifiedPoolInternal(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        metadataTimeoutSeconds: Int?,
        beforeColdBuild: () -> Boolean,
    ): CertifiedPoolOutcome {
        val qualified =
            try {
                repository.findCertifiedVisibleByIncarnation(name, workspaceId, expectedIncarnationId, metadataTimeoutSeconds)
            } catch (e: RuntimeException) {
                log.debug("Certified source lookup failed for '{}': {}", sanitizeLogicalName(name), e.javaClass.simpleName)
                certificationEvents.recordUnreadable(name)
                return CertifiedPoolOutcome.AuthorityUnavailable
            }
        if (qualified == null) {
            certificationEvents.recordReadable()
            return CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.STALE_OR_MISSING_SOURCE)
        }
        if (!qualified.certified) {
            certificationEvents.recordMissing(name, qualified.incarnationId, qualified.generation)
            return CertifiedPoolOutcome.AuthorityLost(AuthorityLossReason.CERTIFICATION_MISSING)
        }
        certificationEvents.recordCertified(qualified.incarnationId, qualified.generation)
        val built =
            poolManager.poolForIdentity(name, qualified.incarnationId, qualified.generation) {
                if (!beforeColdBuild()) throw AdmissionLostBeforeBuild()
                buildPoolFromQualifiedRow(qualified)
            }
        if (built.retiredSuperseded) {
            audit(DatasourceAuditEvents.POOL_REBUILD, name, DatasourceAuditEvent.SYSTEM_ACTOR)
        }
        return CertifiedPoolOutcome.Admitted(qualified.row.toDatasource(), built.pool, qualified.incarnationId, qualified.generation)
    }

    @Suppress("LongParameterList", "ReturnCount")
    override fun acquireCertifiedConnection(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        deadlineNanos: Long,
        admitted: () -> Boolean,
        cancelled: () -> Boolean,
        nanoClock: () -> Long,
    ): CertifiedLeaseOutcome {
        repeat(MAX_RETIREMENT_RETRIES) {
            if (cancelled()) return CertifiedLeaseOutcome.Cancelled
            val remainingNanos = deadlineNanos - nanoClock()
            if (remainingNanos <= 0L) return CertifiedLeaseOutcome.DeadlineExpired
            if (!admitted()) return CertifiedLeaseOutcome.AdmissionLost
            val timeoutSec = ceilSeconds(remainingNanos)
            val resolved =
                try {
                    when (
                        val outcome =
                            resolveCertifiedPoolInternal(name, workspaceId, expectedIncarnationId, timeoutSec) {
                                !cancelled() && deadlineNanos - nanoClock() > 0L && admitted()
                            }
                    ) {
                        is CertifiedPoolOutcome.Admitted -> outcome
                        is CertifiedPoolOutcome.AuthorityLost -> return CertifiedLeaseOutcome.AuthorityLost(outcome.reason)
                        CertifiedPoolOutcome.AuthorityUnavailable -> return CertifiedLeaseOutcome.AuthorityUnavailable
                    }
                } catch (_: AdmissionLostBeforeBuild) {
                    return when {
                        cancelled() -> CertifiedLeaseOutcome.Cancelled
                        deadlineNanos - nanoClock() <= 0L -> CertifiedLeaseOutcome.DeadlineExpired
                        else -> CertifiedLeaseOutcome.AdmissionLost
                    }
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    return when {
                        cancelled() -> CertifiedLeaseOutcome.Cancelled
                        deadlineNanos - nanoClock() <= 0L -> CertifiedLeaseOutcome.DeadlineExpired
                        !admitted() -> CertifiedLeaseOutcome.AdmissionLost
                        else -> CertifiedLeaseOutcome.BindingLocalTemporary(e)
                    }
                }
            if (cancelled()) return CertifiedLeaseOutcome.Cancelled
            if (deadlineNanos - nanoClock() <= 0L) return CertifiedLeaseOutcome.DeadlineExpired
            if (!admitted()) return CertifiedLeaseOutcome.AdmissionLost
            if (resolved.pool.isRetired) return@repeat
            val leased =
                CertifiedConnectionAcquisition.acquire(
                    datasource = resolved.datasource,
                    pool = resolved.pool,
                    incarnationId = resolved.incarnationId,
                    generation = resolved.generation,
                    deadlineNanos = deadlineNanos,
                    cancelled = cancelled,
                    nanoClock = nanoClock,
                )
            if (leased is CertifiedLeaseOutcome.BindingLocalTemporary &&
                (resolved.pool.isRetired || CertifiedConnectionAcquisition.isClosedPoolError(leased.cause))
            ) {
                return@repeat
            }
            return leased
        }
        return CertifiedLeaseOutcome.DeadlineExpired
    }

    @Suppress("TooGenericExceptionCaught")
    override fun checkCertifiedSources(
        workspaceId: UUID,
        sources: Collection<ExpectedDatasourceIncarnation>,
        timeoutSeconds: Int?,
    ): ScopedCertificationBatchResult {
        val distinct = sources.distinct()
        if (distinct.isEmpty()) return ScopedCertificationBatchResult.Resolved(emptyMap())
        val liveRows =
            try {
                repository.findLiveCertificationsVisible(workspaceId, distinct.map { it.name }, timeoutSeconds)
            } catch (e: RuntimeException) {
                log.debug("Scoped certification batch lookup failed: {}", e.javaClass.simpleName)
                val label = distinct.minByOrNull { it.name }?.name ?: "register"
                certificationEvents.recordUnreadable(label)
                return ScopedCertificationBatchResult.RegisterUnavailable
            }
        certificationEvents.recordReadable()
        val byName = liveRows.associateBy { it.name }
        val result = linkedMapOf<ExpectedDatasourceIncarnation, ScopedCertificationStatus>()
        for (expected in distinct) {
            val row = byName[expected.name]
            result[expected] =
                when {
                    row == null || row.incarnationId != expected.incarnationId -> {
                        ScopedCertificationStatus.SOURCE_STALE
                    }

                    row.certified -> {
                        certificationEvents.recordCertified(row.incarnationId, row.generation)
                        ScopedCertificationStatus.CERTIFIED
                    }

                    else -> {
                        certificationEvents.recordMissing(expected.name, row.incarnationId, row.generation)
                        ScopedCertificationStatus.CERTIFICATION_MISSING
                    }
                }
        }
        return ScopedCertificationBatchResult.Resolved(result)
    }

    private fun buildPoolFromQualifiedRow(qualified: QualifiedDatasourceRow): ConnectionPool {
        val row = qualified.row
        metadataTargets.requireAllowed(row.toDatasource())
        audit(DatasourceAuditEvents.POOL_BUILD, row.name, DatasourceAuditEvent.SYSTEM_ACTOR)
        val withCredential = row.toDatasource(decryptOrNull(row))
        val builtViews = lakeViewInit(row, withCredential)
        return ConnectionPoolManager.buildHikariPool(
            withCredential,
            duckdbExtensionDirectory = duckdbExtensionDirectory,
            duckdbMemoryLimit = duckdbMemoryLimit,
            lakeViews = builtViews.viewInit,
            fileRoots = fileRoots,
            onRestrictedAuthFailure = { retirePool(row.name, PoolRetirementCause.RESTRICTED_AUTH_FAILURE) },
            projectionRepairBaseline = builtViews.baseline,
            builtRowVersion = row.updatedAt,
            builtIncarnationId = qualified.incarnationId,
            builtGeneration = qualified.generation,
        )
    }

    private fun ceilSeconds(nanos: Long): Int = ((nanos + NANOS_PER_SECOND - 1L) / NANOS_PER_SECOND).coerceAtLeast(1L).toInt()

    /**
     * The §8.1 probe — and, since 061/T84, the write that makes its outcome VISIBLE without
     * an execution (§8.1B): the result is recorded on the row before it is returned, so the
     * datasources list can say "auth failed since 2026-08-30" instead of nothing at all. The
     * write touches the three `last_test_*` columns only and leaves `updated_at` alone
     * ([DatasourceRepository.recordTestOutcome]); the §6.3 cache is invalidated so the next
     * read serves the fresh badge rather than a minute-old one.
     */
    override fun testConnection(name: String): TestResult? {
        val row = repository.findByName(name) ?: return null
        // #1236: refused before the credential is even read — an explicit outcome, never a failed TestResult.
        metadataTargets.requireAllowed(row.toDatasource())
        val datasource = row.toDatasource(decryptOrNull(row))
        audit(DatasourceAuditEvents.CONNECTION_TEST, name, DatasourceAuditEvent.SYSTEM_ACTOR)
        return probe(datasource).also { record(name, it) }
    }

    /**
     * §8A.3 rule 3 (061/T84) — the bootstrap credential reconcile, decided by CONNECTING.
     *
     * Lives here because this is where the encryptor is: comparing the file's credential with
     * the stored one needs the decrypt, and writing the resynced one needs the encrypt. The
     * probe is [probe] — the SAME one [testConnection] runs, not a second one — and every
     * branch that probes records its outcome, so the screen tells the truth afterwards either
     * way.
     *
     * A soft-deleted row answers [CredentialResync.NO_LIVE_ROW] and is not touched: rule 1
     * says a deleted datasource never resurrects, and `findByName` filters `is_deleted` for
     * exactly that reason.
     */
    override fun resyncBootstrapCredential(
        name: String,
        fileCredential: String,
    ): CredentialResync {
        // Three guards, then the decision. The guards are the cases where NOTHING is probed —
        // no live row, an unreadable ciphertext, or credentials that already agree — and
        // separating them from [decideByProbing] is what keeps "rule 3 fires only on a
        // difference" readable as one line rather than inferred from control flow.
        val row = repository.findByName(name) ?: return CredentialResync.NO_LIVE_ROW
        // #818: the managed row's credential comes from configuration only; this write would bypass refuseManagedWrite.
        if (row.toDatasource().isManagedLake()) return CredentialResync.MANAGED_ROW
        if (metadataTargets.refusalFor(row.toDatasource()) != null) return CredentialResync.METADATA_TARGET_FORBIDDEN
        val stored = decryptStored(row)
        // The CREDENTIAL_MATCHES gate keeps rule 3 free on a healthy boot: equal credentials mean
        // there is no desync to diagnose, and probing every bootstrap datasource on every restart
        // to rediscover that would be a cost with no question behind it.
        return when (stored) {
            null -> CredentialResync.STORED_UNREADABLE
            fileCredential -> CredentialResync.CREDENTIAL_MATCHES
            else -> decideByProbing(row, stored, fileCredential)
        }
    }

    override fun metadataTargetConflicts(): List<MetadataTargetConflict> =
        repository.findAll(Dialect.POSTGRES).mapNotNull { row ->
            metadataTargets.refusalFor(row.toDatasource())?.let { MetadataTargetConflict(row.name.safeForDiagnostics(), it) }
        }

    /**
     * The stored plaintext, or **null when the ciphertext cannot be read at all** — a wrong
     * master key, a row restored from another deployment, corruption.
     *
     * Null is not a login failure and must never be treated as one: the remedies differ (fix
     * `datapipelines.db.encryption-key`, not the database role's password), and overwriting an
     * unreadable credential would paper over a key problem every other datasource shares.
     * Startup must not die on it either — the app has to boot for the key to be fixable.
     */
    private fun decryptStored(row: DatasourceRow): String? =
        try {
            // A NONE row has no ciphertext at all — a different fact from "unreadable", but the
            // caller's next move is the same: rule 3 has nothing to reconcile either way.
            row.credentialEncrypted?.let { encryptor.decrypt(it, row.name) }
        } catch (e: CredentialDecryptionException) {
            log.debug("bootstrap credential for {} could not be decrypted", row.name, e)
            null
        }

    /**
     * Rule 3's actual decision, once the two credentials are known to differ: probe the STORED
     * one, and only if it fails probe the FILE's. Every branch records its outcome (§8.1B), so
     * the screen tells the truth whichever way this goes.
     */
    private fun decideByProbing(
        row: DatasourceRow,
        stored: String,
        fileCredential: String,
    ): CredentialResync {
        val name = row.name
        audit(DatasourceAuditEvents.CONNECTION_TEST, name, DatasourceAuditEvent.SYSTEM_ACTOR)
        val storedProbe = probe(row.toDatasource(stored))
        if (storedProbe.connected) {
            // Rule 1 wins: the operator's value works, so the row keeps it and only the
            // observation is written.
            record(name, storedProbe)
            return CredentialResync.STORED_WORKS
        }
        val fileProbe = probe(row.toDatasource(fileCredential))
        if (!fileProbe.connected) {
            // Nothing to resync TO. The stored probe's failure is what the row's credential
            // actually does, so that is the outcome the screen should show.
            record(name, storedProbe)
            return CredentialResync.BOTH_FAILED
        }
        repository.updateCredential(name, encryptor.encrypt(fileCredential, name))
        record(name, fileProbe)
        // The credential changed: the same three-step every save does (§5.2/§5.7) — drain the
        // local pool, drop the cached row, tell the peers. A pool built during startup from
        // the OLD ciphertext would otherwise outlive the fix.
        if (retirePool(name, PoolRetirementCause.CREDENTIAL_RESYNC)) {
            audit(DatasourceAuditEvents.POOL_REBUILD, name, DatasourceAuditEvent.SYSTEM_ACTOR)
        }
        cache.invalidate(name)
        invalidation.publish(name, PoolRetirementCause.CREDENTIAL_RESYNC)
        return CredentialResync.RESYNCED
    }

    /**
     * Persists a probe's outcome (§8.1B) and drops the cached row so the next read sees it.
     * Silent when the row vanished between probe and write — a datasource deleted mid-probe
     * has no outcome to carry, and a test must not resurrect a deleted row's columns.
     */
    private fun record(
        name: String,
        result: TestResult,
    ) {
        if (repository.recordTestOutcome(name, DatasourceTestOutcome.of(result))) {
            cache.invalidate(name)
        }
    }

    /** Closes every pool (application shutdown). */
    fun shutdown() = poolManager.close()

    /**
     * The row's plaintext credential, or null when it has none ([CredentialKind.NONE], V13).
     *
     * The null is the CREDENTIAL, not a failure: `buildHikariConfig` sets no username and no
     * password for that kind, and the DS-SEC-10 "never build a pool on a silently-empty
     * credential" guard applies to every other kind unchanged.
     */
    private fun decryptOrNull(row: DatasourceRow): String? = row.credentialEncrypted?.let { encryptor.decrypt(it, row.name) }

    private fun audit(
        event: String,
        datasourceName: String,
        actor: String,
    ) = auditSink.record(
        DatasourceAuditEvent(
            timestamp = Instant.now(),
            datasourceName = datasourceName,
            event = event,
            actor = actor,
        ),
    )

    /**
     * A throwaway single-connection probe (§8.1). `initializationFailTimeout = -1` so an
     * unreachable host fails at the lease (returned as data) rather than at construction, and a
     * bounded `connectionTimeout` so the probe cannot hang. **Never throws** — failure is a
     * `connected = false` [TestResult] with a redaction-scrubbed message (no password, no
     * credential-bearing URL).
     *
     * Both exception families are caught on purpose (DS-SEC-6): a driver reports connection
     * failure as an [SQLException], but `HikariDataSource` construction and
     * `PoolInitializationException` are **RuntimeExceptions**, and a missing driver class or a
     * driver that rejects a property at parse time arrives that way. Catching only `SQLException`
     * would let those escape a method whose contract — and §8.1's failure-as-data rule — say it
     * never throws. `Error` is deliberately not caught.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun probe(datasource: Datasource): TestResult =
        try {
            val adapter = DialectAdapters.forDialect(datasource.dialect, duckdbExtensionDirectory, duckdbMemoryLimit)
            val config =
                adapter.buildHikariConfig(datasource).apply {
                    maximumPoolSize = 1
                    connectionTimeout = PROBE_CONNECTION_TIMEOUT_MS
                    initializationFailTimeout = -1
                    poolName = "ds-test-${datasource.name}"
                }
            HikariDataSource(config).use { pool ->
                val startedAt = System.nanoTime()
                pool.connection.use { connection ->
                    val version = connection.metaData.databaseProductVersion
                    // 109 §B — for LAKE, the metadata read is not proof: an in-memory DuckDB
                    // reports its version with no S3 round-trip at all, so a bucket policy that
                    // allows object GETs but denies LIST (the T176 shape) probed `connected`.
                    // The lake probe must LIST the registered root — see [assertLakeListing].
                    assertLakeProbeListing(datasource, connection)
                    val latencyMs = (System.nanoTime() - startedAt) / NANOS_PER_MILLI
                    TestResult(connected = true, testedAt = Instant.now(), latencyMs = latencyMs, serverVersion = version)
                }
            }
        } catch (e: SQLException) {
            failedProbe(e, datasource)
        } catch (e: RuntimeException) {
            failedProbe(e, datasource)
        }

    /** 109 §B — the LAKE-only half of the probe: LIST the registered root, when there is one. */
    private fun assertLakeProbeListing(
        datasource: Datasource,
        connection: java.sql.Connection,
    ) {
        if (datasource.dialect != Dialect.LAKE) return
        val root = lakeListingRoot(datasource) ?: return
        assertLakeListing(connection, root)
    }

    /**
     * 109 §B — the root the LAKE probe LISTS, or null when there is nothing globbable to list.
     * Declared `file://` catalog.ref wins (the mirror deployment's declared root); otherwise the
     * longest common DIRECTORY prefix of the registered tables' locations (the demo's tables all
     * sit under `…/lake/v1/`, and that shared root is what `s3:ListBucket` must be granted on);
     * an http(s) catalog.ref is a REST catalog, not a globbable store, and a registry with no
     * tables and no file root leaves the metadata read as the whole proof. A root containing a
     * quote or backslash cannot be embedded in the glob literal and is refused UPSTREAM by the
     * location grammar — [null] here rather than an escape attempt (the §5.6 no-escaping rule).
     */
    private fun lakeListingRoot(datasource: Datasource): String? {
        val declared = datasource.properties.dialect["catalog.ref"]?.toString()
        if (declared != null && isGlobbableFileRoot(declared)) return declared.trimEnd('/') + "/"
        val directories =
            lakeTables
                .registeredTables(datasource.name)
                .mapNotNull { table -> table.location.substringBeforeLast('/', "") }
                .filter { it.isNotEmpty() }
        if (directories.isEmpty()) return null
        var root = directories.first()
        directories.forEach { dir -> root = commonDirectoryPrefix(root, dir) }
        return root.ifEmpty { null }
    }

    /** The longest prefix of [a] and [b] that ends at a `/` boundary — a DIRECTORY, never a partial segment. */
    private fun commonDirectoryPrefix(
        a: String,
        b: String,
    ): String {
        val limit = minOf(a.length, b.length)
        var index = 0
        while (index < limit && a[index] == b[index]) index++
        return a.substring(0, a.lastIndexOf('/', index - 1) + 1)
    }

    /** A `file://` root the glob literal can carry safely — no quote, no backslash (the §5.6 no-escaping rule). */
    private fun isGlobbableFileRoot(declared: String): Boolean =
        declared.startsWith("file://") && declared.none { it == '\'' || it == '\\' || it == '"' }

    /**
     * One LIST of [root], through the probe's own connection (the adapter init has already
     * loaded httpfs and created the secret, so the glob exercises EXACTLY the path a query
     * would). A failure is wrapped in [LakeListingFailure] so the refusal's message can carry
     * the one-line IAM hint — the difference between "probe failed" and "grant s3:ListBucket
     * on the prefix". Both exception families are caught on purpose (the probe's DS-SEC-6 rule:
     * DuckDB surfaces some internal faults as RuntimeExceptions).
     */
    @Suppress("TooGenericExceptionCaught")
    private fun assertLakeListing(
        connection: java.sql.Connection,
        root: String,
    ) {
        try {
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM glob('$root*')").use { it.next() }
            }
        } catch (e: SQLException) {
            throw LakeListingFailure(root, e)
        } catch (e: RuntimeException) {
            throw LakeListingFailure(root, e)
        }
    }

    /** Marks a listing refusal so [failedProbe] appends the IAM hint; the cause keeps the engine text. */
    private class LakeListingFailure(
        val root: String,
        cause: Throwable,
    ) : RuntimeException("the lake probe could not list '$root'", cause)

    private fun failedProbe(
        e: Exception,
        datasource: Datasource,
    ): TestResult {
        var message = rootMessage(e)?.scrubbedForError(datasource.secret)
        // 109 §B — the one-line hint the T176 operator needed: the probe LISTED, so the remedy
        // is the bucket policy, not the credential. Only for s3 roots — a file:// glob failure
        // means the directory is missing, and an S3 sentence would misdirect.
        val listingFailure = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<LakeListingFailure>().firstOrNull()
        if (listingFailure != null && message != null && listingFailure.root.startsWith("s3://")) {
            message +=
                " — the lake probe lists '${listingFailure.root}'; grant s3:ListBucket on that prefix " +
                "(and s3:GetObject under it), not object reads alone"
        }
        return TestResult(
            connected = false,
            testedAt = Instant.now(),
            error = message,
            errorClass = e.javaClass.name,
        )
    }

    /**
     * The DEEPEST message in the cause chain, not the outermost one.
     *
     * HikariCP wraps a rejected login in its own "Connection is not available, request timed
     * out after 10007ms" — which is what the operator's screen showed, and which says nothing
     * about the actual problem. The driver's `FATAL: password authentication failed for user
     * "dp_demo_ro"` is two causes down, and it is the sentence that ends the investigation
     * (061/T84 — the incident's message is the incident's diagnosis). Scrubbing runs on the
     * result either way, so a deeper message is no more of a leak surface than a shallower one.
     */
    private fun rootMessage(e: Throwable): String? =
        generateSequence(e) { it.cause }
            .toList()
            .lastOrNull { !it.message.isNullOrBlank() }
            ?.message

    private class AdmissionLostBeforeBuild : RuntimeException("admission lost before cold pool build", null, false, false)

    private companion object {
        const val PROBE_CONNECTION_TIMEOUT_MS = 10_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val MAX_RETIREMENT_RETRIES = 4

        /** #818 — the bound on a catalog failure's text in the freshness tick's WARN. */
        const val MAX_LOGGED_CAUSE_CHARS = 500
    }
}
