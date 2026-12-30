package co.datapipelines.application.pages

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One page's approved persistent sources (root and nested) scoped for metadata-only certification checks (#1352 A3). */
data class ScopedPageSources(
    val pageId: String,
    val approvedSources: Set<ExpectedDatasourceIncarnation>,
)

/** Redacted per-page metadata certification outcome for P7 sitemap selection and P8 ordinary authorized site status. */
data class ScopedPageCertificationOutcome(
    val pageId: String,
    /** True when all approved persistent source incarnations still match (kept true on missing certification!). */
    val sourceCurrent: Boolean,
    /** True when all approved persistent sources are both current and certified (or the page has zero persistent sources). */
    val eligible: Boolean,
    /** Redacted missing requirement indicator: true only when source identity matches but certification is missing. */
    val certificationRequired: Boolean,
)

/** Whole-call result of [PagesCertificationLookupService.checkPages]. */
sealed interface ScopedPagesCertificationResult {
    data class Resolved(
        val pages: Map<String, ScopedPageCertificationOutcome>,
    ) : ScopedPagesCertificationResult

    /** Register absent, unreadable, or lookup timed out: P7/P8 map to 503 `page.unavailable` with zero partial output. */
    data object Unavailable : ScopedPagesCertificationResult
}

/**
 * Scoped A3 metadata certification lookup shared by P7 authorized sitemap selection and P8 ordinary authorized
 * site status (#1352 A3).
 *
 * - Takes ZERO P6 source-execution admission (works even while [RefusingPagesExecutionAdmission] is wired).
 * - Opens zero customer connections, executes zero pipelines, and issues zero certifications.
 * - Batches distinct approved persistent sources across all scoped pages (root and children) into one metadata query.
 * - Skips the certification register completely when the distinct source set is empty.
 * - Shares [DatasourceRegistry]'s per-instance `datasource.certification_{missing,unreadable}` event state with leases.
 * - Returns only redacted requirement outcomes (zero internal incarnation IDs, generations, or `evidence_ref`).
 */
class PagesCertificationLookupService(
    private val datasourceRegistry: DatasourceRegistry,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    /** Convenience overload accepting `pageId -> (datasourceName -> incarnationId)` maps without exposing `:modules:datasources` types. */
    fun checkPagesByMap(
        workspaceId: UUID,
        pages: Map<String, Map<String, UUID>>,
        deadlineNanos: Long = nanoClock() + TimeUnit.MILLISECONDS.toNanos(DEFAULT_DEADLINE_MS),
    ): ScopedPagesCertificationResult =
        checkPages(
            workspaceId = workspaceId,
            pages =
                pages.map { (pageId, sources) ->
                    ScopedPageSources(
                        pageId = pageId,
                        approvedSources = sources.entries.mapTo(linkedSetOf()) { (name, inc) -> ExpectedDatasourceIncarnation(name, inc) },
                    )
                },
            deadlineNanos = deadlineNanos,
        )

    /**
     * Checks current workspace-visible incarnation and certification for every distinct approved persistent source
     * referenced by [pages] within [workspaceId] and [deadlineNanos].
     */
    fun checkPages(
        workspaceId: UUID,
        pages: List<ScopedPageSources>,
        deadlineNanos: Long = nanoClock() + TimeUnit.MILLISECONDS.toNanos(DEFAULT_DEADLINE_MS),
    ): ScopedPagesCertificationResult {
        val distinctSources =
            pages
                .flatMapTo(linkedSetOf()) { it.approvedSources }
        if (distinctSources.isEmpty()) {
            val allEligible =
                pages.associate { page ->
                    page.pageId to
                        ScopedPageCertificationOutcome(
                            pageId = page.pageId,
                            sourceCurrent = true,
                            eligible = true,
                            certificationRequired = false,
                        )
                }
            return ScopedPagesCertificationResult.Resolved(allEligible)
        }
        val remainingNanos = deadlineNanos - nanoClock()
        if (remainingNanos <= 0L) {
            return ScopedPagesCertificationResult.Unavailable
        }
        val timeoutSeconds = ((remainingNanos + NANOS_CEILING_OFFSET) / NANOS_PER_SECOND).coerceAtLeast(1L).toInt()
        val batch = datasourceRegistry.checkCertifiedSources(workspaceId, distinctSources, timeoutSeconds)
        if (deadlineNanos - nanoClock() <= 0L) {
            return ScopedPagesCertificationResult.Unavailable
        }
        return when (batch) {
            ScopedCertificationBatchResult.RegisterUnavailable -> {
                ScopedPagesCertificationResult.Unavailable
            }

            is ScopedCertificationBatchResult.Resolved -> {
                val outcomes =
                    pages.associate { page ->
                        page.pageId to summarizePage(page, batch.statuses)
                    }
                ScopedPagesCertificationResult.Resolved(outcomes)
            }
        }
    }

    private fun summarizePage(
        page: ScopedPageSources,
        statuses: Map<ExpectedDatasourceIncarnation, ScopedCertificationStatus>,
    ): ScopedPageCertificationOutcome {
        if (page.approvedSources.isEmpty()) {
            return ScopedPageCertificationOutcome(page.pageId, sourceCurrent = true, eligible = true, certificationRequired = false)
        }
        var stale = false
        var missingCert = false
        for (source in page.approvedSources) {
            when (statuses[source] ?: ScopedCertificationStatus.SOURCE_STALE) {
                ScopedCertificationStatus.CERTIFIED -> Unit
                ScopedCertificationStatus.CERTIFICATION_MISSING -> missingCert = true
                ScopedCertificationStatus.SOURCE_STALE -> stale = true
            }
        }
        return ScopedPageCertificationOutcome(
            pageId = page.pageId,
            sourceCurrent = !stale,
            eligible = !stale && !missingCert,
            certificationRequired = !stale && missingCert,
        )
    }

    companion object {
        const val DEFAULT_DEADLINE_MS: Long = 3_000L
        private const val NANOS_PER_SECOND: Long = 1_000_000_000L
        private const val NANOS_CEILING_OFFSET: Long = 999_999_999L
    }
}
