package co.datapipelines.datasources

import kotlin.math.pow

/**
 * #818d (dp-lake record §10 RULING 4, second amendment, item 7) — the DuckDB HTTP timeout and retry settings every
 * LAKE engine that loads `httpfs` gets, as code constants: [STATEMENTS] join the adapter's engine-limit `SET`s, in
 * that fixed order, after `preserve_insertion_order`.
 *
 * ## Why they exist
 *
 * These settings bound silent-store waits as hygiene. They cannot bound a trickling transfer above curl's
 * low-speed threshold (duckdb-httpfs#519). Live reader leases protect snapshots independently of termination.
 * A silent-store test observes roughly 30.1 seconds with these settings and 120.5 seconds at engine defaults.
 *
 * ## The engine's semantics (read off DuckDB v2.0.1 `src/main/http/http_util.cpp` and `http_retry_budget.cpp`, 2026-12-10)
 *
 * - `http_timeout` (seconds) is the client's connection, write AND read timeout alike ("HTTP timeout
 *   read/write/connection/retry"); a stalled store therefore costs at most one of each per attempt.
 * - `http_retries` counts retries after the first attempt: `retries + 1` attempts for a request that failed without an
 *   answer (a timeout or a cut transfer included) or with status 408, 418 or a 5xx other than 501, 505 and 511.
 * - Before retry `n` the engine sleeps a random time from 0 to `http_retry_wait_ms × http_retry_backoff^(n − 1)`, capped
 *   at 20 s: with two retries, at most [HTTP_RETRY_WAIT_MS] then four times that. Through 1.5 the first was immediate.
 * - A store that answers 429 or 503 gets five retries MORE, each waiting as long as its `Retry-After` says, up to 20 s.
 *   The bounds below count failures without such an answer; a store that keeps asking to slow down outlasts them.
 * - Retries of one host share a quota (500 tokens, a failed connection costs 10), so a dead store runs out sooner.
 * - All four are GLOBAL settings and exist only once `httpfs` is loaded — which is why they are emitted only for a
 *   datasource with `catalog.kind` (the adapter's extension statements load `httpfs` exactly then).
 * - On a managed generation `SET lock_configuration = true` (the §15a lockdown) refuses `SET`, `SET SESSION`,
 *   `SET GLOBAL` and `RESET` of each of them afterwards (probed, 2026-11-05, evidence 818d), so author SQL cannot
 *   set them back. A non-managed LAKE pool is not configuration-locked (#816's posture, unchanged here).
 *
 * ## The values
 *
 * [HTTP_TIMEOUT_SECONDS] = 10: no byte for ten seconds on an open connection is a stalled store, not a slow one —
 * the read timeout is per receive, so a long transfer that keeps moving never hits it. [HTTP_RETRIES] = 2: two
 * fresh-connection retries absorb a transient fault without letting a dead store hold a reader for minutes.
 * The wait and backoff keep the engine's own values. The handback states the residual: a store that trickles a byte
 * just inside the timeout, forever, is not bounded by any of these (DuckDB has no whole-request deadline).
 *
 * `LakeDialectAdapterTest` pins [STATEMENTS] and their place; the stalled-store test measures hygiene.
 *
 * ## The egress proxy (#845, owner ruling 2026-11-06 option B — hygiene, not safety)
 *
 * The settings above cannot end a store that trickles above curl's low-speed threshold. The managed LAKE datasource
 * therefore carries the dialect key [EGRESS_PROXY_KEY] (written by configuration, `datapipelines.lake.reads.egress-proxy`),
 * and [proxyStatement] points DuckDB's `http_proxy` at a proxy shipped with the deployment that resets every
 * object-store stream older than a fixed max-age. A cut transfer is an I/O error, which httpfs retries on a fresh
 * connection, so a reader against a store that trickles on every attempt is cut once per attempt: its bound is
 * [egressReaderEndByMillis], the ONE place the formula lives (the docs, the boot event and the acceptance E2E quote
 * it). The bound is hygiene; the safety bound stays the reader lease (#818e). The `SET` is emitted
 * before the §15a lockdown, which then refuses `SET`/`RESET` of `http_proxy*` (probe A.0a). A temporary accommodation
 * until duckdb-httpfs#519 lands.
 */
object LakeHttpBounds {
    /** `http_timeout`: each of the connect, write and read timeouts, seconds. */
    const val HTTP_TIMEOUT_SECONDS: Long = 10L

    /** `http_retries`: retries after the first attempt. */
    const val HTTP_RETRIES: Int = 2

    /** `http_retry_wait_ms`: the base of the sleep before a retry, milliseconds (the engine's default). */
    const val HTTP_RETRY_WAIT_MS: Long = 100L

    /** `http_retry_backoff`: the sleep's growth factor per retry (the engine's default). */
    const val HTTP_RETRY_BACKOFF: Int = 4

    /** The longest single sleep between attempts, milliseconds: the engine's own cap (`HTTPRetryBudget::MAX_BACKOFF_MS`). */
    private const val MAX_RETRY_SLEEP_MS: Long = 20_000L

    /** The timeouts one attempt can run in sequence against a stalled store: connect, write, read. */
    const val TIMEOUT_PHASES_PER_ATTEMPT: Int = 3

    /** The four `SET`s, in this fixed order. Integers only: nothing here is interpolated from configuration. */
    val STATEMENTS: List<String> =
        listOf(
            "SET http_timeout = $HTTP_TIMEOUT_SECONDS",
            "SET http_retries = $HTTP_RETRIES",
            "SET http_retry_wait_ms = $HTTP_RETRY_WAIT_MS",
            "SET http_retry_backoff = $HTTP_RETRY_BACKOFF",
        )

    /**
     * The conservative silent-store request-chain budget, milliseconds: every attempt timing out in each
     * phase, plus every sleep between attempts. `(2 + 1) × 3 × 10 000 + 500 = 90 500`.
     */
    fun requestChainMillis(
        timeoutSeconds: Long = HTTP_TIMEOUT_SECONDS,
        retries: Int = HTTP_RETRIES,
        retryWaitMillis: Long = HTTP_RETRY_WAIT_MS,
        backoff: Int = HTTP_RETRY_BACKOFF,
    ): Long {
        val attempts = retries + 1L
        val timeouts = attempts * TIMEOUT_PHASES_PER_ATTEMPT * timeoutSeconds * MILLIS_PER_SECOND
        return timeouts + retrySleepsMillis(retries, retryWaitMillis, backoff)
    }

    /**
     * The longest every sleep between attempts can be, milliseconds: `http_retry_wait_ms × http_retry_backoff^(n − 1)`,
     * capped at [MAX_RETRY_SLEEP_MS], for each retry `n` (the engine's semantics above). With the [STATEMENTS]
     * values: `100 + 400 = 500`.
     */
    fun retrySleepsMillis(
        retries: Int = HTTP_RETRIES,
        retryWaitMillis: Long = HTTP_RETRY_WAIT_MS,
        backoff: Int = HTTP_RETRY_BACKOFF,
    ): Long =
        (1..retries).sumOf { retry ->
            (retryWaitMillis * backoff.toDouble().pow(retry - 1)).toLong().coerceAtMost(MAX_RETRY_SLEEP_MS)
        }

    /**
     * #845 — the slack allowed per proxy cut, milliseconds. Measured: the proxy's reset lands 1.0 s after the max-age
     * (probe A.0b, `notes/evidence/845-managed-reads-egress-proxy-max-age/a0b/`: end of stream at 21.0 s for a 20 s
     * max-age; the acceptance E2E D.1: three cuts at a 35 s max-age ended the reader at 108.11 s = 3 × 36.0 s + the
     * 0.1 s sleep of DuckDB 1.5). The second 1 s is an allowance, not a measurement: the fresh connection's setup through the proxy
     * and scheduling on a loaded host. The store's own connect happens INSIDE the proxied stream, so it is already
     * inside the max-age.
     */
    const val EGRESS_CUT_SLACK_MILLIS: Long = 2_000L

    /**
     * #845 — the slack term of [egressReaderEndByMillis]: one [EGRESS_CUT_SLACK_MILLIS] per attempt plus
     * [retrySleepsMillis]. With the [STATEMENTS] values: `3 × 2 000 + 500 = 6 500`.
     */
    @JvmStatic
    fun egressReaderSlackMillis(): Long = (HTTP_RETRIES + 1L) * EGRESS_CUT_SLACK_MILLIS + retrySleepsMillis()

    /**
     * #845 — when a managed reader against a store that trickles on EVERY attempt has ended, at the latest, measured
     * from its first GET, milliseconds:
     *
     *     end-by = (http_retries + 1) × max-age + slack,   slack = [egressReaderSlackMillis]
     *
     * `http_retries` is [HTTP_RETRIES], the value [STATEMENTS] SETs on every LAKE engine that loads httpfs (not
     * DuckDB's default), so the bound moves with the setting. Why it is not one max-age: a cut transfer is an I/O
     * error and httpfs retries it on a fresh connection, which the proxy cuts again (probe A.0b: three GETs, each cut,
     * the reader ended at 63.1 s for a 20 s max-age; the uncapped control was still reading at 80 s). With the
     * shipped 960 s: `3 × 960 000 + 6 500 = 2 886 500` ms, about 48 minutes (`LakeHttpBoundsTest` pins it). A
     * hygiene bound only; the reader lease is the safety bound.
     */
    @JvmStatic
    fun egressReaderEndByMillis(maxAgeSeconds: Long): Long {
        require(maxAgeSeconds > 0) { "the egress max-age must be positive" }
        return (HTTP_RETRIES + 1L) * maxAgeSeconds * MILLIS_PER_SECOND + egressReaderSlackMillis()
    }

    /** #845: the managed LAKE datasource's dialect key naming its egress proxy, `host:port`. */
    const val EGRESS_PROXY_KEY: String = "egress_proxy"

    /** The longest host name the grammar admits (RFC 1035's 253-character name). */
    private const val MAX_HOST_LENGTH = 253

    /** The highest TCP port. */
    private const val MAX_PORT = 65_535

    /** `host:port`: a DNS name or IPv4 literal (letters, digits, `.`, `-`), never a scheme, path, user or IPv6 literal. */
    private val EGRESS_PROXY_GRAMMAR = Regex("^([A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?):([0-9]{1,5})$")

    /**
     * Whether [value] is an egress proxy address this adapter will emit: `host:port`, a host of at most
     * [MAX_HOST_LENGTH] characters from `[A-Za-z0-9.-]` (starting and ending alphanumeric) and a port in 1–65535. The
     * grammar admits no quote, so the `SET` literal cannot be broken out of even before [proxyStatement] escapes it.
     */
    fun isEgressProxy(value: String): Boolean {
        val match = EGRESS_PROXY_GRAMMAR.matchEntire(value) ?: return false
        val (host, port) = match.destructured
        return host.length <= MAX_HOST_LENGTH && port.toInt() in 1..MAX_PORT
    }

    /** `SET http_proxy = '<host:port>'`, single quotes doubled; [hostPort] must satisfy [isEgressProxy]. */
    fun proxyStatement(hostPort: String): String {
        require(isEgressProxy(hostPort)) { "not an egress proxy address: host:port expected" }
        return "SET http_proxy = '" + hostPort.replace("'", "''") + "'"
    }

    private const val MILLIS_PER_SECOND = 1_000L
}
