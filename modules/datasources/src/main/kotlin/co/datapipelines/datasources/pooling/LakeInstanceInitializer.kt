package co.datapipelines.datasources.pooling

import co.datapipelines.datasources.LakeViewOutcomeRecorder
import co.datapipelines.datasources.LakeViewPlan
import co.datapipelines.datasources.deepestThrowableMessage
import co.datapipelines.persistence.FailureShape
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/**
 * What one pool build needs to apply a LAKE datasource's per-table views with per-table
 * isolation (109 §A): the [plan] [co.datapipelines.datasources.LakeViewStatements.planForTables]
 * generated from the registry rows, the datasource name (the recorder's key prefix), and the
 * [recorder] outcomes are written through. See [LakeInstanceInitializer] for the mechanics.
 *
 * [managed] (#818) is set only for the MANAGED lake datasource: the catalog snapshot the plan was
 * built from, carried onto the pool for the age bound and the freshness tick, and the trigger for
 * the §15a filesystem lock ([ManagedLakeGeneration.LOCKDOWN_STATEMENTS]) after the views.
 */
class LakeViewInit(
    val datasourceName: String,
    val plan: LakeViewPlan,
    val recorder: LakeViewOutcomeRecorder,
    val managed: ManagedLakeGeneration? = null,
)

/**
 * 109 §A's per-table-isolation seam, applied ONCE per pool generation (152) — the INSTANCE
 * half of a LAKE pool's initialization, run on the generation's retained owner connection
 * ([LakeInstanceOwner]) before HikariCP opens its first physical connection.
 *
 * HikariCP's `connectionInitSql` is ONE string per physical connection and SQL has no
 * try/catch, so a view that fails inside it fails the whole connection — and, through
 * `initializationFailTimeout`, the pool build: one bad registered table (a bad prefix, a file
 * that is not Parquet) made EVERY table on the datasource unreachable. This initializer is the
 * alternative seam: the adapter's init statements and the plan's prelude run STRICTLY (a
 * failure there is a datasource fault and fails the build exactly as the joined
 * `connectionInitSql` did), then each table's view INDEPENDENTLY — a failure is recorded on the
 * table's registry row through [recorder] and skipped, and the instance serves the surviving
 * views. The postlude (`search_path`, session-scoped) is NOT applied here: it belongs to every
 * physical connection and [LakeInstanceDataSource] applies it per duplicate.
 *
 * Until 152 this ran on every physical connection, which is why a LAKE pool's views could
 * never leak across datasources — each connection was its own engine. Now the instance is the
 * pool generation's, and the same statements run once against it: `CREATE OR REPLACE VIEW`
 * beside active readers on routine connection creation is exactly what the once-per-generation
 * rule removes.
 *
 * ## Where `http_proxy` takes effect (#1321)
 *
 * A managed row's egress proxy admits the configured object store and refuses every other host,
 * and DuckDB sends extension downloads through `http_proxy` too. The strict half therefore runs in
 * three steps: the adapter's statements without `SET http_proxy`, the plan's prelude, then
 * `SET http_proxy`. The prelude's `INSTALL`/`LOAD` of `avro` and `iceberg` runs before the proxy, as
 * the adapter's own `httpfs` and `aws` statements do, and with new extension repositories already
 * forbidden. The prelude reads no object store. Every view, the pre-lock CA warm-up (which clears
 * and restores the proxy itself) and the lockdown come after the proxy is set, so no object-store
 * read starts without it.
 *
 * ## Transition-only recording
 *
 * The initializer seeds its last-known outcomes from the registry rows the pool was built with
 * ([co.datapipelines.datasources.LakeRegisteredTable.lastError]) and calls [recorder] only when a
 * table's outcome CHANGES: a new or changed error text, or a success after an error (which
 * clears the row). An unchanged outcome writes nothing. A recorder that THROWS is logged and
 * does not fail the build: the recorder is bookkeeping about the registry row, and a broken
 * bookkeeping seam must not take a healthy datasource down.
 */
class LakeInstanceInitializer(
    /**
     * The adapter's own `connectionInit` statements, all strict. They run before everything of the
     * plan's, except `SET http_proxy`: that one runs after the plan's prelude and before its views.
     */
    private val adapterInit: List<String>,
    private val plan: LakeViewPlan,
    private val datasourceName: String,
    private val recorder: LakeViewOutcomeRecorder,
    /**
     * #818 — statements run strictly AFTER every view, on the owner: the managed generation's §15a
     * filesystem lock. Empty (every external LAKE datasource) changes nothing.
     */
    private val lockdown: List<String> = emptyList(),
) {
    private val log = org.slf4j.LoggerFactory.getLogger(LakeInstanceInitializer::class.java)

    /**
     * Qualified name → last outcome the pool has APPLIED (ABSENCE = healthy), seeded from the
     * rows this pool was built with (`table.lastError`). The value is never null on purpose —
     * [ConcurrentHashMap] rejects null values, and "healthy" is better spelled by the key's
     * absence than by a sentinel string someone would eventually print. An emission refusal
     * ([LakeViewPlan.View.emissionError]) is deliberately NOT a seed: it is this build's fresh
     * outcome, and recording it when the row still says healthy is exactly the transition the
     * recorder exists for.
     */
    private val knownOutcomes = ConcurrentHashMap<String, String>()

    init {
        plan.views.forEach { view -> view.table.lastError?.let { knownOutcomes[view.qualifiedName] = it } }
    }

    /** The per-connection statements the pool applies to every physical connection. */
    val sessionInit: List<String> get() = plan.postlude

    /** Initializes [connection]'s instance: the strict half, then each view in isolation. */
    fun initialize(connection: Connection) {
        // Strict half: the adapter init (extensions, secret, limits) and the plan's prelude
        // (ATTACHes, schemas) fail the build exactly as the joined connectionInitSql did —
        // they are shared infrastructure, and a failure there is never one table's fault.
        // #1321: the egress proxy refuses the extension host, so it is set after the prelude's
        // INSTALLs and before the first view, which is the first object-store read.
        val (proxyStatements, nonProxyAdapterInit) = adapterInit.partition { it.startsWith(HTTP_PROXY_SET_PREFIX) }
        (nonProxyAdapterInit + plan.prelude + proxyStatements).forEach { statement ->
            connection.createStatement().use { it.execute(statement) }
        }
        plan.views.forEach { view -> applyView(connection, view) }
        if (lockdown.isNotEmpty()) {
            warmCaBundleBeforeLockdown(connection)
        }
        // #818 §15a: last, and strict. A lock that failed to apply is a generation that must not
        // serve, so the failure fails the build like the adapter init does.
        lockdown.forEach { statement -> connection.createStatement().use { it.execute(statement) } }
    }

    /**
     * Pre-warms `httpfs`'s per-engine CA bundle cache before [lockdown] disables `LocalFileSystem`
     * ([upstream: duckdb/duckdb-httpfs#558]). When [adapterInit] configured `http_proxy`, clears it
     * strictly for the loopback warm-up and strictly restores the exact statement in `finally`, so
     * warm-up never traverses the egress proxy and `http_proxy` is always locked at its configured
     * value before any lease is issued.
     */
    private fun warmCaBundleBeforeLockdown(connection: Connection) {
        val proxyStatement = adapterInit.lastOrNull { it.startsWith(HTTP_PROXY_SET_PREFIX) }
        if (proxyStatement != null) {
            connection.createStatement().use { it.execute(CLEAR_HTTP_PROXY_SQL) }
        }
        try {
            executeWarmupStatement(connection)
        } finally {
            if (proxyStatement != null) {
                connection.createStatement().use { it.execute(proxyStatement) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun executeWarmupStatement(connection: Connection) {
        try {
            connection.createStatement().use { it.execute(ManagedLakeGeneration.CA_BUNDLE_WARMUP_SQL) }
        } catch (e: SQLException) {
            log.debug(
                "Managed-lake pre-lock CA warm-up completed with expected failure for datasource={} error={}",
                datasourceName,
                FailureShape.cause(e),
            )
        } catch (e: RuntimeException) {
            log.debug(
                "Managed-lake pre-lock CA warm-up completed with expected failure for datasource={} error={}",
                datasourceName,
                FailureShape.cause(e),
            )
        }
    }

    /**
     * One table's view, isolated: an emission refusal is recorded without touching the engine;
     * an engine failure is caught, recorded and skipped — the instance keeps the views that
     * succeeded. Both exception families are caught on purpose (the probe's DS-SEC-6 rule): a
     * driver reports query failure as [SQLException], but DuckDB also surfaces some internal
     * faults as RuntimeExceptions, and neither may escape into the pool build.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun applyView(
        connection: Connection,
        view: LakeViewPlan.View,
    ) {
        val outcome: String? =
            when (val sql = view.sql) {
                null -> {
                    view.emissionError
                }

                else -> {
                    try {
                        connection.createStatement().use { it.execute(sql) }
                        null
                    } catch (e: SQLException) {
                        deepestThrowableMessage(e)
                    } catch (e: RuntimeException) {
                        deepestThrowableMessage(e)
                    }
                }
            }
        if (outcome != null) {
            log.warn(
                "event=lake.view_failed datasource={} table={} error=\"{}\" " +
                    "message=\"lake table view skipped at instance init; recorded on its registry row\"",
                datasourceName,
                view.qualifiedName,
                outcome.take(MAX_ERROR_CHARS),
            )
        }
        recordTransition(view, outcome)
    }

    /**
     * Records [outcome] through [recorder] only when it differs from the last known one (see the
     * class KDoc): a healthy outcome REMOVES the key, an error writes it, and the map's own
     * atomic remove/put return values decide the transition. The bounded text is what both
     * compare and store. A throwing recorder is logged, never propagated (class KDoc).
     */
    @Suppress("TooGenericExceptionCaught") // the recorder is an injected seam; its fault must not fail the build
    private fun recordTransition(
        view: LakeViewPlan.View,
        outcome: String?,
    ) {
        val bounded = outcome?.take(MAX_ERROR_CHARS)
        val transition =
            if (bounded == null) {
                knownOutcomes.remove(view.qualifiedName) != null
            } else {
                knownOutcomes.put(view.qualifiedName, bounded) != bounded
            }
        if (!transition) return
        try {
            recorder.record(datasourceName, view.table.namespace, view.table.name, bounded)
        } catch (e: RuntimeException) {
            log.warn(
                "event=lake.view_outcome_record_failed datasource={} table={} error={} sql_state={} " +
                    "message=\"the view outcome could not be recorded; the instance still serves the surviving views\"",
                datasourceName,
                view.qualifiedName,
                FailureShape.cause(e),
                FailureShape.sqlState(e),
            )
        }
    }

    private companion object {
        /** Upper bound on recorded engine text (the ErrorCodeMapper.MAX_MESSAGE_CHARS value). */
        const val MAX_ERROR_CHARS = 2000

        /** Prefix emitted by [co.datapipelines.datasources.LakeHttpBounds.proxyStatement]. */
        const val HTTP_PROXY_SET_PREFIX = "SET http_proxy = "

        /** Clears DuckDB's `http_proxy` strictly for the pre-lock loopback warm-up. */
        const val CLEAR_HTTP_PROXY_SQL = "SET http_proxy = ''"
    }
}
