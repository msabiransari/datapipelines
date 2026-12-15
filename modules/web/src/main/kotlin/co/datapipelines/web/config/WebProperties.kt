package co.datapipelines.web.config

import co.datapipelines.executor.ErrorDetail
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.RetentionBinding
import co.datapipelines.executor.WorkspaceResultBudget
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.pipeline.ResultRetentionProfile
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.SupportedPresentationLocales
import co.datapipelines.typesystem.body.StructuredBodyLimits
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The `datapipelines.sse.*` keys ([Configuration §3.6](../../../../../../../docs/configuration.md)).
 *
 * Defaults here MUST equal the defaults in configuration.md §3.6 — that document is the single
 * authority, and a binding class that quietly disagrees with it is a second authority.
 * `WebPropertiesSpecDriftTest` parses the §3.6/§3.7 tables and fails the build on any divergence.
 */
@ConfigurationProperties(prefix = "datapipelines.sse")
data class SseProperties(
    /** `heartbeat-interval-seconds` — SSE comment interval (rest-api §6.6). */
    val heartbeatIntervalSeconds: Long = 15,
    /** `disconnect-grace-seconds` — grace before a disconnected stream cancels its run (§6.8). */
    val disconnectGraceSeconds: Long = 30,
    /** `max-streams-per-user` — concurrent SSE streams per user (§12.1). */
    val maxStreamsPerUser: Int = 50,
    /**
     * `max-streams-per-end-user` — concurrent dashboard refresh streams counted per (caller, end user) pair
     * (#1136, rest-api §12.1). A stream is counted here when its request carried a well-formed end user's id
     * from a caller that may send one. For a `dashboard` key this and [maxStreamsPerDashboardKey] replace
     * [maxStreamsPerUser]; a "View as" member has this one AND [maxStreamsPerUser].
     */
    val maxStreamsPerEndUser: Int = 6,
    /**
     * `max-streams-per-dashboard-key` — concurrent dashboard refresh streams for one `dashboard` key as a
     * whole, across every end user it names (#1136, rest-api §12.1).
     */
    val maxStreamsPerDashboardKey: Int = 500,
) {
    init {
        require(heartbeatIntervalSeconds > 0) { "datapipelines.sse.heartbeat-interval-seconds must be > 0" }
        require(disconnectGraceSeconds >= 0) { "datapipelines.sse.disconnect-grace-seconds must be >= 0" }
        require(maxStreamsPerUser > 0) { "datapipelines.sse.max-streams-per-user must be > 0" }
        require(maxStreamsPerEndUser in MIN_STREAMS_PER_END_USER..MAX_STREAMS_PER_END_USER) {
            "datapipelines.sse.max-streams-per-end-user must be in " +
                "$MIN_STREAMS_PER_END_USER..$MAX_STREAMS_PER_END_USER; got $maxStreamsPerEndUser"
        }
        require(maxStreamsPerDashboardKey in MIN_STREAMS_PER_DASHBOARD_KEY..MAX_STREAMS_PER_DASHBOARD_KEY) {
            "datapipelines.sse.max-streams-per-dashboard-key must be in " +
                "$MIN_STREAMS_PER_DASHBOARD_KEY..$MAX_STREAMS_PER_DASHBOARD_KEY; got $maxStreamsPerDashboardKey"
        }
    }

    private companion object {
        const val MIN_STREAMS_PER_END_USER = 1
        const val MAX_STREAMS_PER_END_USER = 1000
        const val MIN_STREAMS_PER_DASHBOARD_KEY = 1
        const val MAX_STREAMS_PER_DASHBOARD_KEY = 100_000
    }
}

/**
 * The `datapipelines.rate-limit.*` keys (Configuration §3.7).
 *
 * Both limits are **per user** — an API key draws from its owner's budget, so minting more keys
 * raises nothing (rest-api §12.1).
 */
@ConfigurationProperties(prefix = "datapipelines.rate-limit")
data class RateLimitProperties(
    /** `requests-per-second`. */
    val requestsPerSecond: Long = 100,
    /** `requests-per-minute`. */
    val requestsPerMinute: Long = 1000,
) {
    init {
        require(requestsPerSecond > 0) { "datapipelines.rate-limit.requests-per-second must be > 0" }
        require(requestsPerMinute > 0) { "datapipelines.rate-limit.requests-per-minute must be > 0" }
    }
}

/**
 * The `datapipelines.web.*` keys ([Configuration §3.31](../../../../../../../docs/configuration.md)) —
 * the platform's request limits (#279, pipeline-contract §13.21).
 *
 * The default here MUST equal the default in configuration.md §3.31 — that document is the
 * single authority, and a binding class that quietly disagrees with it is a second authority.
 * Both spellings read the constant from `pipeline-contract`'s [RequestLimits], so they cannot
 * drift from each other or from the MCP surface.
 */
@ConfigurationProperties(prefix = "datapipelines.web")
data class RequestLimitsProperties(
    /**
     * `max-request-bytes` — the request-body cap the [co.datapipelines.web.requestlimits.RequestBodyCapFilter]
     * enforces on both JSON surfaces (`/api/v1` and `/mcp`), refused with
     * `413 request.body_too_large` before any parser reads the body.
     */
    val maxRequestBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
) {
    init {
        require(maxRequestBytes in RequestLimits.MIN_REQUEST_BYTES..RequestLimits.MAX_REQUEST_BYTES) {
            "datapipelines.web.max-request-bytes must be in " +
                "${RequestLimits.MIN_REQUEST_BYTES}..${RequestLimits.MAX_REQUEST_BYTES}; got $maxRequestBytes"
        }
    }
}

/**
 * Local per-workspace storage and concurrency limits (`datapipelines.result.workspace-budgets.*`, #1287).
 *
 * Nullable constructor parameters ensure a YAML entry that omits a leaf is detected and refused
 * rather than silently defaulted.
 */
data class WorkspaceBudgetProperties(
    val maxBytes: Long? = null,
    val maxConcurrentFills: Int? = null,
    val maxResults: Int? = null,
) {
    fun toDomain(key: String): WorkspaceResultBudget {
        val bytes = requireNotNull(maxBytes) { "datapipelines.result.workspace-budgets.$key.max-bytes is required" }
        val fills = requireNotNull(maxConcurrentFills) { "datapipelines.result.workspace-budgets.$key.max-concurrent-fills is required" }
        val results = requireNotNull(maxResults) { "datapipelines.result.workspace-budgets.$key.max-results is required" }
        require(bytes > 0) { "datapipelines.result.workspace-budgets.$key.max-bytes must be positive" }
        require(fills > 0) { "datapipelines.result.workspace-budgets.$key.max-concurrent-fills must be positive" }
        require(results > 0) { "datapipelines.result.workspace-budgets.$key.max-results must be positive" }
        return WorkspaceResultBudget(maxBytes = bytes, maxConcurrentFills = fills, maxResults = results)
    }
}

/**
 * Local retention approval for one workspace and exact pipeline name (`datapipelines.result.retention-bindings.*.*`, #1287).
 *
 * Nullable constructor parameters ensure a YAML entry that omits a required leaf (`data-class`,
 * `allowed-profiles`) is detected and refused rather than silently defaulted.
 */
data class RetentionBindingProperties(
    val dataClass: String? = null,
    val allowedProfiles: List<String>? = null,
    val bodyHash: String? = null,
    val expiresAt: String? = null,
) {
    fun toDomain(
        workspaceKey: String,
        pipelineName: String,
    ): RetentionBinding {
        val prefix = "datapipelines.result.retention-bindings.[$workspaceKey].[$pipelineName]"
        val cls = dataClass?.trim()
        require(!cls.isNullOrEmpty()) { "$prefix.data-class is required and must be nonblank" }
        val rawProfiles = allowedProfiles
        require(!rawProfiles.isNullOrEmpty()) { "$prefix.allowed-profiles is required and must be nonempty" }
        val profiles =
            rawProfiles
                .map { raw ->
                    ResultRetentionProfile.fromWireOrNull(raw)
                        ?: throw IllegalArgumentException(
                            "$prefix.allowed-profiles contains unknown or wrong-case profile; " +
                                "allowed: ${ResultRetentionProfile.WIRE_VALUES}",
                        )
                }.toSet()
        val pin =
            bodyHash?.let { hash ->
                require(hash.isNotBlank()) { "$prefix.body-hash must be nonblank when supplied" }
                hash.trim()
            }
        val deadline =
            expiresAt?.let { raw ->
                runCatching { Instant.parse(raw.trim()) }.getOrElse {
                    throw IllegalArgumentException("$prefix.expires-at must be an ISO-8601 UTC instant")
                }
            }
        return RetentionBinding(dataClass = cls, allowedProfiles = profiles, bodyHash = pin, expiresAt = deadline)
    }
}

/** Safe time arithmetic and ordering rules for `datapipelines.result.retention.*` (#1287). */
object ResultRetentionBounds {
    val MAX_DEADLINE: Instant = Instant.parse("9999-12-31T23:59:59Z")
    const val MAX_SAFE_DURATION_SECONDS: Long = 3_153_600_000L

    fun validateDurations(
        retention: Map<ResultRetentionProfile, Long>,
        now: Instant = Instant.now(),
    ): List<String> {
        val violations = mutableListOf<String>()
        ResultRetentionProfile.entries.forEach { profile ->
            val seconds = retention[profile]
            val key = "datapipelines.result.retention.${profile.wire.lowercase()}"
            when {
                seconds == null -> {
                    violations += "$key must be set"
                }

                seconds <= 0L -> {
                    violations += "$key must be > 0; got $seconds"
                }

                seconds > MAX_SAFE_DURATION_SECONDS -> {
                    violations += "$key exceeds safe time arithmetic bound"
                }

                runCatching { now.plusSeconds(seconds) }.getOrNull()?.let { !it.isAfter(MAX_DEADLINE) } != true -> {
                    violations += "$key produces a deadline beyond safe UTC bounds"
                }
            }
        }
        if (violations.isEmpty()) {
            val ordered = ResultRetentionProfile.entries.map { it to retention.getValue(it) }
            ordered.zipWithNext().forEach { (low, high) ->
                if (low.second >= high.second) {
                    violations +=
                        "datapipelines.result.retention must be strictly increasing: " +
                        "${low.first.wire} (${low.second}) < ${high.first.wire} (${high.second}) failed"
                }
            }
        }
        return violations
    }

    const val DEFAULT_WORKSPACE_BUDGET_MULTIPLIER: Long = ResultConfig.DEFAULT_WORKSPACE_BUDGET_MULTIPLIER

    val WIRE_PROFILE_NAMES: List<String> = ResultRetentionProfile.WIRE_VALUES

    fun isValidWireProfile(name: String): Boolean = ResultRetentionProfile.fromWireOrNull(name) != null

    fun validateRawDurations(raw: Map<String, String?>): List<String> {
        if (raw.isEmpty()) return emptyList()
        val violations = mutableListOf<String>()
        val parsed = linkedMapOf<ResultRetentionProfile, Long>()
        raw.forEach { (key, value) ->
            val profile = ResultRetentionProfile.fromWireOrNull(key.trim().uppercase())
            if (profile == null) {
                violations +=
                    "datapipelines.result.retention.$key is not a known profile; allowed: ${ResultRetentionProfile.WIRE_VALUES}."
            } else {
                val seconds = value?.trim()?.toLongOrNull()
                if (seconds == null) {
                    violations +=
                        "datapipelines.result.retention.$key must be a positive 64-bit integer number of seconds."
                } else {
                    parsed[profile] = seconds
                }
            }
        }
        if (parsed.size == ResultRetentionProfile.entries.size) {
            violations += validateDurations(parsed)
        } else {
            val missing = ResultRetentionProfile.entries.filterNot { it in parsed }.map { it.wire.lowercase() }
            if (missing.isNotEmpty()) {
                violations += "datapipelines.result.retention is missing profile(s): $missing."
            }
        }
        return violations
    }

    fun isValidWorkspaceKey(key: String): Boolean = key == ResultConfig.DEFAULT_BUDGET_KEY || runCatching { UUID.fromString(key) }.isSuccess
}

/**
 * The `datapipelines.result.*` keys (Configuration §3.5).
 *
 * Bound here and projected onto `dag`'s [co.datapipelines.executor.ResultConfig], which is a plain
 * data class by design: the executor takes already-resolved values and never reads configuration
 * itself. Keeping the binding in `web` is what makes that separation real.
 */
@ConfigurationProperties(prefix = "datapipelines.result")
data class ResultProperties(
    val ttlDefaultSeconds: Long = 300,
    val ttlMinSeconds: Long = 60,
    val ttlMaxSeconds: Long = 3600,
    val maxSizeBytes: Long = 104_857_600,
    val pageSizeRows: Int = 1000,
    val pageMaxRows: Int = 100_000,
    val extendedEnabled: Boolean = false,
    val retention: Map<ResultRetentionProfile, Long> = ResultConfig.DEFAULT_RETENTION_DURATIONS,
    val workspaceBudgets: Map<String, WorkspaceBudgetProperties> = emptyMap(),
    val retentionBindings: Map<String, Map<String, RetentionBindingProperties>> = emptyMap(),
) {
    init {
        // configuration.md §7 — the validator asserts exactly this ordering at startup.
        require(ttlMinSeconds <= ttlDefaultSeconds && ttlDefaultSeconds <= ttlMaxSeconds) {
            "datapipelines.result: ttl-min-seconds <= ttl-default-seconds <= ttl-max-seconds must hold"
        }
        require(pageSizeRows in 1..pageMaxRows) {
            "datapipelines.result.page-size-rows must be in 1..page-max-rows"
        }
        require(maxSizeBytes > 0) { "datapipelines.result.max-size-bytes must be > 0" }
        require(maxSizeBytes <= Long.MAX_VALUE / ResultConfig.DEFAULT_WORKSPACE_BUDGET_MULTIPLIER) {
            "datapipelines.result.max-size-bytes overflows default workspace byte budget (4x cap)"
        }
        ResultRetentionBounds.validateDurations(retention).firstOrNull()?.let { throw IllegalArgumentException(it) }
        workspaceBudgets.forEach { (key, entry) ->
            require(ResultRetentionBounds.isValidWorkspaceKey(key)) {
                "datapipelines.result.workspace-budgets key '$key' must be 'default' or a workspace UUID"
            }
            entry.toDomain(key)
        }
        retentionBindings.forEach { (workspaceKey, pipelines) ->
            require(runCatching { UUID.fromString(workspaceKey) }.isSuccess) {
                "datapipelines.result.retention-bindings key '$workspaceKey' must be a workspace UUID"
            }
            pipelines.forEach { (pipelineName, binding) ->
                require(pipelineName.isNotBlank()) {
                    "datapipelines.result.retention-bindings.[$workspaceKey] contains a blank pipeline name"
                }
                binding.toDomain(workspaceKey, pipelineName)
            }
        }
    }

    /** Projects validated Spring properties onto `dag`'s configuration-free [ResultConfig]. */
    fun toResultConfig(): ResultConfig =
        ResultConfig(
            ttlDefaultSeconds = ttlDefaultSeconds,
            ttlMinSeconds = ttlMinSeconds,
            ttlMaxSeconds = ttlMaxSeconds,
            maxSizeBytes = maxSizeBytes,
            pageSizeRows = pageSizeRows,
            pageMaxRows = pageMaxRows,
            retentionDurations = retention.toMap(),
            extendedEnabled = extendedEnabled,
            workspaceBudgets = workspaceBudgets.mapValues { (key, entry) -> entry.toDomain(key) },
            retentionBindings =
                retentionBindings.entries.associate { (wsKey, pipelines) ->
                    UUID.fromString(wsKey) to pipelines.mapValues { (name, binding) -> binding.toDomain(wsKey, name) }
                },
        )
}

/**
 * The `datapipelines.endpoints.*` keys (Configuration §3.22) — published endpoints, the
 * `GET /api/{category}/{version}/{path}` surface (rest-api §19, R-EP5).
 *
 * Only the timeout bounds live here. The design's fourth value, "page-rows-max", is
 * deliberately NOT a key of its own: ruling R-EP4 makes `DP-Result-Page-Rows` **one
 * contract** across the endpoint and `POST /pipelines/{id}/execute`, and both clamp to
 * [ResultProperties.pageMaxRows]. A second key that had to equal the first would be a
 * second authority for one bound — the thing configuration.md §1 exists to prevent — and
 * an operator who retuned one and not the other would get two different clamps on one
 * documented header.
 *
 * `timeout-default-seconds` is what a publish that names no timeout gets;
 * min/max clamp every stored `published_endpoints.timeout_seconds` at write time (§5.5).
 */
@ConfigurationProperties(prefix = "datapipelines.endpoints")
data class EndpointsProperties(
    /** `timeout-default-seconds` — the timeout a publish that omits one is stored with. */
    val timeoutDefaultSeconds: Int = 30,
    /** `timeout-min-seconds` — the floor a published timeout is clamped up to. */
    val timeoutMinSeconds: Int = 1,
    /**
     * `timeout-max-seconds` — the ceiling a published timeout is clamped down to, and so the
     * longest a serve may block before it answers `202` and leaves the execution running.
     */
    val timeoutMaxSeconds: Int = 300,
    /**
     * `key-request-budget` (#224, configuration.md §3.22) — the per-key request budget the
     * serve path applies to EVERY `api_caller` key: at most [KeyRequestBudget.maxRequests]
     * requests per [KeyRequestBudget.windowSeconds], then `429 rate_limit.exceeded`. A public
     * key is a product property first (the demo key merely needs it first), so the budget is
     * not a demo-only knob. `max-requests: 0` turns it off — and with it the lake family's
     * endpoint publishing (#224 B5: the lake's endpoints pay S3 egress per run, so they are
     * published only when a budget stands behind them).
     */
    val keyRequestBudget: KeyRequestBudget = KeyRequestBudget(),
    /**
     * `mutations-enabled` (#1037/#1039, published-mutation-apis §7, configuration.md §3.22) —
     * whether the serve path may ADMIT a fresh non-GET request. Default OFF: a fresh mutation is
     * refused `503 endpoint.mutations_disabled` BEFORE any reservation or business work. It never
     * withholds an identical retry of an already admitted request or its polling, and never the
     * identity checks: route resolution, grants and the 404/405 discipline answer the same either way.
     */
    val mutationsEnabled: Boolean = false,
    /**
     * `mutation-start-window-seconds` (#1039, published-mutation-apis §4) — how long a published
     * mutation's reservation may stand with no execution row before an identical retry takes its
     * start claim over and starts the ORIGINAL pin under the original id (the admitting replica
     * died between reserving and recording). The execution row's primary key fences the run, so
     * this bounds only how long such a request waits, never whether it can run twice.
     */
    val mutationStartWindowSeconds: Long = 60,
    /**
     * `body-max-bytes` (#1038, published-mutation-apis §5, configuration.md §3.22) — the structured
     * request body's byte cap: the received entity's UTF-8 bytes on a published route (counted while
     * reading, chunked bodies included) and a fixture's canonical encoding on framework execute and
     * `pipelines_execute`. Independent of the `/api/v1` and `/mcp` request caps.
     */
    val bodyMaxBytes: Long = StructuredBodyLimits.DEFAULT_MAX_BYTES,
    /** `body-max-depth` (#1038) — the body's nesting cap, 1..64, the root container counting 1. */
    val bodyMaxDepth: Int = StructuredBodyLimits.DEFAULT_MAX_DEPTH,
    /**
     * `capture-window-seconds` (#1043, published-mutation-apis §6, configuration.md §3.22) — how long a runtime capture
     * window an administrator opens admits new executions, unless stopped early. A positive integer; the deadline is
     * fixed when the window opens, so a later change never extends an open window.
     */
    val captureWindowSeconds: Int = CaptureDurations.DEFAULT_WINDOW_SECONDS,
    /**
     * `capture-detail-retention-hours` (#1043) — how long a captured execution's private details live, from its
     * ADMISSION. A positive integer; the expiry is fixed at admission, so a later change never extends it.
     */
    val captureDetailRetentionHours: Int = CaptureDurations.DEFAULT_RETENTION_HOURS,
) {
    init {
        CaptureDurations.problems(captureWindowSeconds.toLong(), captureDetailRetentionHours.toLong()).firstOrNull()?.let {
            throw IllegalArgumentException(it)
        }
        require(bodyMaxBytes > 0) { "datapipelines.endpoints.body-max-bytes must be > 0" }
        require(bodyMaxDepth in 1..StructuredBodyLimits.MAX_DEPTH) {
            "datapipelines.endpoints.body-max-depth must be in 1..${StructuredBodyLimits.MAX_DEPTH}"
        }
        // configuration.md §7 — the validator asserts exactly this ordering at startup.
        require(timeoutMinSeconds <= timeoutDefaultSeconds && timeoutDefaultSeconds <= timeoutMaxSeconds) {
            "datapipelines.endpoints: timeout-min-seconds <= timeout-default-seconds <= timeout-max-seconds must hold"
        }
        require(timeoutMinSeconds > 0) { "datapipelines.endpoints.timeout-min-seconds must be > 0" }
        require(mutationStartWindowSeconds > 0) { "datapipelines.endpoints.mutation-start-window-seconds must be > 0" }
    }

    /** The §5.5 clamp a publish applies to a requested timeout. */
    fun clampTimeout(requested: Int): Int = requested.coerceIn(timeoutMinSeconds, timeoutMaxSeconds)

    /** The structured request-body bounds every body-accepting surface decodes with (#1038). */
    fun bodyLimits(): StructuredBodyLimits = StructuredBodyLimits(maxBytes = bodyMaxBytes, maxDepth = bodyMaxDepth)

    /** True when the serve path's per-key budget is active (`max-requests` > 0). */
    val keyRequestBudgetActive: Boolean get() = keyRequestBudget.maxRequests > 0
}

/** The `datapipelines.endpoints.key-request-budget.*` values (#224) — see [EndpointsProperties]. */
data class KeyRequestBudget(
    /** `window-seconds` — the fixed window every key's counter rolls over on. */
    val windowSeconds: Int = 60,
    /**
     * `max-requests` — the most requests one `api_caller` key may serve per window. Zero is
     * off: the budget never answers 429 and the lake family's endpoints are not published.
     */
    val maxRequests: Int = 60,
) {
    init {
        require(windowSeconds > 0) { "datapipelines.endpoints.key-request-budget.window-seconds must be > 0" }
        require(maxRequests >= 0) {
            "datapipelines.endpoints.key-request-budget.max-requests must be >= 0 (zero = the budget is off)"
        }
    }
}

/**
 * The `datapipelines.executor.*` keys (Configuration §3.2), plus the two values
 * [co.datapipelines.executor.ExecutorConfig] needs that live in other namespaces:
 * `datapipelines.staging.h2.max-memory-mb` (§3.3) and `datapipelines.sse.heartbeat-interval-seconds`
 * (§3.6, the cancel-flag poll interval).
 */
@ConfigurationProperties(prefix = "datapipelines.executor")
data class ExecutorProperties(
    val maxParallelNodes: Int = 4,
    val maxConcurrentExecutionsPerUser: Int = 10,
    /**
     * `max-concurrent-executions-per-instance` — the instance-wide execution-slot ceiling
     * (050/R2: the limit is per JVM; N replicas admit N × this in total). Before 050 this
     * was named `-global`, which was false at N > 1 — the slot counter was always per JVM.
     */
    val maxConcurrentExecutionsPerInstance: Int = 100,
    /**
     * The deprecated `max-concurrent-executions-global` alias (050/R2, one release). Nullable
     * so "unset" is distinguishable: the alias binds ONLY when an operator still sets it —
     * application.yml no longer defines it. Resolution and the §7 WARN/refusal live in
     * `ConfigValidator` + [effectiveMaxConcurrentExecutionsPerInstance].
     */
    @Deprecated("Use max-concurrent-executions-per-instance; removed next release (050/R2)")
    val maxConcurrentExecutionsGlobal: Int? = null,
    val nodeQueryTimeoutSeconds: Int = 60,
    val executionTimeoutSeconds: Long = 600,
    /** `node-timeout-seconds` (108) — the per-node WALL-CLOCK deadline the executor enforces. */
    val nodeTimeoutSeconds: Long = 300,
    /** `node-timeout-max-seconds` (108) — the ceiling a node's own `settings.timeout_seconds` may not exceed. */
    val nodeTimeoutMaxSeconds: Int = 900,
    /**
     * `node-query-timeout-max-seconds` (156, #2) — the ceiling a pipeline's or a node's own
     * `settings.query_timeout_seconds` may not exceed. `ConfigValidator` additionally checks it
     * (and the map below) fail fast at boot; `PipelineValidator` enforces it at save.
     */
    val nodeQueryTimeoutMaxSeconds: Int = 900,
    /**
     * `node-query-timeout-seconds-by-dialect.<dialect>` (156, #2) — the operator's per-dialect
     * default statement timeout, consulted when neither the node, the pipeline nor the
     * datasource declares one. Ships with `LAKE: 180` (configuration.md §3.2): a LAKE engine
     * over object storage with less memory keeps less of it cached and re-reads cold from S3,
     * which the flat 60s application default was never sized for (#136/#141).
     *
     * The YAML-anchored dotted form binds cleanly (`ExecutorPropertiesDialectMapBindingTest`).
     * A RAW environment variable with no `application.yml` key — the naive
     * `DATAPIPELINES_EXECUTOR_NODE_QUERY_TIMEOUT_SECONDS_BY_DIALECT_LAKE` an operator might
     * expect to just work — does **not** bind (same test, measured): Spring's relaxed env-var
     * mapper turns every underscore into a dot, so it cannot tell
     * `node-query-timeout-seconds-by-dialect` (one dashed segment) from eight dotted ones, and an
     * open-ended trailing map key makes that worse. Every dialect this deployment overrides
     * therefore needs its own explicit `application.yml` line, env-substituted like every other
     * key in this file (`lake: ${DATAPIPELINES_EXECUTOR_NODE_QUERY_TIMEOUT_SECONDS_BY_DIALECT_LAKE:180}`)
     * — never a bare env var for a dialect the file does not already name.
     */
    val nodeQueryTimeoutSecondsByDialect: Map<Dialect, Int> = mapOf(Dialect.LAKE to DEFAULT_LAKE_QUERY_TIMEOUT_SECONDS),
    /** `cancel-grace-seconds` (108) — how long a cancelled statement is waited on before it is abandoned. */
    val cancelGraceSeconds: Long = 5,
    /** `source-fetch-size` (108) — the JDBC `fetchSize` on every DQL source cursor; what makes it stream. */
    val sourceFetchSize: Int = 1000,
    /** `progress-write-interval-seconds` (108) — the floor between two throttled live-progress writes. */
    val progressWriteIntervalSeconds: Long = 5,
    /** `progress-sample-interval-seconds` (149) — the floor between two periodic `node_progress` samples of one operation. */
    val progressSampleIntervalSeconds: Long = 1,
    /** `heartbeat-seconds` (108) — how often a running execution stamps `heartbeat_at`; the sweep reaps at 3×. */
    val heartbeatSeconds: Long = 15,
    /**
     * `lifecycle-write-timeout-seconds` (#311) — the bound on the two `pipeline_executions`
     * lifecycle writes: the RUNNING insert and the terminal UPDATE, applied as a JDBC
     * `queryTimeout` on the two statements (`ExecutionRepository`) and as the emitter's caller-side
     * wait (which is what bounds a database that never answers). Past it the outcome is stated:
     * the insert's failure is the fail-closed rule for scheduled runs, the terminal UPDATE leaves
     * the row RUNNING for the stale sweep and is counted
     * (`datapipelines.executions.lifecycle_write_failed`).
     */
    val lifecycleWriteTimeoutSeconds: Int = 10,
) {
    /**
     * What the executor runs with: the alias's value while it is set (the one-release bridge),
     * otherwise the canonical key's. The §7 validator has already refused the two-keys-set-and-
     * differing case by the time this is read in production.
     */
    @Suppress("DEPRECATION") // reading the alias here IS the bridge it exists for (050/R2)
    val effectiveMaxConcurrentExecutionsPerInstance: Int
        get() = maxConcurrentExecutionsGlobal ?: maxConcurrentExecutionsPerInstance

    init {
        require(maxParallelNodes > 0) { "datapipelines.executor.max-parallel-nodes must be > 0" }
        require(maxConcurrentExecutionsPerUser > 0) { "datapipelines.executor.max-concurrent-executions-per-user must be > 0" }
        require(maxConcurrentExecutionsPerInstance > 0) { "datapipelines.executor.max-concurrent-executions-per-instance must be > 0" }
        @Suppress("DEPRECATION") // validating the alias here IS the bridge it exists for (050/R2)
        maxConcurrentExecutionsGlobal?.let { alias ->
            require(alias > 0) { "datapipelines.executor.max-concurrent-executions-global must be > 0" }
        }
        require(nodeQueryTimeoutSeconds > 0) { "datapipelines.executor.node-query-timeout-seconds must be > 0" }
        require(executionTimeoutSeconds > 0) { "datapipelines.executor.execution-timeout-seconds must be > 0" }
        require(nodeTimeoutSeconds > 0) { "datapipelines.executor.node-timeout-seconds must be > 0" }
        require(nodeTimeoutMaxSeconds > 0) { "datapipelines.executor.node-timeout-max-seconds must be > 0" }
        require(nodeQueryTimeoutMaxSeconds > 0) { "datapipelines.executor.node-query-timeout-max-seconds must be > 0" }
        nodeQueryTimeoutSecondsByDialect.forEach { (dialect, seconds) ->
            require(seconds in 1..nodeQueryTimeoutMaxSeconds) {
                "datapipelines.executor.node-query-timeout-seconds-by-dialect.${dialect.wire} must be a positive " +
                    "integer no greater than node-query-timeout-max-seconds ($nodeQueryTimeoutMaxSeconds), was $seconds"
            }
        }
        require(cancelGraceSeconds > 0) { "datapipelines.executor.cancel-grace-seconds must be > 0" }
        // 0 is legal and means "do not stream" — see ExecutorConfig's init for why it exists.
        require(sourceFetchSize >= 0) { "datapipelines.executor.source-fetch-size must be >= 0" }
        require(progressWriteIntervalSeconds > 0) { "datapipelines.executor.progress-write-interval-seconds must be > 0" }
        require(progressSampleIntervalSeconds > 0) { "datapipelines.executor.progress-sample-interval-seconds must be > 0" }
        require(heartbeatSeconds > 0) { "datapipelines.executor.heartbeat-seconds must be > 0" }
        require(lifecycleWriteTimeoutSeconds > 0) { "datapipelines.executor.lifecycle-write-timeout-seconds must be > 0" }
    }

    companion object {
        /** configuration.md §3.2's shipped LAKE default (156, #2) — see [nodeQueryTimeoutSecondsByDialect]'s KDoc. */
        const val DEFAULT_LAKE_QUERY_TIMEOUT_SECONDS = 180
    }
}

/**
 * The `datapipelines.pipelines.*` keys ([Configuration §3.16](../../../../../../../docs/configuration.md)).
 *
 * Defaults here MUST equal the defaults in configuration.md §3.16 — that document is the single
 * authority, and a binding class that quietly disagrees with it is a second authority.
 * `WebPropertiesSpecDriftTest` fails the build on any divergence.
 */
@ConfigurationProperties(prefix = "datapipelines.pipelines")
data class PipelineProperties(
    /** `max-composition-depth` — the deepest PIPELINE-node chain admitted (composition depth guard). */
    val maxCompositionDepth: Int = 5,
) {
    init {
        require(maxCompositionDepth >= 1) { "datapipelines.pipelines.max-composition-depth must be >= 1" }
    }
}

/**
 * The `datapipelines.staging.h2.*` subset `web` must pass to the executor (Configuration §3.3).
 *
 * `maxConnections` (146 / #118) is the cap on operational connections one execution's staging
 * pool may hold — a positive integer, `1` included; the staging module re-validates it, and
 * refusing it here too means a bad value stops startup rather than the first execution.
 */
@ConfigurationProperties(prefix = "datapipelines.staging.h2")
data class StagingH2Properties(
    val maxMemoryMb: Long = 1024,
    val insertBatchSize: Int = 1000,
    val resultBatchSize: Int = 10_000,
    val queryTimeoutSeconds: Int = 60,
    val mode: String = "PostgreSQL",
    val maxConnections: Int = 4,
) {
    init {
        require(maxConnections >= 1) { "datapipelines.staging.h2.max-connections must be >= 1, was $maxConnections" }
    }
}

/** The `datapipelines.idempotency.*` keys (Configuration §3.8). */
@ConfigurationProperties(prefix = "datapipelines.idempotency")
data class IdempotencyProperties(
    val ttlSeconds: Long = 86_400,
)

/**
 * The `datapipelines.datasources.*` keys ([Configuration §3.22](../../../../../../../docs/configuration.md)).
 *
 * Defaults here MUST equal configuration.md §3.22 — that document is the single authority, and
 * a binding class that quietly disagrees with it is a second authority.
 * `WebPropertiesSpecDriftTest` fails the build on any divergence, and pins the DERIVATION too,
 * which is the part a table cell cannot hold.
 */
@ConfigurationProperties(prefix = "datapipelines.datasources")
data class DatasourcesProperties(
    /**
     * `retire-ceiling-seconds` — how long a retired connection pool may keep connections out
     * before it is closed anyway ([Datasources §5.2](../../../../../../../docs/datasources.md)).
     *
     * Null (the default, documented as `derived`) means **the executor's
     * `node-query-timeout-seconds` plus [CEILING_SLACK_SECONDS]** — the longest a well-behaved
     * node statement can run, plus enough slack that a statement finishing right at its own
     * timeout still returns its connection voluntarily. A derived default rather than a literal
     * because the two numbers are the same fact: raising the query timeout without raising this
     * would start hard-closing pools out from under statements that are still legitimately
     * running. A deployment whose datasources set their own longer `query_timeout_seconds`
     * overrides it explicitly.
     */
    val retireCeilingSeconds: Long? = null,
    /**
     * `managed-retire-ceiling-seconds` — the same ceiling for a retired MANAGED lake reader generation only (#824,
     * owner ruling 2026-11-07; [Datasources §5.2](../../../../../../../docs/datasources.md)). Every other retired pool
     * keeps [retireCeilingSeconds].
     *
     * Null (the default, documented as `derived`) means **the executor's `node-query-timeout-max-seconds` plus
     * [CEILING_SLACK_SECONDS]** (930 s shipped): a managed node may raise its statement timeout up to that maximum, so a
     * generation retired by age or by the freshness tick must not hard-close under a query its own settings admit. The
     * managed lake's boot rule (`LakeRules`, Configuration §7) counts this ceiling, not the general one.
     */
    val managedRetireCeilingSeconds: Long? = null,
) {
    init {
        retireCeilingSeconds?.let {
            require(it > 0) { "datapipelines.datasources.retire-ceiling-seconds must be > 0" }
        }
        managedRetireCeilingSeconds?.let {
            require(it > 0) { "datapipelines.datasources.managed-retire-ceiling-seconds must be > 0" }
        }
    }

    /** The configured ceiling, or the derivation from [nodeQueryTimeoutSeconds]. */
    fun ceiling(nodeQueryTimeoutSeconds: Int): Duration =
        Duration.ofSeconds(retireCeilingSeconds ?: (nodeQueryTimeoutSeconds + CEILING_SLACK_SECONDS))

    /** #824 — the configured managed ceiling, or the derivation from [nodeQueryTimeoutMaxSeconds]. */
    fun managedCeiling(nodeQueryTimeoutMaxSeconds: Int): Duration =
        Duration.ofSeconds(managedRetireCeilingSeconds ?: (nodeQueryTimeoutMaxSeconds + CEILING_SLACK_SECONDS))

    companion object {
        /** The slack the derived default adds to the node query timeout (§5.2). */
        const val CEILING_SLACK_SECONDS = 30L
    }
}

/**
 * The `datapipelines.executions.*` keys ([Configuration §3.11](../../../../../../../docs/configuration.md)).
 *
 * Defaults here MUST equal configuration.md §3.11 — that document is the single authority, and
 * a binding class that quietly disagrees with it is a second authority.
 * `WebPropertiesSpecDriftTest` fails the build on any divergence.
 */
@ConfigurationProperties(prefix = "datapipelines.executions")
data class ExecutionsProperties(
    /** `stale-timeout-minutes` — a `RUNNING` row older than this belongs to a dead instance. */
    val staleTimeoutMinutes: Long = 60,
    /**
     * `event-retention-days` — how long `execution_events` rows live past their execution's
     * completion (metadata-db §8.1). Bound and enforced since 050/T60: the hourly retention
     * job (`RetentionSchedulingConfiguration`) deletes exactly these rows, never executions.
     */
    val eventRetentionDays: Long = 7,
    /**
     * `error-detail` (057/T85) — how much of a failure's detail travels to every surface
     * (SSE `error` objects, `error_json`, the editor's failure panel, MCP). `full` (the
     * default: a self-hosted product whose users are engineers) carries the exception chain
     * with stack frames and the rendered SQL in `:name` form; `structured` omits both for
     * deployments whose pipeline authors are not trusted to see driver internals.
     */
    val errorDetail: ErrorDetail = ErrorDetail.FULL,
) {
    init {
        require(staleTimeoutMinutes > 0) { "datapipelines.executions.stale-timeout-minutes must be > 0" }
        require(eventRetentionDays > 0) { "datapipelines.executions.event-retention-days must be > 0" }
    }
}

/**
 * The `datapipelines.org.*` keys ([Configuration §3.21](../../../../../../../docs/configuration.md),
 * calculators design §0.1).
 *
 * Organisation settings enter the execution Context as `org_*` keys
 * (§0.2 tier 1), so a node binds `:org_currency_symbol` and a CALCULATOR node references
 * `$org_fiscal_start_date` without any pipeline declaring anything.
 *
 * Defaults here MUST equal configuration.md §3.21 — that document is the single authority, and
 * a binding class that quietly disagrees with it is a second authority.
 * `WebPropertiesSpecDriftTest` fails the build on any divergence.
 *
 * No `init` block validates the values, unlike this file's other classes: `ConfigValidator`
 * owns §7 for these keys and reports **every** violation in one startup message, where a
 * `require` here would abort binding on the first bad value and hand the operator one defect
 * at a time.
 */
@ConfigurationProperties(prefix = "datapipelines.org")
data class OrgProperties(
    val currency: Currency = Currency(),
    /** `MM-DD` — the day the organisation's fiscal year starts; `01-01` is the calendar year. */
    val fiscalStartDate: String = "01-01",
    /** `monday` | `sunday` — which day a week starts on for the week-bucketing kinds. */
    val weekStart: String = "monday",
    /** An IANA zone id. `current_date` is evaluated in it (§0.2 tier 2). */
    val timezone: String = "UTC",
    /** The deployment's presentation language and region. */
    val locale: String = SupportedPresentationLocales.DEFAULT_TAG,
) {
    /** `datapipelines.org.currency.*`. */
    data class Currency(
        val name: String = "Dollar",
        val symbol: String = "$",
        val code: String = "",
    )

    /** The org tier of the execution Context, as every consumer addresses it (§0.2 tier 1). */
    fun toContext(): OrgContext =
        OrgContext.of(
            currencyName = currency.name,
            currencySymbol = currency.symbol,
            fiscalStartDate = fiscalStartDate,
            weekStart = weekStart,
            timezone = timezone.trim(),
            locale =
                checkNotNull(SupportedPresentationLocales.canonicalOrNull(locale)) {
                    "The organization locale must be validated before creating OrgContext."
                },
            currencyCode = currency.code,
        )
}

/**
 * `datapipelines.script.*` — the script evaluation budgets (transform-nodes design §4.3,
 * lane 7b): the pool every script evaluation (the test suite at save/release,
 * `templates_evaluate`, and 7c's node runner) is admitted to, the per-case and per-suite
 * timeouts, and the input/output caps. The pool admits at most [poolSize] running + waiting
 * evaluations in total ([poolQueue] bounds ADMITTED, running plus waiting — 7a's bulkhead: an
 * abandoned evaluation keeps its slot until its thread ends); a submission past that, or
 * waiting its whole wall clock for a slot, is `pipeline.script.pool_exhausted`.
 *
 * `ConfigValidator` owns §7 for these keys (`checkScriptBounds`: evaluate ≤ suite,
 * abandon-grace ≥ 1), consistent with the other bound relations.
 */
@ConfigurationProperties(prefix = "datapipelines.script")
data class ScriptProperties(
    /** One `templates_evaluate` call or one test case, wall clock. */
    val evaluateTimeoutSeconds: Long = 10,
    /** The whole test suite at save/release, wall clock. */
    val suiteTimeoutSeconds: Long = 60,
    /** Concurrent running script evaluations (the pool's size). */
    val poolSize: Int = 4,
    /** Evaluations ADMITTED in total, running plus waiting (7a's semantics — record §4.3). */
    val poolQueue: Int = 64,
    /** Grace past the wall clock before an evaluation is abandoned, counted and logged. */
    val abandonGraceSeconds: Long = 30,
    /**
     * Rows cap by path (#780): at `templates_evaluate` and in the test suite, the `rows`
     * batch and each table input before evaluation; at run, a table/value node's table
     * inputs before loading and the invariants' read-back (combined). A run's `row`-mode
     * input streams in batches with no row cap of its own.
     */
    val maxInputRows: Long = 100_000,
    /** Cap on a value/object output (a Context value is not a table). */
    val maxValueBytes: Long = 1_048_576,
    /** Cap on a single string in any returned row. */
    val maxStringBytes: Long = 1_048_576,
    /** Expression depth bound (the JSONata library's own default; recursion is time's job — §4.5). */
    val maxDepth: Int = 100,
    /** GraalJS isolate bounds (#8, lane 8b); the isolate heap is outside the JVM heap. */
    val js: Js = Js(),
) {
    /** One shared isolate: every pool slot's heap plus 256 MiB headroom, computed once at wiring. */
    val isolateMemoryMb: Long = js.isolateMemoryMb?.toLong() ?: (poolSize.toLong() * js.maxHeapMb + ISOLATE_HEADROOM_MB)

    /** The JavaScript runtime's ceilings; per-evaluation limits may only lower these. */
    data class Js(
        val isolateDir: String? = null,
        val maxHeapMb: Int = 256,
        val isolateMemoryMb: Int? = null,
        val maxStatements: Long = 100_000_000,
        val maxAstDepth: Int = 1000,
        val maxStackFrames: Int = 1000,
        val maxOutputBytes: Int = 1_048_576,
        val maxResultMb: Int = 64,
        val maxInputMb: Int = 64,
    )

    private companion object {
        const val ISOLATE_HEADROOM_MB = 256L
    }
}

/**
 * #1043 — the capture window and detail retention rules, ONE copy for the binder ([EndpointsProperties]) and the startup
 * validator (configuration.md §7): each a positive integer, and each deadline it produces representable — no later than
 * [MAX_DEADLINE], the last instant every surface (ISO-8601 text, PostgreSQL `timestamptz`, the browser) renders.
 */
object CaptureDurations {
    const val WINDOW_KEY = "datapipelines.endpoints.capture-window-seconds"
    const val RETENTION_KEY = "datapipelines.endpoints.capture-detail-retention-hours"
    const val DEFAULT_WINDOW_SECONDS = 900
    const val DEFAULT_RETENTION_HOURS = 24

    /** The latest deadline either key may produce. */
    val MAX_DEADLINE: Instant = Instant.parse("9999-12-31T23:59:59Z")

    private const val SECONDS_PER_HOUR = 3_600L

    /** Every rule [windowSeconds] and [retentionHours] break as of [now], each naming its key; empty when both hold. */
    fun problems(
        windowSeconds: Long,
        retentionHours: Long,
        now: Instant = Instant.now(),
    ): List<String> =
        listOfNotNull(
            problem(WINDOW_KEY, windowSeconds, windowSeconds, now),
            problem(RETENTION_KEY, retentionHours, retentionHours.coerceAtMost(Long.MAX_VALUE / SECONDS_PER_HOUR) * SECONDS_PER_HOUR, now),
        )

    /**
     * The rule [raw] breaks as the text of [key], or null — for the startup validator, which reads the raw value so an
     * integer overflow is named as the key's own violation rather than a binder stack trace.
     */
    fun problemOfText(
        key: String,
        raw: String,
        now: Instant = Instant.now(),
    ): String? {
        val value =
            raw.trim().toIntOrNull() ?: return "$key ('${raw.take(MAX_ECHO)}') must be a positive integer of at most ${Int.MAX_VALUE}"
        val seconds = if (key == RETENTION_KEY) value.toLong() * SECONDS_PER_HOUR else value.toLong()
        return problem(key, value.toLong(), seconds, now)
    }

    private fun problem(
        key: String,
        value: Long,
        seconds: Long,
        now: Instant,
    ): String? =
        when {
            value <= 0 -> {
                "$key ($value) must be a positive integer"
            }

            seconds > Duration.between(now, MAX_DEADLINE).seconds -> {
                "$key ($value) produces a deadline after $MAX_DEADLINE, which is not representable"
            }

            else -> {
                null
            }
        }

    private const val MAX_ECHO = 32
}
