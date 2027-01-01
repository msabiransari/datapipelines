package co.datapipelines.web.config

import co.datapipelines.application.endpoints.ExecutionCaptureStore
import co.datapipelines.application.transition.OauthClosureMaintenance
import co.datapipelines.auth.AuditLogRetention
import co.datapipelines.auth.AuditProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.KeyRetentionPurge
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.MfaRetentionPurge
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderMetadataRenewal
import co.datapipelines.auth.business.BusinessProperties
import co.datapipelines.auth.oauth.OauthRetentionPurge
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.executor.BoundedJdbc
import co.datapipelines.executor.ExecutionEventRepository
import co.datapipelines.executor.ExecutionEventRetention
import co.datapipelines.executor.ExecutionResultReferenceRepository
import co.datapipelines.executor.ResultReferenceRetention
import co.datapipelines.executor.ResultRetentionCleanup
import co.datapipelines.executor.ResultWaiterRecovery
import co.datapipelines.parameters.ParameterEvaluationRepository
import co.datapipelines.parameters.ParametersConfig
import co.datapipelines.persistence.FailureShape
import co.datapipelines.persistence.ScheduledJob
import co.datapipelines.visualization.DashboardRefreshRepository
import co.datapipelines.web.dashboards.runtime.DashboardRefreshRetention
import co.datapipelines.web.endpoints.ExecutionCaptureRetention
import co.datapipelines.web.parameters.ParameterEvaluationRetention
import co.datapipelines.web.parameters.ParameterEvaluationSweeper
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration

/**
 * The retention sweep, scheduled (metadata-db §8, deployment.md §6.2): the `execution_events`
 * retention (§8.1, 050/T60), the finished dashboard refreshes (#10 L2), the parameter-evaluation history's
 * stale sweep and retention (#376, §8.5/§8.1), the keys purge (keys v2 A17/B5) and the `audit_log` retention (§8.2,
 * #310), one hourly tick — **M2's sibling** (`SweepSchedulingConfiguration`), matching its
 * standing decisions:
 *
 * - **No second `@EnableScheduling`:** the sweep configuration's annotation is the context's
 *   one; `@Scheduled` here rides the same single thread as every other scheduled job — the jobs'
 *   own scheduler, `dp-scheduled` (#316; the sweep configuration's KDoc has the decision). Until
 *   #316 that thread was `WebSurfaceConfiguration`'s `sseLogScheduler`, the one that serves SSE
 *   replays, which Spring fell back to while no `TaskScheduler` bean existed. Every step is still a
 *   bounded statement or a bounded loop of them ([AuditLogRetention]'s batch ceiling and
 *   two-second time budget): the stale sweep and the pool reaper wait behind this tick.
 * - **`fixedDelay`, not `fixedRate`:** a slow tick (metadata DB busy) delays the next instead
 *  of piling on. Retention catches up by construction — the cutoff is `now − retention`, not
 *  a tick-aligned slot.
 * - **The cadence is a code constant, not a configuration key:** one hour is far under any
 *  sane retention window (default 7 days); a knob nobody should turn is not worth a
 *  documented key (same rule the sweep set).
 * - **So is every statement bound (#326, #636):** the event DELETE, the audit retention's cutoff read and
 *  batches, the keys purge's three statements, the dashboard refreshes' DELETE and the parameter
 *  evaluations' sweep UPDATE and retention DELETE carry
 *  [ExecutionEventRetentionScheduler.RETENTION_STATEMENT_TIMEOUT_SECONDS] — all but the event DELETE by
 *  being built here over a [BoundedJdbc] template (every statement they send is theirs to bound; the two
 *  repositories are built in place, so the runtime's own writes on the shared beans stay unbounded), the
 *  event DELETE through its repository's own bound (`EngineConfiguration`).
 * - **The annotation lives here, not in `dag`:** `dag` ships no Spring configuration; it owns
 *  the idempotent [ExecutionEventRetention], this module owns the scheduling.
 */
@Configuration
class RetentionSchedulingConfiguration {
    @Bean
    fun executionEventRetention(
        events: ExecutionEventRepository,
        properties: ExecutionsProperties,
        meterRegistry: MeterRegistry,
    ): ExecutionEventRetention = ExecutionEventRetention(events, Duration.ofDays(properties.eventRetentionDays), meterRegistry)

    @Bean
    fun auditLogRetention(
        jdbc: NamedParameterJdbcTemplate,
        properties: AuditProperties,
        meterRegistry: MeterRegistry,
    ): AuditLogRetention = AuditLogRetention(retentionStatements(jdbc), properties.retentionDays, meterRegistry)

    /**
     * Keys v2 A17/B5 — the retention sweep's keys purge: revoked keys and their identities, deleted once
     * nothing references them. Built here, beside its siblings, since #326: its statements take the
     * retention tick's bound, a constant of this module (`auth` cannot see it). Still a bean, so the
     * purge's `@Transactional("metadataTransactionManager")` is applied by its proxy.
     */
    @Bean
    fun keyRetentionPurge(jdbc: NamedParameterJdbcTemplate): KeyRetentionPurge = KeyRetentionPurge(retentionStatements(jdbc))

    /**
     * Finished dashboard refreshes ride the event retention's tick, cutoff and statement bound (#10 L2, metadata-db §8.1;
     * the bound #636).
     */
    @Bean
    fun dashboardRefreshRetention(
        jdbc: NamedParameterJdbcTemplate,
        properties: ExecutionsProperties,
        meterRegistry: MeterRegistry,
    ): DashboardRefreshRetention =
        DashboardRefreshRetention(DashboardRefreshRepository(retentionStatements(jdbc)), properties.eventRetentionDays, meterRegistry)

    /**
     * #376: a RUNNING evaluation record past the evaluate deadline (plus the sweeper's margin) is closed INCOMPLETE. The
     * repository is built here from the jdbc template, as the dashboard refreshes' is, so the scheduling slice
     * (`ScheduledJobsSchedulerTest`) loads this configuration without the engine's; the deadline is the engine's own
     * `ParametersConfig` bean, which the application always has — the slice, which has none, gets the key's default. Its
     * `UPDATE` takes the retention tick's statement bound (#636).
     */
    @Bean
    fun parameterEvaluationSweeper(
        jdbc: NamedParameterJdbcTemplate,
        parameters: ObjectProvider<ParametersConfig>,
        meterRegistry: MeterRegistry,
    ): ParameterEvaluationSweeper =
        ParameterEvaluationSweeper(
            ParameterEvaluationRepository(retentionStatements(jdbc)),
            parameters.getIfAvailable(::ParametersConfig).evaluateTimeoutSeconds,
            meterRegistry,
        )

    /**
     * #376: finished evaluation records ride the event retention's tick and cutoff — no key of their own (§11.5) — and,
     * since #636, its statement bound.
     */
    @Bean
    fun parameterEvaluationRetention(
        jdbc: NamedParameterJdbcTemplate,
        properties: ExecutionsProperties,
        meterRegistry: MeterRegistry,
    ): ParameterEvaluationRetention =
        ParameterEvaluationRetention(
            ParameterEvaluationRepository(retentionStatements(jdbc)),
            properties.eventRetentionDays,
            metrics = meterRegistry,
        )

    /**
     * #1043: expired runtime capture detail, deleted in bounded batches (metadata-db §8.6). Its store is built here over
     * the retention tick's bound, so the capture writes on the shared store bean keep their own bound.
     */
    @Bean
    fun executionCaptureRetention(
        jdbc: NamedParameterJdbcTemplate,
        meterRegistry: MeterRegistry,
    ): ExecutionCaptureRetention = ExecutionCaptureRetention(ExecutionCaptureStore.purgeOnly(retentionStatements(jdbc)), meterRegistry)

    /** #1237: bounded cleanup of expired/consumed MFA challenges and enrollment authorizations. */
    @Bean
    fun mfaRetentionPurge(
        jdbc: NamedParameterJdbcTemplate,
        meterRegistry: MeterRegistry,
    ): MfaRetentionPurge = MfaRetentionPurge(MfaRepository(retentionStatements(jdbc)), meterRegistry)

    /** #1411: bounded renewal of OIDC provider metadata before expiry (first step of the hourly tick). */
    @Bean
    fun providerMetadataRenewal(
        jdbc: NamedParameterJdbcTemplate,
        objectMapper: ObjectProvider<ObjectMapper>,
        metadataHttpClient: ObjectProvider<ProviderMetadataHttpClient>,
        @Qualifier("metadataTransactionManager") transactionManager: ObjectProvider<PlatformTransactionManager>,
        meterRegistry: MeterRegistry,
    ): ProviderMetadataRenewal {
        val mapper = objectMapper.getIfAvailable(::ObjectMapper)
        val boundedRepo = AuthProviderRepository(retentionStatements(jdbc).jdbcTemplate, mapper)
        val client = metadataHttpClient.getIfAvailable { ProviderMetadataHttpClient(mapper) }
        val txManager =
            transactionManager.getIfAvailable {
                DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource) { "metadata DataSource required" })
            }
        return ProviderMetadataRenewal(boundedRepo, client, txManager, meterRegistry)
    }

    /** #1239: expired System OAuth evidence, children before parents, in bounded batches (metadata-db §8.8). */
    @Bean
    fun oauthRetentionPurge(jdbc: NamedParameterJdbcTemplate): OauthRetentionPurge = OauthRetentionPurge(retentionStatements(jdbc))

    /** #1239: the same for the Business side, only where Business is installed. */
    @Bean
    @ConditionalOnProperty(name = [BusinessProperties.ENABLED_KEY], havingValue = "true")
    fun businessOauthRetentionPurge(jdbc: NamedParameterJdbcTemplate): OauthRetentionPurge =
        OauthRetentionPurge(retentionStatements(jdbc), OauthSide.BUSINESS)

    /** #1288: result bindings whose content expired longer ago than the event record is kept (metadata-db §8.1). */
    @Bean
    fun resultReferenceRetention(
        jdbc: NamedParameterJdbcTemplate,
        properties: ExecutionsProperties,
    ): ResultReferenceRetention =
        ResultReferenceRetention(ExecutionResultReferenceRepository(retentionStatements(jdbc)), properties.eventRetentionDays)

    @Bean
    @Suppress("LongParameterList") // one retention step per collaborator; the tick runs them all in order
    fun executionEventRetentionScheduler(
        retention: ExecutionEventRetention,
        keyPurge: KeyRetentionPurge,
        auditRetention: AuditLogRetention,
        dashboardRefreshRetention: DashboardRefreshRetention,
        evaluationSweeper: ParameterEvaluationSweeper,
        evaluationRetention: ParameterEvaluationRetention,
        meterRegistry: MeterRegistry,
        captureRetention: ExecutionCaptureRetention,
        mfaRetention: MfaRetentionPurge,
        resultRetentionCleanup: org.springframework.beans.factory.ObjectProvider<ResultRetentionCleanup>,
        resultReferenceRetention: ResultReferenceRetention,
        waiterRecovery: ObjectProvider<ResultWaiterRecovery>,
        oauthClosures: ObjectProvider<OauthClosureMaintenance>,
        oauthRetention: List<OauthRetentionPurge>,
        providerMetadataRenewal: ProviderMetadataRenewal,
    ): ExecutionEventRetentionScheduler =
        ExecutionEventRetentionScheduler(
            retention,
            keyPurge,
            auditRetention,
            dashboardRefreshRetention,
            evaluationSweeper,
            evaluationRetention,
            meterRegistry,
            captureRetention,
            mfaRetention,
            resultRetentionCleanup.ifAvailable,
            resultReferenceRetention,
            waiterRecovery.ifAvailable,
            oauthClosures.ifAvailable,
            oauthRetention,
            providerMetadataRenewal,
        )

    /**
     * The template of every step built here — the audit retention, the keys purge, the dashboard refreshes' retention and
     * the two parameter-evaluation steps: every statement on the retention tick's bound.
     */
    private fun retentionStatements(jdbc: NamedParameterJdbcTemplate): NamedParameterJdbcTemplate =
        BoundedJdbc.bounded(
            jdbc,
            ExecutionEventRetentionScheduler.RETENTION_STATEMENT_TIMEOUT_SECONDS,
            "RETENTION_STATEMENT_TIMEOUT_SECONDS",
        )
}

/**
 * The `@Scheduled` adapter over the retention sweep's six steps — see
 * [RetentionSchedulingConfiguration]. In order:
 *
 * 1. [ExecutionEventRetention] — `execution_events` past their execution's retention;
 * 2. [DashboardRefreshRetention] (#10 L2) — finished dashboard refreshes, on the same cutoff as the events that
 *    describe them (metadata-db §8.1);
 * 3. [ParameterEvaluationSweeper] (#376) — evaluation records a lost instance or a failed terminal write left `RUNNING`
 *    past the evaluate deadline become `INCOMPLETE` (metadata-db §8.5) — before the retention, so they age out with
 *    the rest;
 * 4. [ParameterEvaluationRetention] (#376) — finished evaluation records past the event retention, one bounded batch
 *    (metadata-db §8.1); then (#1043) [ExecutionCaptureRetention] — runtime capture detail past its own expiry, in
 *    bounded batches (metadata-db §8.6), its failures counted under `job=capture_retention`;
 * 5. [KeyRetentionPurge] (keys v2 A17/B5) — revoked keys and their identities once nothing
 *    references them;
 * 6. [AuditLogRetention] (#310) — `audit_log` rows older than `datapipelines.audit.retention-days`.
 *    Last, so the purges before it never compete with a backlog for the sweep's hour. An audit
 *    row naming a key's identity is one of the references that keeps that key (step 3), so an
 *    identity whose last audit rows expire here is purged by the NEXT tick's step 5, an hour on.
 *
 * ## Each step is isolated
 * A step that throws is one ERROR line naming it (`event=retention.step_failed step=<name>`), and
 * the tick moves on to the next step: before #310 the keys purge was the last step, so its
 * exception reaching Spring's scheduler stopped nothing — with the audit retention after it, the
 * same exception would skip the audit retention every hour it recurred. Each step already turns
 * a metadata-DB fault into its own WARN; this catches what is left, so nothing reaches the
 * scheduler thread the stale-execution sweep and the pool reaper share.
 *
 * ## Failed ticks are counted (#326, #636)
 * Every step belongs to one of the counted jobs ([ScheduledJob]); a step that throws adds one to
 * [ScheduledJob.FAILED_TICK_METER] under its `job` tag. The keys purge has no catch of its own (one
 * transaction — its KDoc says why), so its failures, a statement cancelled at the bound included, are
 * counted HERE; the event and audit retentions, the dashboard refreshes' retention and the two
 * parameter-evaluation steps count the `DataAccessException`s they catch themselves (a cancel at the
 * bound among them), and this adds only what escaped them — any other exception — so no failure is
 * counted twice: one failure takes one of the two paths, never both.
 */
class ExecutionEventRetentionScheduler(
    private val retention: ExecutionEventRetention,
    private val keyPurge: KeyRetentionPurge,
    private val auditRetention: AuditLogRetention,
    private val dashboardRefreshRetention: DashboardRefreshRetention,
    private val evaluationSweeper: ParameterEvaluationSweeper,
    private val evaluationRetention: ParameterEvaluationRetention,
    /** The failed-tick counter's registry; null (direct constructions in tests) counts nothing. */
    metrics: MeterRegistry? = null,
    /** #1043: expired capture detail's purge; null (direct constructions in tests) skips the step. */
    private val captureRetention: ExecutionCaptureRetention? = null,
    /** #1237: expired MFA challenges and enrollment authorizations purge; null (direct constructions in tests) skips the step. */
    private val mfaRetention: MfaRetentionPurge? = null,
    /** #1287: bounded Redis result retention recheck and expiry cleanup; null skips the step. */
    private val resultRetentionCleanup: ResultRetentionCleanup? = null,
    /** #1288: result bindings long past their content's expiry; null (direct constructions in tests) skips the step. */
    private val resultReferenceRetention: ResultReferenceRetention? = null,
    /** #1289: records of shared results past their retention, and owed removals; null (no engine wired) skips the step. */
    private val waiterRecovery: ResultWaiterRecovery? = null,
    /** #1239: pending closure receipts; null (no write-recovery runtime installed) leaves them waiting durably. */
    private val oauthClosures: OauthClosureMaintenance? = null,
    /** #1239: expired OAuth evidence of each installed side; empty in direct constructions of tests. */
    private val oauthRetention: List<OauthRetentionPurge> = emptyList(),
    /** #1411: bounded OIDC provider metadata renewal; null (direct constructions in tests) skips the step. */
    private val providerMetadataRenewal: ProviderMetadataRenewal? = null,
) {
    private val failedTicks: Map<ScheduledJob, Counter> =
        metrics?.let { registry ->
            COUNTED_JOBS.associateWith { job ->
                Counter
                    .builder(ScheduledJob.FAILED_TICK_METER)
                    .description(ScheduledJob.FAILED_TICK_DESCRIPTION)
                    .tag(ScheduledJob.JOB_TAG, job.tag)
                    .register(registry)
            }
        } ?: emptyMap()

    @Scheduled(fixedDelay = RETENTION_INTERVAL_MILLIS)
    fun retain() {
        // #1411: keep OIDC provider metadata fresh before expiry, first on the hourly tick.
        providerMetadataRenewal?.let { step("provider_metadata", ScheduledJob.PROVIDER_METADATA_RENEWAL) { it.renewOnce() } }
        step("execution_events", ScheduledJob.EVENT_RETENTION) { retention.retainOnce() }
        // #10 L2: finished dashboard refreshes go with the events that describe them (metadata-db §8.1).
        step("dashboard_refreshes", ScheduledJob.DASHBOARD_REFRESH_RETENTION) { dashboardRefreshRetention.retainOnce() }
        // #376: the stale sweep first, so a record it closes ages out with the rest; then the retention batch.
        step("parameter_evaluation_sweep", ScheduledJob.PARAMETER_EVALUATION_SWEEP) { evaluationSweeper.sweepOnce() }
        step("parameter_evaluations", ScheduledJob.PARAMETER_EVALUATION_RETENTION) { evaluationRetention.retainOnce() }
        // #1043: expired runtime capture detail (reads already refuse it; this reclaims the rows).
        captureRetention?.let { step("capture_detail", ScheduledJob.CAPTURE_RETENTION) { it.retainOnce() } }
        // #1237: bounded cleanup of expired/consumed MFA challenges and enrollment authorizations.
        mfaRetention?.let { step("mfa", ScheduledJob.MFA_RETENTION) { it.purgeOnce() } }
        // #1287: bounded Redis cleanup and policy tightening over workspace result expiry index.
        resultRetentionCleanup?.let { step("result_retention", ScheduledJob.RESULT_RETENTION) { it.sweepOnce() } }
        // #1288: bindings outlive the event record they guard, so they go after it, on their own cutoff.
        resultReferenceRetention?.let { step("result_references", ScheduledJob.RESULT_RETENTION) { it.purgeOnce() } }
        // #1289: a shared result's records go last, once neither its content nor a binding needs them.
        waiterRecovery?.let { step("result_fills", ScheduledJob.RESULT_RETENTION) { it.cleanUpOnce() } }
        // #1239: receipts a logout, factor change or withdrawal left pending, then the evidence nothing needs any more.
        oauthClosures?.let { step("oauth_closures", ScheduledJob.OAUTH_RETENTION) { it.runOnce() } }
        oauthRetention.forEach { purge -> step("oauth_evidence", ScheduledJob.OAUTH_RETENTION) { purge.purgeOnce() } }
        step("keys", ScheduledJob.KEYS_PURGE) { keyPurge.purgeOnce() }
        step("audit_log", ScheduledJob.AUDIT_RETENTION) { auditRetention.purgeOnce() }
    }

    @Suppress("TooGenericExceptionCaught") // the point IS any failure: one ERROR line, the next step runs
    private inline fun step(
        name: String,
        job: ScheduledJob,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (e: RuntimeException) {
            // The class and the SQLState only — no message, no stack (a store's message can carry a row; the 310 pass).
            LOG.error(
                "event=retention.step_failed step={} error={} sql_state={}",
                name,
                e.javaClass.simpleName,
                FailureShape.sqlState(e),
            )
            failedTicks[job]?.increment()
        }
    }

    companion object {
        /** One hour — see [RetentionSchedulingConfiguration] for why this is not a config key. */
        const val RETENTION_INTERVAL_MILLIS = 3_600_000L

        /** The jobs this tick runs, one per step — the failed-tick series it registers. */
        private val COUNTED_JOBS =
            listOf(
                ScheduledJob.EVENT_RETENTION,
                ScheduledJob.DASHBOARD_REFRESH_RETENTION,
                ScheduledJob.PARAMETER_EVALUATION_SWEEP,
                ScheduledJob.PARAMETER_EVALUATION_RETENTION,
                ScheduledJob.CAPTURE_RETENTION,
                ScheduledJob.MFA_RETENTION,
                ScheduledJob.PROVIDER_METADATA_RENEWAL,
                ScheduledJob.RESULT_RETENTION,
                ScheduledJob.OAUTH_RETENTION,
                ScheduledJob.KEYS_PURGE,
                ScheduledJob.AUDIT_RETENTION,
            )

        /**
         * #326 — the statement bound of the event DELETE, the audit retention's cutoff read and batches, and
         * the keys purge's three statements; #636 — the dashboard refreshes' DELETE, the parameter
         * evaluations' sweep UPDATE and retention DELETE: a JDBC `queryTimeout`. Not a config key, the cadence's reason.
         * Twenty-five seconds is under `spring.lifecycle.timeout-per-shutdown-phase` (30 s), so a SIGTERM
         * during a hung statement ends inside the phase; every healthy statement here is far shorter (the
         * audit batch is 5 000 rows by index — measured by #326 in milliseconds), so the bound fires only on
         * a hang, a statement queued behind a lock that never goes. A cancel (SQLState `57014`) rolls back that
         * statement — the whole keys purge, which is one transaction; one audit batch, whose predecessors stay
         * committed; the one refresh DELETE, evaluation sweep UPDATE or evaluation batch — and the next hourly
         * tick retries from the same predicate.
         */
        const val RETENTION_STATEMENT_TIMEOUT_SECONDS = 25

        private val LOG = LoggerFactory.getLogger(ExecutionEventRetentionScheduler::class.java)
    }
}
