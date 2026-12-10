package co.datapipelines.web.dashboards.runtime

import co.datapipelines.application.dashboards.Admission
import co.datapipelines.application.dashboards.AdmissionResult
import co.datapipelines.application.dashboards.EndUserArgument
import co.datapipelines.application.dashboards.RefreshAdmission
import co.datapipelines.application.dashboards.RefreshEngine
import co.datapipelines.application.dashboards.RefreshJob
import co.datapipelines.application.dashboards.RefreshPlan
import co.datapipelines.application.dashboards.RefreshPlanner
import co.datapipelines.application.dashboards.RefreshPorts
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.executor.AbortReason
import co.datapipelines.executor.ExecutionCancellationService
import co.datapipelines.executor.RefreshAbortFlags
import co.datapipelines.executor.RefreshStartMarker
import co.datapipelines.executor.RefreshStartMarkers
import co.datapipelines.executor.StartMarkerRegistration
import co.datapipelines.parameters.EndUserBind
import co.datapipelines.parameters.EndUserReading
import co.datapipelines.parameters.EndUserReadings
import co.datapipelines.parameters.EvaluateResponse
import co.datapipelines.parameters.EvaluateResponseJson
import co.datapipelines.parameters.EvaluationAttempt
import co.datapipelines.parameters.EvaluationCaller
import co.datapipelines.parameters.EvaluationScope
import co.datapipelines.parameters.ParameterEvaluator
import co.datapipelines.parameters.SelectionKeys
import co.datapipelines.parameters.SetEndUser
import co.datapipelines.parameters.SetPreflight
import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardRefreshRepository
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.visualization.DashboardService
import co.datapipelines.visualization.DashboardValidator
import co.datapipelines.visualization.ParameterSetFacts
import co.datapipelines.visualization.RefreshRecord
import co.datapipelines.visualization.RefreshStatus
import co.datapipelines.web.api.ApiErrors
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.PagedData
import co.datapipelines.web.api.Pagination
import co.datapipelines.web.api.StreamLimitScope
import co.datapipelines.web.visualizations.ArtifactFamily
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.time.Duration
import java.util.UUID

/**
 * The dashboard runtime's six operations (the implementation spec's §6.2, §8, §9) — what a controller calls after the
 * interceptor has judged `dashboard.execute`. Preflight lives here (resolve, configuration, selections, plan,
 * admission, the row); the refresh itself is [RefreshEngine]'s.
 *
 * ## Order of a refresh, and why (spec §18 premise 3)
 * 1. shape and stream cap; 2. resolve the served dashboard through the caller's lens (a hidden one is the family's 404)
 * and check `configuration_id`, then hold the stream's place in the caller's budgets (#1136); 3. evaluate the selections;
 * 4. plan; 5. **admission** — the slots come first; 6. only then the `RUNNING` row; 7. the stream and the engine. A
 * refresh refused at 5 writes nothing, and a failure after 2 gives every place back.
 *
 * ## The end user's id (#1124)
 * The parameters and refresh routes pass every occurrence of `DP-End-User-Id` the request carried; right after the
 * served dashboard resolves through the caller's lens — the route's own visibility check — [EndUserHeader.decide]
 * judges who sent it, its form, and whether this version needs one, before anything is evaluated, planned or started.
 * The refresh hands the id to the planner, which gives it to every pinned release that declares `end_user_id`.
 * Since #1135 the pinned set counts too: a version whose set's queries bind `:end_user_id` reads the end user, and both
 * evaluations (the parameters route and a refresh's) pass the decided id to the evaluator, which binds it as that key. A
 * set whose reading is undecided is treated as a reader for the header and its evaluation refused before any selector
 * (`parameter.evaluate.end_user_required`, `reason: undecided`).
 *
 * ## The delegated act (D50)
 * The refresh's sources, its set evaluation and its transforms run WITHOUT consulting the principal's
 * `pipeline.execute`, `parameter_set.evaluate` or `template.evaluate` — `dashboard.execute` was the one authorization
 * event. Everything that IS checked here is isolation: the workspace, the lens, ownership of a refresh, and the
 * read-only rule on every source.
 */
@Suppress("LongParameterList", "TooManyFunctions") // the runtime's ports ARE its constructor; one method per route
class DashboardRuntime internal constructor(
    private val resolver: DashboardRuntimeResolver,
    private val evaluator: ParameterEvaluator,
    private val refreshes: DashboardRefreshRepository,
    private val admission: RefreshAdmission,
    private val engine: RefreshEngine,
    private val streams: RefreshStreamRegistry,
    private val streamAuthority: RefreshStreamAuthority,
    private val abortSignal: RefreshAbortSignal,
    private val abortFlags: RefreshAbortFlags,
    private val startMarkers: RefreshStartMarkers,
    private val cancellation: ExecutionCancellationService,
    private val audit: AuditEventSink,
    private val dashboards: DashboardService,
    private val lens: PromoterLens,
    private val config: DashboardRuntimeConfig,
    private val scope: CoroutineScope,
    private val canceller: ServiceExecutionCanceller,
    private val metrics: DashboardMetrics,
    /** #1135 D3 — whether the pinned set's queries read the end user: the parameter engine's one reading. */
    private val setReadings: EndUserReadings,
    private val planner: RefreshPlanner = RefreshPlanner(),
    private val revisions: ParameterRevisions = ParameterRevisions(),
) {
    private val log = LoggerFactory.getLogger(DashboardRuntime::class.java)
    internal val jobs = DashboardRefreshJobFactory(config)
    private val testExecution = DashboardTestExecution(this, planner, refreshes, abortSignal, engine, audit, canceller, metrics)

    // ---- GET /runtime/config ------------------------------------------------------------------------------

    fun config(
        principal: AuthenticatedPrincipal,
        id: UUID,
        version: Int? = null,
    ): ObjectNode =
        resolve(principal, id, version).let { resolved ->
            val projection = configProjection(resolved)
            if (EndUserHeader.mayViewAs(principal)) {
                projection.put("requires_end_user_id", requiresEndUser(principal, resolved))
            }
            projection
        }

    /** The board page checks the same resolved version and configuration as the browser runtime. */
    internal fun boardRequiresEndUser(
        principal: AuthenticatedPrincipal,
        id: UUID,
        version: Int,
    ): Boolean {
        val resolved = resolve(principal, id, version)
        configProjection(resolved)
        return requiresEndUser(principal, resolved)
    }

    private fun configProjection(resolved: ResolvedDashboard): ObjectNode =
        RuntimeViews.config(resolved, config, resolver.chartColumns(resolved), streams.heartbeatIntervalSeconds)

    // ---- POST /runtime/parameters -------------------------------------------------------------------------

    internal fun parameters(
        principal: AuthenticatedPrincipal,
        id: UUID,
        request: ParametersRequest,
        version: Int? = null,
        endUserHeader: List<String> = emptyList(),
    ): ObjectNode {
        val resolved = resolve(principal, id, version)
        val preflight = setPreflight(principal, resolved)
        // #1124: judged here, before the set is evaluated; #1135: the id reaches a picker's query as `:end_user_id`.
        val endUser = EndUserHeader.decide(principal, endUserHeader, requiresEndUser(resolved, preflight?.reading))
        // #1135 r3 F5: with the header's decision, before anything else — and on a dashboard that pins no set too.
        SelectionKeys.refuseReserved(request.selections)
        requireCurrent(resolved, request.configurationId)
        val revision = revisions.next(request.instanceId)
        val set = resolved.set ?: return emptyEvaluation(revision)
        refuseUndecided(preflight?.reading)
        // No refresh exists on this route, so the record carries no correlation id (#376).
        val attempt = EvaluationAttempt.of(EvaluationCaller.DASHBOARD, principal.userId, principal.keyId)
        val response =
            evaluator.evaluateBlocking(
                principal.requireWorkspace().id,
                set,
                request.selections,
                attempt,
                EvaluationScope(preflight, endUser?.let { EndUserBind(it.value) }),
            )
        val projectErrors = principal.isDashboardKey || endUser != null
        return RuntimeViews.parameters(response, resolved.served.body, revision, projectErrors = projectErrors)
    }

    /** A dashboard without a parameter set has nothing to evaluate: the answer has the response's shape and is empty. */
    private fun emptyEvaluation(revision: Int): ObjectNode =
        JsonNodeFactory.instance.objectNode().also {
            it.put("valid", true)
            it.putObject("values")
            it.putArray("parameters")
            it.putObject("overrides_applied")
            it.putArray("parents")
            it.put("parameter_revision", revision)
        }

    // ---- POST /runtime/visualizations ---------------------------------------------------------------------

    @Suppress("ThrowsCount") // the preflight is a sequence of refusals, one per reason, in the spec's order
    internal fun startRefresh(
        principal: AuthenticatedPrincipal,
        id: UUID,
        request: RefreshRequest,
        version: Int? = null,
        endUserHeader: List<String> = emptyList(),
    ): SseEmitter {
        requireSessionForVersion(principal, version)
        // #1136: a caller who may name an end user and sent a well-formed header is judged at the reserve below, where
        // the person's budget comes first — this early cap would refuse a whole key on one person's saturation, and a
        // "View as" member under the wrong scope. A headerless, malformed or unauthorized header keeps this check, so
        // the 429-before-header-error precedence holds.
        val identified = EndUserHeader.parse(endUserHeader) is EndUserHeader.Parsed.Present && EndUserHeader.mayNameEndUser(principal)
        if (!identified && streams.atStreamLimit(principal.userId)) {
            metrics.refused(DashboardMetrics.REASON_STREAM_LIMIT)
            throw ApiErrors.streamLimitExceeded(streams.maxStreamsPerUser)
        }
        val workspaceId = principal.requireWorkspace().id
        if (refreshes.find(workspaceId, request.refreshId) != null) throw RuntimeRequests.bad("refresh_id", RuntimeRequests.REUSED)
        val resolved = resolve(principal, id, version)
        val preflight = setPreflight(principal, resolved)
        val needsEndUser = requiresEndUser(resolved, preflight?.reading)
        val admittedEndUser = EndUserHeader.admit(principal, endUserHeader, needsEndUser)
        val decided = admittedEndUser.takeIf { needsEndUser }
        // #1135 r3 F5: with the header's decision, before any refresh work — and on a dashboard that pins no set too.
        // These checks cost nothing, so they keep their answers at a full budget: the slot is held after them.
        SelectionKeys.refuseReserved(request.selections)
        val endUser = endUserArgument(resolved, decided)
        requireCurrent(resolved, request.configurationId)
        val held = reserve(principal, admittedEndUser, request.refreshId)
        var opened = false
        var admitted: Admission? = null
        var markerRegistered = false
        try {
            // #1136: an identified dashboard key's refreshes ride budgets ABOVE the legacy per-user cap, so the
            // start-marker bound must admit them; a saturated marker registry is still a distinct refusal.
            val markerLimit =
                if (principal.isDashboardKey && admittedEndUser != null) {
                    maxOf(streams.maxStreamsPerUser, streams.maxStreamsPerDashboardKey)
                } else {
                    streams.maxStreamsPerUser
                }
            registerStartMarker(principal, workspaceId, resolved, request, markerLimit)
            markerRegistered = true
            val values = evaluatedValues(principal, resolved, request, preflight, decided)
            val plan = planner.plan(resolved.served.body, request.scope, request.targets, values, endUser)
            val granted = admit(workspaceId, resolved, plan)
            admitted = granted
            val job = jobs.job(principal, resolved, request, plan, granted)
            val started = refreshes.insertRunning(jobs.recordOf(principal, resolved, request, job))
            if (!started) throw RuntimeRequests.bad("refresh_id", RuntimeRequests.REUSED)
            return open(principal, job, granted, admittedEndUser).also { opened = true }
        } finally {
            // The window is closed: from here the row (or the refusal) is the only authority an abort consults, so
            // the in-flight start's marker is removed on every exit AFTER its registration (#356) — a refusal before
            // the marker exists never touches it. A refresh that fails after an abort was already recorded leaves
            // its TTL'd flag behind — inert, the id is single-use.
            // The held slot (#1136) first, in memory and unable to fail: a leaked one would sit in the budgets for
            // ever. Then the admission: the place is the scarce thing, the marker is TTL'd — a fault in the store's
            // clear that is not a DataAccessException must not skip the close (356 merge follow-up).
            if (!opened) streams.release(held) // the held slot comes back on every exit that did not open (#1136)
            if (!opened) admitted?.close() // nothing was started: every place taken comes back
            if (markerRegistered) startMarkers.clear(workspaceId, principal.userId, request.refreshId)
        }
    }

    /**
     * Holds this start's stream slot (#1136) before any costly work, counted with the ADMITTED id: a caller that names
     * an end user rides the person's budget even on a plain board. A refresh id that already holds a slot is a replay
     * of a start still in flight (the row check cannot see it yet) — the reused-id 400, and the first start's slot and
     * marker are not this caller's to touch.
     */
    private fun reserve(
        principal: AuthenticatedPrincipal,
        endUserId: EndUserId?,
        refreshId: UUID,
    ): RefreshStreamReservation =
        when (val result = streams.reserve(principal, endUserId, refreshId)) {
            is ReservationResult.Reserved -> {
                result.reservation
            }

            is ReservationResult.AtLimit -> {
                metrics.refused(result.scope.metricReason())
                throw ApiErrors.streamLimitExceeded(result.scope, result.limit)
            }

            ReservationResult.AlreadyInFlight -> {
                throw RuntimeRequests.bad("refresh_id", RuntimeRequests.REUSED)
            }
        }

    /** Runs the resolved dashboard test without opening a dashboard stream. */
    internal suspend fun testRefresh(test: DashboardTestRefresh): Any = testExecution.run(test)

    internal fun stopTestRefresh(id: UUID) {
        if (abortSignal.owns(id)) abortSignal.triggerLocal(id)
    }

    /**
     * Marks this start as in flight so an abort arriving before the row is honoured (#356). A principal at the
     * marker bound — more starts in flight than their stream cap — is refused the saturated 429: the bound stays
     * exact, no start ever loses its own abort authorization to a newer one. A start of an id ALREADY in flight
     * (a replayed request; the row check above cannot see it, no row exists yet) is the reused-id 400: the first
     * start keeps its marker and its abort (356 merge follow-up).
     */
    private fun registerStartMarker(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        resolved: ResolvedDashboard,
        request: RefreshRequest,
        perPrincipalLimit: Int,
    ) {
        val registration =
            startMarkers.register(
                RefreshStartMarker(
                    workspaceId = workspaceId,
                    refreshId = request.refreshId,
                    principalUserId = principal.userId,
                    instanceId = request.instanceId,
                    dashboardId = resolved.served.record.id,
                ),
                ttlSeconds = (config.maxRefreshSeconds + FLAG_GRACE_SECONDS).toLong(),
                perPrincipalLimit = perPrincipalLimit,
            )
        when (registration) {
            StartMarkerRegistration.REGISTERED -> Unit
            StartMarkerRegistration.AT_BOUND -> throw refused()
            StartMarkerRegistration.ALREADY_IN_FLIGHT -> throw RuntimeRequests.bad("refresh_id", RuntimeRequests.REUSED)
        }
    }

    /**
     * #1124 D4(d) at runtime — the served version reads the end user when any pinned source's executable release
     * declares `end_user_id`, or (#1135) the pinned set's queries bind it: the validator's one pure answer over the
     * resolved releases and the set's reading. Every release resolved here; an UNDECIDED set makes the answer unknown,
     * which demands the header as a reader would (its evaluation is refused by [refuseUndecided]).
     */
    internal fun requiresEndUser(
        principal: AuthenticatedPrincipal,
        resolved: ResolvedDashboard,
    ): Boolean = requiresEndUser(resolved, setPreflight(principal, resolved)?.reading)

    internal fun requiresEndUser(
        resolved: ResolvedDashboard,
        setReading: EndUserReading?,
    ): Boolean {
        val releases = resolved.sources.values.map { it.executable.pipeline.parameters.keys }
        val set = if (setReading == null) emptyList() else listOf(DashboardValidator.setPinOf(ParameterSetFacts.readsEndUser(setReading)))
        return DashboardValidator.readsEndUser(releases + set) != false
    }

    internal fun auditViewAs(
        principal: AuthenticatedPrincipal,
        job: RefreshJob,
        id: EndUserId?,
        allowed: Boolean = EndUserHeader.mayViewAs(principal),
    ) {
        if (id == null || !allowed) return
        audit.log(
            event = DashboardAuditEvents.VIEW_AS,
            userId = principal.userId,
            keyId = principal.keyId,
            details =
                mapOf(
                    "workspace_id" to job.workspaceId.toString(),
                    "dashboard_id" to job.dashboardId.toString(),
                    "dashboard_version" to job.dashboardVersion,
                    "end_user_id" to id.value,
                ),
        )
    }

    /**
     * #1135 D3 — the pinned set's preflight (its reading and the template read the evaluation renders from, r3 F1), or
     * null when the dashboard pins no set. Made once per request: the header's decision and every evaluation of the
     * request use the same one.
     */
    private fun setPreflight(
        principal: AuthenticatedPrincipal,
        resolved: ResolvedDashboard,
    ): SetPreflight? = resolved.set?.let { setReadings.preflight(principal.requireWorkspace().id, it.body) }

    /** #1135 D3 — a set whose reading is undecided is never evaluated: refused before any selector starts. */
    private fun refuseUndecided(setReading: EndUserReading?) {
        if (setReading == EndUserReading.UNDECIDED) throw SetEndUser.required(SetEndUser.REASON_UNDECIDED)
    }

    /** The planner's view of the id: the value and the sources whose pinned release declares `end_user_id`. */
    internal fun endUserArgument(
        resolved: ResolvedDashboard,
        id: EndUserId?,
    ): EndUserArgument =
        EndUserArgument(
            id = id?.value,
            readers =
                resolved.sources
                    .filterValues { EndUserParameter.NAME in it.executable.pipeline.parameters }
                    .keys,
        )

    private fun evaluatedValues(
        principal: AuthenticatedPrincipal,
        resolved: ResolvedDashboard,
        request: RefreshRequest,
        preflight: SetPreflight?,
        endUser: EndUserId?,
    ): Map<String, JsonNode?> {
        val set = resolved.set ?: return emptyMap()
        refuseUndecided(preflight?.reading)
        return valuesOf(
            evaluator.evaluateBlocking(
                principal.requireWorkspace().id,
                set,
                request.selections,
                evaluationAttempt(principal, request),
                EvaluationScope(preflight, endUser?.let { EndUserBind(it.value) }),
            ),
        )
    }

    internal suspend fun evaluateTest(
        test: DashboardTestRefresh,
        endUser: EndUserId?,
    ): EvaluateResponse? {
        val set = test.resolved.set ?: return null
        val principal = test.ctx.principal
        refuseUndecided(test.preflight?.reading)
        return evaluator.evaluate(
            principal.requireWorkspace().id,
            set,
            test.request.selections,
            evaluationAttempt(principal, test.request),
            scope =
                EvaluationScope(
                    test.preflight,
                    endUser?.let { EndUserBind(it.value) },
                    test.lifetime::worker,
                    test.pins.templates::check,
                    test.lifetime::parameter,
                ),
        )
    }

    /** The refresh ID joins the evaluation history with the refresh row (#376). */
    private fun evaluationAttempt(
        principal: AuthenticatedPrincipal,
        request: RefreshRequest,
    ): EvaluationAttempt =
        EvaluationAttempt.of(
            EvaluationCaller.DASHBOARD,
            principal.userId,
            principal.keyId,
            correlationId = request.refreshId.toString(),
        )

    internal fun valuesOf(response: EvaluateResponse): Map<String, JsonNode?> {
        if (!response.valid) {
            val invalid = response.parameters.filter { it.state.errors.isNotEmpty() }.map { it.definition.name }
            throw ApiException(
                DashboardErrorCodes.BODY_INVALID,
                "The selections are not valid for this dashboard's parameters.",
                mapOf("path" to "selections", "reason" to "selections_invalid", "parameters" to invalid.take(MAX_ECHOED)),
            )
        }
        return response.parameters.associate { it.definition.name to EvaluateResponseJson.encode(it.definition, it.state.value) }
    }

    private fun admit(
        workspaceId: UUID,
        resolved: ResolvedDashboard,
        plan: RefreshPlan,
    ): Admission = runBlocking { admitSuspending(workspaceId, resolved, plan) }

    internal suspend fun admitSuspending(
        workspaceId: UUID,
        resolved: ResolvedDashboard,
        plan: RefreshPlan,
    ): Admission =
        when (val result = admission.admit(workspaceId, plan.invocations.size)) {
            is AdmissionResult.Admitted -> result.admission
            AdmissionResult.Busy -> throw refused()
            is AdmissionResult.NeverAdmissible -> throw neverAdmissible(workspaceId, resolved, result)
        }

    /** The instance is busy now — `details.reason = busy`; a retry after `Retry-After` may be admitted. */
    private fun refused(): ApiException {
        metrics.refused(DashboardMetrics.REASON_SATURATED)
        return ApiException(
            DashboardErrorCodes.REFRESH_SATURATED,
            "This instance has no room for another refresh right now. Try again shortly.",
            mapOf("retry_after_seconds" to retryAfterSeconds(), "reason" to REASON_BUSY),
        )
    }

    /**
     * #762 — the dashboard needs more distinct executions than a ceiling of this instance: no retry can admit it. The
     * code, status and `Retry-After` stay the frozen saturated 429 (pipeline-contract §13.23, additive only); the
     * `details` say `never_admissible` with the numbers and the key, and the server log says it once per attempt at
     * WARN — the operator's signal that a configuration key, not load, refuses this board.
     */
    private fun neverAdmissible(
        workspaceId: UUID,
        resolved: ResolvedDashboard,
        result: AdmissionResult.NeverAdmissible,
    ): ApiException {
        metrics.refused(DashboardMetrics.REASON_NEVER_ADMISSIBLE)
        log.warn(
            "event=dashboard.refresh_never_admissible workspace_id={} dashboard_id={} invocations={} ceiling={} key={}",
            workspaceId,
            resolved.served.record.id,
            result.executions,
            result.ceiling,
            result.key,
        )
        return ApiException(
            DashboardErrorCodes.REFRESH_SATURATED,
            "This dashboard needs ${result.executions} distinct executions per refresh, and this instance admits at most " +
                "${result.ceiling} (${result.key}). It is never admissible here until an operator raises that setting.",
            mapOf(
                "retry_after_seconds" to retryAfterSeconds(),
                "reason" to REASON_NEVER_ADMISSIBLE,
                "invocations" to result.executions,
                "ceiling" to result.ceiling,
                "key" to result.key,
            ),
        )
    }

    /** What `Retry-After` says: as long as a refresh waits for room, and at least a second. */
    internal fun retryAfterSeconds(): Int = maxOf(config.maxWaitSeconds, 1)

    /** Opens the stream, registers the abort places and starts the engine; the engine ends the row whatever happens. */
    @Suppress("TooGenericExceptionCaught") // Release the admission and close the stream for every failed start.
    private fun open(
        principal: AuthenticatedPrincipal,
        job: RefreshJob,
        admitted: Admission,
        endUserId: EndUserId?,
    ): SseEmitter {
        val stream =
            try {
                // The opened stream carries the ADMITTED end user's id (#1136): the reservation this start held is
                // absorbed here, one refresh, one counted entry — the same identity reserve counted, byte for byte.
                streams.open(job.refreshId, principal, streamAuthority, endUserId).also {
                    abortSignal.register(job.refreshId)
                    auditViewAs(principal, job, endUserId)
                }
            } catch (failure: Throwable) {
                cleanFailedStart(job.refreshId, failure)
                throw failure
            }
        val ports =
            RefreshPorts(
                events = stream,
                ledger = RepositoryRefreshLedger(refreshes),
                audit = AuditingRefreshAudit(audit, refreshes),
                abort = abortSignal,
                canceller = canceller,
            )
        scope.launch {
            val began = System.nanoTime()
            try {
                val result = engine.run(job, ports)
                metrics.refreshEnded(result.status, Duration.ofNanos(System.nanoTime() - began))
            } catch (_: CancellationException) {
                // The process is stopping: the engine has already closed the row under NonCancellable.
            } finally {
                admitted.close()
                abortSignal.forget(job.refreshId)
            }
        }
        return stream.emitter
    }

    private fun cleanFailedStart(
        refreshId: UUID,
        failure: Throwable,
    ) {
        runCatching { streams.close(refreshId) }.onFailure(failure::addSuppressed)
        runCatching { abortSignal.forget(refreshId) }.onFailure(failure::addSuppressed)
        runCatching { refreshes.finish(refreshId, RefreshStatus.FAILED, "{}") }.onFailure(failure::addSuppressed)
    }

    // ---- POST /runtime/refreshes/{refresh_id}/abort -------------------------------------------------------

    /**
     * Aborts a RUNNING refresh the caller owns (their principal AND their client instance) — or any, with
     * `execution.cancel_all`. Answers without waiting: the flag is written for the owning instance, the local trigger is
     * pulled when this IS the owner, and every execution the refresh has started is cancelled through the executor's own
     * path. An abort that arrives while the refresh is still STARTING — no row yet, but an in-flight start marker
     * matching the caller (same workspace and dashboard, their principal AND instance, or `execution.cancel_all`,
     * #356) — records the intent under the id the same way, and the engine ends the refresh ABORTED at job start.
     * Anything else — no such refresh, another dashboard's, someone else's, one that already finished — is the
     * same `dashboard.refresh.not_found`, so an id proves nothing about a refresh the caller may not touch.
     */
    internal fun abort(
        principal: AuthenticatedPrincipal,
        id: UUID,
        refreshId: UUID,
        request: AbortRequest,
        version: Int? = null,
    ) {
        requireSessionForVersion(principal, version)
        requireServedVersion(principal, id, version)
        val workspaceId = principal.requireWorkspace().id
        val record = refreshes.find(workspaceId, refreshId)
        val mine = record != null && owns(principal, record) && record.instanceId == request.instanceId
        val abortable = record != null && record.dashboardId == id && record.status == RefreshStatus.RUNNING
        when {
            abortable && (mine || principal.holds(Permission.EXECUTION_CANCEL_ALL)) -> {
                abortFlags.request(refreshId, ttlSeconds = abortFlagTtlSeconds())
                if (abortSignal.owns(refreshId)) abortSignal.triggerLocal(refreshId)
                refreshes.linksOf(refreshId).map { it.executionId }.distinct().forEach {
                    runCatching { cancellation.cancel(it, AbortReason.CANCELLED) }
                        .onFailure { e ->
                            log.warn(
                                "event=dashboard.refresh_abort_cancel_failed refresh_id={} error={}",
                                refreshId,
                                e.javaClass.simpleName,
                            )
                        }
                }
            }

            // No row (or not abortable): only a truly absent row can still be a start in flight — a finished
            // or foreign-dashboard row is 404 exactly as before, never rescued by a marker (#356).
            record == null && abortStarting(principal, id, workspaceId, refreshId, request) -> {
                abortFlags.request(refreshId, ttlSeconds = abortFlagTtlSeconds())
                // The row may have landed on THIS instance between the row read and the marker read: then the
                // stream is running here and the local trigger spares it the remote poll (356 merge follow-up).
                if (abortSignal.owns(refreshId)) abortSignal.triggerLocal(refreshId)
            }

            else -> {
                throw refreshNotFound(refreshId)
            }
        }
    }

    private fun abortFlagTtlSeconds(): Long = (config.maxRefreshSeconds + FLAG_GRACE_SECONDS).toLong()

    /** True when the caller's own start of this id is still in flight for this dashboard; the intent is then recorded. */
    private fun abortStarting(
        principal: AuthenticatedPrincipal,
        id: UUID,
        workspaceId: UUID,
        refreshId: UUID,
        request: AbortRequest,
    ): Boolean {
        val starting = startMarkers.find(workspaceId, refreshId)?.takeIf { it.dashboardId == id } ?: return false
        return principal.holds(Permission.EXECUTION_CANCEL_ALL) ||
            (starting.principalUserId == principal.userId && starting.instanceId == request.instanceId)
    }

    // ---- GET /refreshes, GET /refreshes/{refresh_id} ------------------------------------------------------

    fun listRefreshes(
        principal: AuthenticatedPrincipal,
        id: UUID,
        offset: Int?,
        limit: Int?,
    ): PagedData<ObjectNode> {
        val workspaceId = principal.requireWorkspace().id
        requireVisible(principal, id)
        val page = Pagination.clampOffset(offset)
        val size = Pagination.clampLimit(limit)
        val keyId = principal.keyId
        val readAll = principal.holds(Permission.EXECUTION_READ_ALL)
        // A key's own refreshes are ITS rows (`principal_key_id`); the identity id matches none of
        // them (V43's CHECK keeps exactly one non-null), so a key owner filter is the KEY — every
        // end user behind the key sees the key's budget's refreshes, which is the documented
        // one-key-one-budget shape (auth.md §7.7, dashboards.md §6.5).
        val ownerUserId = principal.userId.takeUnless { readAll || keyId != null }
        val ownerKeyId = keyId.takeUnless { readAll }
        val items =
            refreshes.list(workspaceId, id, ownerUserId, ownerKeyId, size, page).map {
                RuntimeViews.refresh(it, null, showExecutions = false)
            }
        return PagedData(items, Pagination.of(page, size, refreshes.count(workspaceId, id, ownerUserId, ownerKeyId), items.size))
    }

    fun getRefresh(
        principal: AuthenticatedPrincipal,
        id: UUID,
        refreshId: UUID,
    ): ObjectNode {
        val workspaceId = principal.requireWorkspace().id
        requireVisible(principal, id)
        val record = refreshes.find(workspaceId, refreshId)?.takeIf { it.dashboardId == id } ?: throw refreshNotFound(refreshId)
        if (!owns(principal, record) && !principal.holds(Permission.EXECUTION_READ_ALL)) throw refreshNotFound(refreshId)
        val showExecutions = principal.holds(Permission.EXECUTION_READ)
        return RuntimeViews.refresh(record, if (showExecutions) refreshes.linksOf(refreshId) else null, showExecutions)
    }

    // ---- shared --------------------------------------------------------------------------------------------

    /**
     * Whose refresh row is this caller's: a session owns by its person (`principal_user_id`), a
     * key by its credential (`principal_key_id` — V43's CHECK keeps exactly one non-null, so a
     * key's identity id never appears in the user column). The abort's per-instance rule and the
     * refreshes reads both ask here, so a host relaying the runtime routes cannot let one end
     * user of a shared key abort or read another's refresh — but two users of the SAME key DO
     * share the key's rows (§6.5's one-key-one-budget note).
     */
    private fun owns(
        principal: AuthenticatedPrincipal,
        record: RefreshRecord,
    ): Boolean {
        val keyId = principal.keyId
        return if (keyId != null) {
            record.principalKeyId == keyId
        } else {
            record.principalUserId == principal.userId
        }
    }

    private fun resolve(
        principal: AuthenticatedPrincipal,
        id: UUID,
        version: Int? = null,
    ): ResolvedDashboard {
        requireSessionForVersion(principal, version)
        return resolver.resolve(principal.requireWorkspace().id, lens.viewFor(principal).dashboards, id, version)
    }

    /**
     * A version NAMED on a runtime route is the draft preview's context (#369 R2): the page is session-authenticated
     * (§6.3), and a version parameter would hand a key a second, versioned credential for the same principal — so a
     * `dashboard` key naming one is refused here, the kind's own code, before anything is looked up.
     */
    private fun requireSessionForVersion(
        principal: AuthenticatedPrincipal,
        version: Int?,
    ) {
        if (version != null && principal.keyId != null) {
            throw ApiException(
                DashboardErrorCodes.KEY_KIND_REFUSED,
                "A dashboard key may not name a dashboard version — the version routes are the preview page's, a session's.",
                mapOf("reason" to "version_is_session_only"),
            )
        }
    }

    /**
     * The version a route names must resolve for this caller (#369 R2): absent, DISCARDED, or hidden under a
     * narrowing lens is the family's 404 naming the version they named. Null names nothing — today's read.
     */
    private fun requireServedVersion(
        principal: AuthenticatedPrincipal,
        id: UUID,
        version: Int?,
    ) {
        if (version == null) return
        dashboards.findServedVersion(principal.requireWorkspace().id, lens.viewFor(principal).dashboards, id, version)
            ?: throw ArtifactFamily.DASHBOARD.notFound(id.toString(), version)
    }

    /** The dashboard exists for the caller — the lens hides a dashboard from the list of its own refreshes too. */
    private fun requireVisible(
        principal: AuthenticatedPrincipal,
        id: UUID,
    ) {
        dashboards.findWorking(principal.requireWorkspace().id, lens.viewFor(principal).dashboards, id)
            ?: throw ArtifactFamily.DASHBOARD.notFound(id.toString())
    }

    private fun requireCurrent(
        resolved: ResolvedDashboard,
        presented: String,
    ) {
        if (presented != resolved.configurationId) {
            throw ApiException(
                DashboardErrorCodes.RUNTIME_CONFIGURATION_STALE,
                "This dashboard changed while it was open. Reload it and try again.",
                mapOf("configuration_id" to resolved.configurationId),
            )
        }
    }

    private fun refreshNotFound(refreshId: UUID) =
        ApiException(
            DashboardErrorCodes.REFRESH_NOT_FOUND,
            "Refresh '$refreshId' not found.",
            mapOf("refresh_id" to refreshId.toString()),
        )

    private companion object {
        const val MAX_ECHOED = 20

        /** How long past its refresh's longest deadline an abort flag may live — the poll's slack, no more. */
        const val FLAG_GRACE_SECONDS = 60

        /** The saturated 429's `details.reason` (#762, pipeline-contract §13.23): busy now, or never on this instance. */
        const val REASON_BUSY = "busy"
        const val REASON_NEVER_ADMISSIBLE = "never_admissible"
    }
}

/** The refusal metric's reason per budget scope (#1136 D4), beside the legacy `stream_limit`. No id in any tag. */
private fun StreamLimitScope.metricReason(): String =
    when (this) {
        StreamLimitScope.USER -> DashboardMetrics.REASON_STREAM_LIMIT
        StreamLimitScope.END_USER -> DashboardMetrics.REASON_STREAM_LIMIT_END_USER
        StreamLimitScope.KEY -> DashboardMetrics.REASON_STREAM_LIMIT_KEY
    }
