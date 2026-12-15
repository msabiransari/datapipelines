package co.datapipelines.web.config

import co.datapipelines.web.TestRepoFiles
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * The standing guard that the `@ConfigurationProperties` defaults equal configuration.md's
 * documented defaults — that document is the single authority for config keys (§1), and a binding
 * class that quietly disagrees with it is a second authority.
 *
 * Every key this module binds is listed explicitly: a default edited in the doc without a
 * corresponding property change fails here, and a property default edited without the doc fails
 * here too.
 */
class WebPropertiesSpecDriftTest {
    private val documented: Map<String, String> by lazy {
        TestRepoFiles
            .read(TestRepoFiles.CONFIG_SPEC_PATH)
            .lineSequence()
            .mapNotNull { ROW_REGEX.find(it) }
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun `sse property defaults match configuration-md section 3-6`() {
        val props = SseProperties()
        documented.getValue("datapipelines.sse.heartbeat-interval-seconds") shouldBe props.heartbeatIntervalSeconds.toString()
        documented.getValue("datapipelines.sse.disconnect-grace-seconds") shouldBe props.disconnectGraceSeconds.toString()
        documented.getValue("datapipelines.sse.max-streams-per-user") shouldBe props.maxStreamsPerUser.toString()
        documented.getValue("datapipelines.sse.max-streams-per-end-user") shouldBe props.maxStreamsPerEndUser.toString()
        documented.getValue("datapipelines.sse.max-streams-per-dashboard-key") shouldBe props.maxStreamsPerDashboardKey.toString()
    }

    @Test
    fun `rate-limit property defaults match configuration-md section 3-7`() {
        val props = RateLimitProperties()
        documented.getValue("datapipelines.rate-limit.requests-per-second") shouldBe props.requestsPerSecond.toString()
        documented.getValue("datapipelines.rate-limit.requests-per-minute") shouldBe props.requestsPerMinute.toString()
    }

    @Test
    fun `result property defaults match configuration-md section 3-5`() {
        val props = ResultProperties()
        documented.getValue("datapipelines.result.ttl-default-seconds") shouldBe props.ttlDefaultSeconds.toString()
        documented.getValue("datapipelines.result.ttl-min-seconds") shouldBe props.ttlMinSeconds.toString()
        documented.getValue("datapipelines.result.ttl-max-seconds") shouldBe props.ttlMaxSeconds.toString()
        documented.getValue("datapipelines.result.max-size-bytes") shouldBe props.maxSizeBytes.toString()
        documented.getValue("datapipelines.result.page-size-rows") shouldBe props.pageSizeRows.toString()
        documented.getValue("datapipelines.result.page-max-rows") shouldBe props.pageMaxRows.toString()
        documented.getValue("datapipelines.result.extended-enabled") shouldBe props.extendedEnabled.toString()
        documented.getValue("datapipelines.result.retention.short") shouldBe
            props.retention.getValue(co.datapipelines.pipeline.ResultRetentionProfile.SHORT).toString()
        documented.getValue("datapipelines.result.retention.standard") shouldBe
            props.retention.getValue(co.datapipelines.pipeline.ResultRetentionProfile.STANDARD).toString()
        documented.getValue("datapipelines.result.retention.long") shouldBe
            props.retention.getValue(co.datapipelines.pipeline.ResultRetentionProfile.LONG).toString()
        documented.getValue("datapipelines.result.retention.extended") shouldBe
            props.retention.getValue(co.datapipelines.pipeline.ResultRetentionProfile.EXTENDED).toString()
    }

    @Test
    fun `endpoints property defaults match configuration-md section 3-21`() {
        val props = EndpointsProperties()
        documented.getValue("datapipelines.endpoints.timeout-default-seconds") shouldBe props.timeoutDefaultSeconds.toString()
        documented.getValue("datapipelines.endpoints.timeout-min-seconds") shouldBe props.timeoutMinSeconds.toString()
        documented.getValue("datapipelines.endpoints.timeout-max-seconds") shouldBe props.timeoutMaxSeconds.toString()
        documented.getValue("datapipelines.endpoints.key-request-budget.window-seconds") shouldBe
            props.keyRequestBudget.windowSeconds.toString()
        documented.getValue("datapipelines.endpoints.key-request-budget.max-requests") shouldBe
            props.keyRequestBudget.maxRequests.toString()
        // #1037 — the operator run-gate on published non-GET routes; default OFF in both the
        // doc and the binder, so a deployment gets 503 endpoint.mutations_disabled until it
        // opts in.
        documented.getValue("datapipelines.endpoints.mutations-enabled") shouldBe props.mutationsEnabled.toString()
        props.mutationsEnabled shouldBe false
        // #1039 — the start-claim takeover window of a durable mutation reservation.
        documented.getValue("datapipelines.endpoints.mutation-start-window-seconds") shouldBe props.mutationStartWindowSeconds.toString()
        // #1038 — the structured request body's envelope budget, shared by every body-accepting surface.
        documented.getValue("datapipelines.endpoints.body-max-bytes") shouldBe props.bodyMaxBytes.toString()
        documented.getValue("datapipelines.endpoints.body-max-depth") shouldBe props.bodyMaxDepth.toString()
        // #1043 — the runtime capture window and the captured detail's retention from admission.
        documented.getValue(CaptureDurations.WINDOW_KEY) shouldBe props.captureWindowSeconds.toString()
        documented.getValue(CaptureDurations.RETENTION_KEY) shouldBe props.captureDetailRetentionHours.toString()
    }

    @Test
    fun `executor property defaults match configuration-md section 3-2`() {
        val props = ExecutorProperties()
        documented.getValue("datapipelines.executor.max-parallel-nodes") shouldBe props.maxParallelNodes.toString()
        documented.getValue("datapipelines.executor.max-concurrent-executions-per-user") shouldBe
            props.maxConcurrentExecutionsPerUser.toString()
        documented.getValue("datapipelines.executor.max-concurrent-executions-per-instance") shouldBe
            props.maxConcurrentExecutionsPerInstance.toString()
        // The deprecated alias (050/R2): documented with default `unset` — the nullable
        // binding MUST stay unset so application.yml defines it nowhere.
        documented.getValue("datapipelines.executor.max-concurrent-executions-global") shouldBe "unset"
        @Suppress("DEPRECATION")
        props.maxConcurrentExecutionsGlobal shouldBe null
        documented.getValue("datapipelines.executor.node-query-timeout-seconds") shouldBe props.nodeQueryTimeoutSeconds.toString()
        documented.getValue("datapipelines.executor.execution-timeout-seconds") shouldBe props.executionTimeoutSeconds.toString()
        // 156, #2: the ceiling on `settings.query_timeout_seconds`. The per-dialect map's own
        // default (`LAKE: 180`) is not a single scalar cell ROW_REGEX can parse — it is pinned
        // directly against ExecutorProperties in ExecutorPropertiesDialectMapBindingTest instead.
        documented.getValue("datapipelines.executor.node-query-timeout-max-seconds") shouldBe props.nodeQueryTimeoutMaxSeconds.toString()
        props.nodeQueryTimeoutSecondsByDialect shouldBe mapOf(co.datapipelines.typesystem.Dialect.LAKE to 180)
        documented.getValue("datapipelines.executor.progress-write-interval-seconds") shouldBe props.progressWriteIntervalSeconds.toString()
        // 149: the node_progress periodic cadence — bound, documented and mirrored in the env files.
        documented.getValue("datapipelines.executor.progress-sample-interval-seconds") shouldBe
            props.progressSampleIntervalSeconds.toString()
        // 311: the lifecycle writes' bound — statement queryTimeout + the emitter's caller-side wait.
        documented.getValue("datapipelines.executor.lifecycle-write-timeout-seconds") shouldBe
            props.lifecycleWriteTimeoutSeconds.toString()
    }

    @Test
    fun `pipelines property defaults match configuration-md section 3-16`() {
        val props = PipelineProperties()
        documented.getValue("datapipelines.pipelines.max-composition-depth") shouldBe props.maxCompositionDepth.toString()
    }

    @Test
    fun `staging and idempotency defaults match configuration-md sections 3-3 and 3-8`() {
        val staging = StagingH2Properties()
        documented.getValue("datapipelines.staging.h2.mode") shouldBe staging.mode
        documented.getValue("datapipelines.staging.h2.max-memory-mb") shouldBe staging.maxMemoryMb.toString()
        documented.getValue("datapipelines.staging.h2.insert-batch-size") shouldBe staging.insertBatchSize.toString()
        documented.getValue("datapipelines.staging.h2.result-batch-size") shouldBe staging.resultBatchSize.toString()
        documented.getValue("datapipelines.staging.h2.query-timeout-seconds") shouldBe staging.queryTimeoutSeconds.toString()
        // 146 / #118: the per-execution operational-connection cap.
        documented.getValue("datapipelines.staging.h2.max-connections") shouldBe staging.maxConnections.toString()
        documented.getValue("datapipelines.idempotency.ttl-seconds") shouldBe IdempotencyProperties().ttlSeconds.toString()
    }

    @Test
    fun `executions property defaults match configuration-md section 3-11`() {
        val props = ExecutionsProperties()
        documented.getValue("datapipelines.executions.stale-timeout-minutes") shouldBe props.staleTimeoutMinutes.toString()
        // Bound since 050/T60 — the retention job enforces it hourly.
        documented.getValue("datapipelines.executions.event-retention-days") shouldBe props.eventRetentionDays.toString()
        // 057: the failure record's detail level — enum, so the wire value IS the documented one.
        documented.getValue("datapipelines.executions.error-detail") shouldBe props.errorDetail.wire
    }

    @Test
    fun `datasources property defaults match configuration-md section 3-24`() {
        val props = DatasourcesProperties()
        // The documented default is the WORD `derived`, because the number is not a constant.
        documented.getValue("datapipelines.datasources.retire-ceiling-seconds") shouldBe "derived"
        props.retireCeilingSeconds shouldBe null
        // …so the derivation itself is what this guard has to pin: the table cell cannot hold
        // it, and "derived from the node query timeout + 30" is exactly the sentence a future
        // edit could break silently. 60 + 30 = 90 with the shipped executor default.
        props.ceiling(ExecutorProperties().nodeQueryTimeoutSeconds).seconds shouldBe 90L
        // An explicit value opts out of the derivation entirely.
        DatasourcesProperties(retireCeilingSeconds = 600).ceiling(60).seconds shouldBe 600L
        // #824: the managed generation's ceiling, documented the same way, derived from the MAXIMUM:
        // 900 + 30 = 930 with the shipped executor default; an explicit value opts out of it too.
        documented.getValue("datapipelines.datasources.managed-retire-ceiling-seconds") shouldBe "derived"
        props.managedRetireCeilingSeconds shouldBe null
        props.managedCeiling(ExecutorProperties().nodeQueryTimeoutMaxSeconds).seconds shouldBe 930L
        DatasourcesProperties(managedRetireCeilingSeconds = 1200).managedCeiling(900).seconds shouldBe 1200L
        // The two ceilings are independent: an explicit general ceiling does not move the managed one.
        DatasourcesProperties(retireCeilingSeconds = 600).managedCeiling(900).seconds shouldBe 930L
    }

    @Test
    fun `org property defaults match configuration-md section 3-21`() {
        val props = OrgProperties()
        documented.getValue("datapipelines.org.currency.name") shouldBe props.currency.name
        // The `$` symbol is why ROW_REGEX's default cell admits it: a currency symbol IS the
        // default, and a guard that could not read it would silently drop the key from the
        // parse and turn its assertion into a `getValue` failure nobody would read as drift.
        documented.getValue("datapipelines.org.currency.symbol") shouldBe props.currency.symbol
        documented.getValue("datapipelines.org.fiscal-start-date") shouldBe props.fiscalStartDate
        documented.getValue("datapipelines.org.week-start") shouldBe props.weekStart
        documented.getValue("datapipelines.org.timezone") shouldBe props.timezone
        documented.getValue("datapipelines.org.locale") shouldBe props.locale
        documented.getValue("datapipelines.org.currency.code") shouldBe "empty"
        props.currency.code shouldBe ""
    }

    @Test
    fun `long descriptions and escaped pipes parse without recursive regex backtracking`() {
        val description = "long description ".repeat(10_000) + "an escaped \\| pipe"
        val row = "| `datapipelines.org.currency.symbol` | `$` | $description |"

        val match = requireNotNull(ROW_REGEX.find(row))
        match.groupValues[1] shouldBe "datapipelines.org.currency.symbol"
        match.groupValues[2] shouldBe "$"
    }

    @Test
    fun `an extra description column still refuses the whole row`() {
        ROW_REGEX.find("| `datapipelines.org.currency.symbol` | `$` | description | extra |") shouldBe null
    }

    private companion object {
        /**
         * A full `| \`datapipelines.*\` | \`default\` | description |` row of the §3 tables
         * (hardened 025 D3): the description cell runs to end-of-line and may contain
         * ESCAPED pipes (`\|`), never a bare one — so a row whose column count changes
         * does not match at all and its key DISAPPEARS from the parse (the `getValue`
         * calls then fail loudly), instead of the old behavior of silently reading
         * whichever cell happened to sit in the default position.
         * Escaped pipes match first; possessive repetition keeps long descriptions
         * off the regex backtracking stack without accepting additional columns.
         */
        val ROW_REGEX =
            Regex("""^\|\s*`(datapipelines\.[a-z0-9.\-]+)`\s*\|\s*`?([A-Za-z0-9$\-]+)`?\s*\|(?:\\\||[^|\n])*+\|$""")
    }
}
