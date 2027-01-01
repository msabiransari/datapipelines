package co.datapipelines.web.config

import co.datapipelines.application.pages.CanonicalSizeRefreshService
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.PagesRecoveryReport
import co.datapipelines.application.pages.PagesRecoverySweep
import co.datapipelines.executor.BoundedJdbc
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.release.ReleaseBounds
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The Pages recovery sweep's internal maintenance registration (#1349 A3; auth.md §8.6.1).
 *
 * One bean, [PagesRecoveryScheduler], ticks [PagesRecoverySweep] every 30 s after the previous tick ends, on the jobs'
 * one `dp-scheduled` thread. On a stock installation (no enrolled continuity) a tick reads nothing. Enrolled, it reads one
 * bounded batch of joined workspaces and recovers a reservation left pending for at least twice the writer lock budget
 * and at least one tick interval; a late writer of a recovered reservation loses. Every metadata statement sent by the
 * sweep carries a dedicated [RECOVERY_TIMEOUT_SECONDS] statement bound and its socket read bound via [BoundedJdbc],
 * leaving the caller's shared [NamedParameterJdbcTemplate] unbounded.
 *
 * No route, tool or request handler reaches this bean (ArchitectureGuardTest B5).
 */
@Configuration
class PagesRecoverySchedulingConfiguration {
    @Bean
    fun pagesRecoveryScheduler(
        compatibility: DesignCompatibility,
        metadataTransactionManager: PlatformTransactionManager,
        jdbc: NamedParameterJdbcTemplate,
        bounds: ReleaseBounds,
        staticSizeRefresh: org.springframework.beans.factory.ObjectProvider<CanonicalSizeRefreshService>? = null,
    ): PagesRecoveryScheduler =
        scheduler(
            compatibility,
            metadataTransactionManager,
            jdbc,
            bounds,
            staticSizeRefresh = staticSizeRefresh?.ifAvailable,
        )

    companion object {
        /** Shared scheduler factory for production and the two-store recovery tests. */
        fun scheduler(
            compatibility: DesignCompatibility,
            metadataTransactionManager: PlatformTransactionManager,
            jdbc: NamedParameterJdbcTemplate,
            bounds: ReleaseBounds,
            clock: () -> Long = System::nanoTime,
            onReport: (PagesRecoveryReport) -> Unit = {},
            recoveryDeadlineMs: Long = TimeUnit.SECONDS.toMillis(RECOVERY_TIMEOUT_SECONDS.toLong()),
            staticSizeRefresh: CanonicalSizeRefreshService? = null,
        ): PagesRecoveryScheduler =
            PagesRecoveryScheduler(
                PagesRecoverySweep(
                    compatibility,
                    TransactionTemplate(metadataTransactionManager),
                    BoundedJdbc.bounded(jdbc, RECOVERY_TIMEOUT_SECONDS, "pages.recovery").jdbcOperations,
                    minimumAge(bounds),
                    clock = clock,
                    boundRecovery =
                        compatibility.contentStores?.let { stores ->
                            { res, deadline -> stores.recoverBoundAt(res, deadline) }
                        },
                    recoveryDeadlineMs = recoveryDeadlineMs,
                ),
                onReport,
                staticSizeRefresh,
            )

        /** Twice the writer's lock budget, never less than one tick interval. */
        fun minimumAge(bounds: ReleaseBounds): Duration =
            maxOf(Duration.ofSeconds(bounds.lockWaitSeconds.toLong()).multipliedBy(2), Duration.ofMillis(SWEEP_INTERVAL_MILLIS))

        /** PT30S, `fixedDelay`: a slow tick delays the next one instead of piling onto it. */
        const val SWEEP_INTERVAL_MILLIS = 30_000L

        /** Per-statement JDBC timeout (seconds) for sweep scans and recovery transactions; socket timeout is +5 s. */
        const val RECOVERY_TIMEOUT_SECONDS = 5
    }
}

/** The `@Scheduled` adapter over [PagesRecoverySweep] — see [PagesRecoverySchedulingConfiguration]. */
class PagesRecoveryScheduler(
    private val sweep: PagesRecoverySweep,
    private val onReport: (PagesRecoveryReport) -> Unit = {},
    private val staticSizeRefresh: CanonicalSizeRefreshService? = null,
) {
    @Scheduled(fixedDelay = PagesRecoverySchedulingConfiguration.SWEEP_INTERVAL_MILLIS)
    @Suppress("TooGenericExceptionCaught") // A failed tick defers recovery; driver and library text never reach the log.
    fun sweep() {
        try {
            val report = sweep.tick()
            onReport(report)
            if (report.recovered > 0 || report.deferred > 0) {
                log.info(
                    "event=pages.recovery.tick scanned={} awaiting={} recovered={} deferred={}",
                    report.scanned,
                    report.awaiting,
                    report.recovered,
                    report.deferred,
                )
            }
            staticSizeRefresh?.tick()?.let { sizing ->
                if (sizing.attempted > 0 || sizing.reclaimed > 0) {
                    log.info(
                        "event=pages.static_sizes.tick attempted={} published={} deferred={} reclaimed={}",
                        sizing.attempted,
                        sizing.published,
                        sizing.deferred,
                        sizing.reclaimed,
                    )
                }
            }
        } catch (failure: Exception) {
            log.warn("event=pages.recovery.tick_failed cause={} sql_state={}", FailureShape.cause(failure), FailureShape.sqlState(failure))
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(PagesRecoveryScheduler::class.java)
    }
}
