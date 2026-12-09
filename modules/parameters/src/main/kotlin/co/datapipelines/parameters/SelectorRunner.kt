package co.datapipelines.parameters

import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceErrorCodes
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceUnreachableException
import co.datapipelines.datasources.LeasedStatement
import co.datapipelines.datasources.ReadOnlyStatementLease
import co.datapipelines.datasources.ResultRowReader
import co.datapipelines.datasources.SqlExecutionException
import co.datapipelines.datasources.SqlProbeExecutionException
import co.datapipelines.datasources.SqlProbeRefusalException
import co.datapipelines.datasources.SqlProbeTimeoutException
import co.datapipelines.datasources.isPermissionDenied
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.TemplateReadSession
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.templates.BindReadings
import co.datapipelines.templates.TemplateRenderException
import co.datapipelines.templates.TemplateSnapshot
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * What one selector run produced (record §6.3) — the runner's answer to the evaluator, and (through
 * [SelectorRunner.probe]) to the save-time validator. Never an exception for an author's or a
 * datasource's problem: every failure is data, carrying the code the failing subsystem owns.
 */
sealed interface SelectorRun {
    /**
     * The statement ran: the result set's [columns] from METADATA (`ResultRowReader.schemaOf` —
     * record §6.4 decides from them, never from rows, P11) and the rows read — each a list of
     * canonical values in column order (the typesystem's parameter forms: `Int`, `BigInteger`,
     * `BigDecimal`, `String`, `Boolean`, `ByteArray`, `LocalDate`, `LocalTime`, `Instant`).
     */
    data class Rows(
        val columns: List<ColumnSchema>,
        val rows: List<List<Any?>>,
    ) : SelectorRun

    /**
     * The run failed before or at the statement: [code] is the owning subsystem's catalogued code —
     * the template engine's render code, `datasource.not_found`, `pipeline.node.sql_parameter_missing`,
     * `parameter.evaluate.too_many_binds`, `pipeline.node.query_execution_failed` (a refused read-only
     * gate included, `details.reason = read_only_gate`), `pipeline.node.query_timeout`,
     * `datasource.table_forbidden`. [detail] is bounded driver or engine text.
     */
    data class Failed(
        val code: String,
        val detail: String,
        val details: Map<String, Any?> = emptyMap(),
    ) : SelectorRun

    /** The datasource could not be reached (`pipeline.execution.datasource_unreachable`); [detail] is bounded driver text. */
    data class Unreachable(
        val detail: String,
    ) : SelectorRun
}

/** One selector statement — the unit of work the evaluator hands to the [SelectorPool] bulkhead. */
interface SelectorTask {
    /** Render, bind, gate, lease, run, read — blocking, on the caller's thread. Never throws for an author's or a datasource's problem. */
    fun run(): SelectorRun

    /**
     * Stop it from any thread (the evaluate's deadline): a statement already running is cancelled and
     * its connection discarded ([LeasedStatement.abandon]); one not yet leased never leases. Idempotent;
     * a no-op once [run] has returned.
     */
    fun abandon()
}

/** One template-backed source to run: the pin, the datasource, the render context and the binds, and the row budget. */
data class SelectorRequest(
    val workspaceId: UUID,
    val template: TemplateRef,
    val datasource: String,
    /** The render context: the parents' values (a `MULTI` as its count only, P29), the org and platform tiers. */
    val context: Map<String, Any?>,
    /** The binds: the parents' values (a `MULTI` as its list), the counts, the tiers. */
    val binds: Map<String, Any?>,
    /** `max-options-per-selector + 1` for a `SELECT` (the overflow probe row), 2 for an `INPUT` (§6.2a). */
    val maxRows: Int,
    /**
     * #1135 r3 F1 — the request's template session (the preflight's read): the statement renders the pinned versions it
     * read, so what was classified is what runs. Null renders through the live registry.
     */
    val session: TemplateReadSession? = null,
)

/** The name → datasource read one evaluate shares across its selectors (P31: workspace-visible, live). */
fun interface DatasourceResolver {
    fun resolve(name: String): Datasource?
}

/** The runtime the evaluator runs selectors through — [SelectorRunner] in production, a scripted double in the unit suites. */
interface SelectorTasks {
    /** A resolver for one evaluate in [workspaceId]: each datasource name read once, live, visibility-checked. */
    fun resolver(workspaceId: UUID): DatasourceResolver

    fun task(
        request: SelectorRequest,
        resolver: DatasourceResolver,
    ): SelectorTask
}

/**
 * The selector runtime (record §6.3, lane C): renders a pinned template through the workspace's
 * [co.datapipelines.templates.TemplateEngine] and runs it through the datasource's pool with the
 * `SqlRunner` discipline, reading rows through [ResultRowReader] and the schema through
 * `schemaOf`. It is also the save-time [SelectorProbe] (record §4 steps 5–6): the same render, the
 * same binds, the same gate, `maxRows = 2`.
 *
 * ## One statement, in order
 *
 * 1. **Render** the pin against the context — the engine's own guards (render timeout, output cap,
 *    bounded render pool) apply; its `TemplateRenderException` becomes data with its own code.
 * 2. **Resolve** the datasource by its workspace-VISIBLE live read on every evaluate (P31): a grant
 *    revoked since release is `datasource.not_found` on the parameter, and nothing about the
 *    datasource's existence elsewhere is said. #1135 r5 F3: on an H2 datasource, a pin whose closure binds
 *    `:end_user_id` (or whose reading is undecided) is refused here, whatever the selections choose today and
 *    before any bind or lease ([EndUserDatasources]) — `pipeline.node.query_execution_failed`, `details.reason =
 *    end_user_unsupported`, no options and no sourced row from it; the request's other pickers run as usual.
 * 3. **Bind** ([SelectorBinds]): `:name` → `?` with list expansion, the empty list as `IN (NULL)`,
 *    P29's slices; every expanded placeholder counted against `max-binds-per-statement`.
 * 4. **Gate, lease, prepare** ([ReadOnlyStatementLease]): datasources.md §7D's read-only gate on
 *    the text BEFORE any lease (record §14 item 2: the classifier is the gate; the datasource's
 *    `readonly` flag says nothing about reads and is not consulted), the statement timeout = the
 *    datasource's clamped to `selector-query-timeout-seconds`, `maxRows` / `fetchSize` = the budget.
 * 5. **Read** at most `maxRows` rows, canonical — `BIGINTEGER` as `BigInteger`, a `TIMESTAMP` as its
 *    `Instant` — so a row's value compares with a submitted one by the §7.3 equality.
 *
 * Every SQL that reaches a customer database is the RENDERED pinned template with its values sent
 * as binds; nothing here splices a value into text.
 */
class SelectorRunner(
    private val templates: WorkspaceTemplateEngines,
    private val datasources: DatasourceRegistry,
    private val config: ParametersConfig = ParametersConfig(),
) : SelectorProbe,
    SelectorTasks {
    private val lease = ReadOnlyStatementLease(datasources)

    override fun render(
        workspaceId: UUID,
        template: TemplateRef,
        context: Map<String, Any?>,
    ): SelectorRender =
        when (val rendered = renderSql(workspaceId, template, context)) {
            is Rendering.Sql -> SelectorRender.Rendered(rendered.sql)
            is Rendering.Refused -> SelectorRender.Failed(rendered.failure.detail)
        }

    override fun probe(
        workspaceId: UUID,
        datasource: String,
        sql: String,
        binds: Map<String, Any?>,
        maxRows: Int,
    ): SelectorProbeOutcome =
        when (
            val run =
                Execution(
                    sql = sql,
                    datasourceName = datasource,
                    binds = binds,
                    maxRows = maxRows,
                    resolver = resolver(workspaceId),
                ).run()
        ) {
            is SelectorRun.Rows -> SelectorProbeOutcome.Probed(run.columns, run.rows)
            is SelectorRun.Unreachable -> SelectorProbeOutcome.Unreachable(run.detail)
            is SelectorRun.Failed -> SelectorProbeOutcome.StatementFailed(run.code, run.detail)
        }

    override fun resolver(workspaceId: UUID): DatasourceResolver {
        val resolved = ConcurrentHashMap<String, Resolution>()
        return DatasourceResolver { name ->
            resolved.computeIfAbsent(name) { Resolution(datasources.getVisibleLive(it, workspaceId)) }.datasource
        }
    }

    /** One already rendered lookup. The ordinary selector bind translator and leased statement own execution. */
    internal fun lookupTask(
        datasource: Datasource,
        query: EndUserLookupSql,
        search: String,
        maxRows: Int,
    ): SelectorTask =
        Execution(
            sql = query.sql,
            datasourceName = datasource.name,
            binds = mapOf(EndUserLookupSql.SEARCH_BIND to search),
            maxRows = maxRows,
            resolver = { name -> datasource.takeIf { it.name == name } },
        )

    override fun task(
        request: SelectorRequest,
        resolver: DatasourceResolver,
    ): SelectorTask =
        Execution(
            sql = null,
            datasourceName = request.datasource,
            binds = request.binds,
            maxRows = request.maxRows,
            resolver = resolver,
            render = { renderSql(request.workspaceId, request.template, request.context, request.session) },
            endUser = { datasource -> endUserRefusal(request, datasource) },
        )

    /**
     * #1135 r5 F3 — the stored pin on an unsupported datasource ([EndUserDatasources]): read from the request's pinned
     * session (what was classified is what would run), or the live registry when it carries none. Null when supported.
     */
    private fun endUserRefusal(
        request: SelectorRequest,
        datasource: Datasource,
    ): SelectorRun.Failed? {
        val reason =
            EndUserDatasources.refusal(datasource.dialect) {
                request.session?.bindReading(request.template, SetEndUser.NAME)
                    ?: BindReadings.over(templates.registryFor(request.workspaceId), request.template, SetEndUser.NAME)
            } ?: return null
        return SelectorRun.Failed(
            PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
            if (reason == EndUserDatasources.REASON_READS) EndUserDatasources.MESSAGE_READS else EndUserDatasources.MESSAGE_UNDECIDED,
            mapOf("reason" to END_USER_UNSUPPORTED),
        )
    }

    /** A resolved (or absent) datasource — a holder, because a concurrent map cannot store null. */
    private class Resolution(
        val datasource: Datasource?,
    )

    private sealed interface Rendering {
        data class Sql(
            val sql: String,
        ) : Rendering

        data class Refused(
            val failure: SelectorRun.Failed,
        ) : Rendering
    }

    private fun renderSql(
        workspaceId: UUID,
        template: TemplateRef,
        context: Map<String, Any?>,
        session: TemplateReadSession? = null,
    ): Rendering =
        try {
            val engine = templates.engineFor(workspaceId)
            // The production session is the preflight's TemplateSnapshot; a test double's session pins nothing to render from.
            val sql =
                if (session is TemplateSnapshot) {
                    require(session.workspaceId == workspaceId) { "the session is another workspace's - the caller wired it wrongly" }
                    engine.renderFrom(session, template, context)
                } else {
                    engine.render(template, context)
                }
            Rendering.Sql(sql)
        } catch (e: TemplateRenderException) {
            val detail = (e.details["detail"] as? String) ?: e.message.orEmpty()
            Rendering.Refused(SelectorRun.Failed(e.code, bounded(detail)))
        }

    /**
     * One run. [sql] is given (the save-time probe renders first, through [render]) or produced by
     * [render] on the running thread (an evaluate's statement renders inside its bulkhead slot, so
     * the evaluate's deadline covers the render too).
     */
    private inner class Execution(
        private val sql: String?,
        private val datasourceName: String,
        private val binds: Map<String, Any?>,
        private val maxRows: Int,
        private val resolver: DatasourceResolver,
        private val render: (() -> Rendering)? = null,
        /** #1135 r5 F3 — an evaluate's statement's refusal on its resolved datasource; the save-time probe has none. */
        private val endUser: (Datasource) -> SelectorRun.Failed? = { null },
    ) : SelectorTask {
        private val abandoned = AtomicBoolean(false)
        private val leased = AtomicReference<LeasedStatement?>()

        override fun abandon() {
            abandoned.set(true)
            leased.get()?.abandon()
        }

        @Suppress("ReturnCount") // one early answer per stage that can refuse
        override fun run(): SelectorRun {
            // A caller cancelled between the pool's admission and the worker's start spends no render,
            // no resolve and no metadata read on a result nobody reads (the 194c pass, observation 6).
            if (abandoned.get()) return ABANDONED
            val text =
                sql ?: when (val rendered = checkNotNull(render).invoke()) {
                    is Rendering.Sql -> rendered.sql
                    is Rendering.Refused -> return rendered.failure
                }
            val datasource =
                resolver.resolve(datasourceName)
                    ?: return SelectorRun.Failed(
                        DatasourceErrorCodes.NOT_FOUND,
                        "Datasource '${datasourceName.safeEcho()}' is not visible from this workspace.",
                        mapOf("datasource" to datasourceName.safeEcho()),
                    )
            endUser(datasource)?.let { return it }
            val (positional, values) =
                when (val translated = SelectorBinds.translate(text, datasource.dialect, binds, config.maxBindsPerStatement)) {
                    is SelectorBinds.Translation.Translated -> translated.sql to translated.values
                    is SelectorBinds.Translation.Missing -> return missingBind(translated.name)
                    is SelectorBinds.Translation.TooManyBinds -> return tooManyBinds(translated)
                    is SelectorBinds.Translation.Refused -> return refusedBinds(translated.detail)
                }
            if (abandoned.get()) return ABANDONED
            return execute(datasource, positional, values)
        }

        private fun execute(
            datasource: Datasource,
            positional: String,
            values: List<Any?>,
        ): SelectorRun =
            try {
                val statement = lease.open(datasource, positional, values, maxRows, config.selectorQueryTimeoutSeconds.toInt())
                leased.set(statement)
                // abandon() may have run between open() returning and the set above: honour it now.
                if (abandoned.get()) statement.abandon()
                statement.use { it.query { rs -> read(rs, datasource, maxRows) } }
            } catch (e: SqlProbeRefusalException) {
                SelectorRun.Failed(
                    PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
                    "The rendered selector is not a single read-only SELECT or WITH statement: ${e.message.orEmpty()}",
                    mapOf("reason" to READ_ONLY_GATE),
                )
            } catch (e: DatasourceUnreachableException) {
                SelectorRun.Unreachable(bounded(causeText(e.cause)))
            } catch (e: SqlProbeTimeoutException) {
                SelectorRun.Failed(
                    PipelineErrorCodes.Node.QUERY_TIMEOUT,
                    "The selector's statement exceeded its timeout on '${datasource.name.safeEcho()}' after ${e.wallMs} ms.",
                    mapOf("reason" to "timeout", "wall_ms" to e.wallMs),
                )
            } catch (e: SqlProbeExecutionException) {
                val denied = (e.cause as? SQLException)?.isPermissionDenied() == true
                SelectorRun.Failed(
                    if (denied) PipelineErrorCodes.Datasource.TABLE_FORBIDDEN else PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
                    bounded(e.driverMessage),
                )
            } catch (e: DatapipelinesException) {
                // datasource.lease_in_transaction — a caller probing inside a metadata transaction (a defect in the caller).
                SelectorRun.Failed(e.code, bounded(e.message.orEmpty()))
            }
    }

    /** The result set, canonical: metadata first (P11), then at most the statement's `maxRows` rows. */
    private fun read(
        rs: ResultSet,
        datasource: Datasource,
        maxRows: Int,
    ): SelectorRun.Rows {
        val columns = ResultRowReader.schemaOf(rs.metaData, datasource.dialect).columns
        val rows = ArrayList<List<Any?>>()
        // `statement.maxRows` is the driver's promise; the counter is ours — a driver that ignores
        // setMaxRows would otherwise read the whole result into memory before the cap refuses it.
        while (rows.size < maxRows && rs.next()) {
            rows +=
                columns.mapIndexed { index, column -> SelectorValues.canonical(ResultRowReader.readValue(rs, index + 1, column), column) }
        }
        return SelectorRun.Rows(columns, rows)
    }

    private fun missingBind(name: String) =
        SelectorRun.Failed(
            PipelineErrorCodes.Node.SQL_PARAMETER_MISSING,
            "The rendered selector binds :${name.safeEcho()}, which is neither a parent in depends_on nor an org or platform key.",
            mapOf("bind" to name.safeEcho()),
        )

    private fun tooManyBinds(translated: SelectorBinds.Translation.TooManyBinds) =
        SelectorRun.Failed(
            ParameterErrorCodes.EVALUATE_TOO_MANY_BINDS,
            "The rendered selector needs ${translated.count} bind placeholders; at most ${translated.max} are allowed " +
                "(datapipelines.parameters.max-binds-per-statement) — use the in_list macro's chunks or a narrower parent.",
            mapOf("binds" to translated.count, "max" to translated.max),
        )

    private fun refusedBinds(detail: String) =
        SelectorRun.Failed(
            PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
            "The rendered selector's placeholders could not be bound: ${bounded(detail)}",
            mapOf("reason" to "placeholders"),
        )

    private companion object {
        /** `details.reason` of a statement the read-only gate refused (§7D) — nothing ran. */
        const val READ_ONLY_GATE = "read_only_gate"

        /** `details.reason` of an H2 picker that reads the end user's id (#1135 r5 F3) — nothing was bound or leased. */
        const val END_USER_UNSUPPORTED = "end_user_unsupported"

        /** Driver and engine text reaching a refusal — bounded here; every consumer clips again for its echo. */
        const val MAX_DETAIL_CHARS = 500

        /** What a run that its caller abandoned before the lease answers — nobody reads it. */
        val ABANDONED = SelectorRun.Failed(PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED, "abandoned before the statement ran")

        fun bounded(text: String): String = text.safeEcho(MAX_DETAIL_CHARS)

        fun causeText(cause: Throwable?): String =
            when (cause) {
                null -> "unreachable"
                is SQLException -> SqlExecutionException.boundedMessage(cause)
                else -> cause.message ?: cause.javaClass.simpleName
            }
    }
}

/**
 * [ResultRowReader]'s values as the PARAMETER forms the typesystem's coercion produces — one
 * canonical value per logical type, so a selector's `value` and a submitted value compare by the
 * §7.3 equality and re-encode through `ParameterWireEncoder`: the reader hands a `BIGINTEGER` as a
 * `Long` and a `TIMESTAMP` as an `OffsetDateTime` (or a zoneless `LocalDateTime`, read as UTC, the
 * `JsonEncoder` rule); an approximate `DECIMAL` (a float column) is its `BigDecimal` text form.
 */
internal object SelectorValues {
    fun canonical(
        value: Any?,
        column: ColumnSchema,
    ): Any? =
        when {
            value == null -> null
            column.type == LogicalType.BIGINTEGER && value is Long -> BigInteger.valueOf(value)
            column.type == LogicalType.DECIMAL && value is Double -> BigDecimal(value.toString())
            value is OffsetDateTime -> value.toInstant()
            value is LocalDateTime -> value.toInstant(ZoneOffset.UTC)
            value is Instant -> value
            else -> value
        }
}
