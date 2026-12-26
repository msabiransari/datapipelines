package co.datapipelines.auth

import co.datapipelines.persistence.ScheduledJob
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The four validated OIDC endpoint addresses pinned on a provider row (#1411 D6). */
data class PinnedOidcEndpoints(
    val authorizationUri: String?,
    val tokenUri: String?,
    val jwksUri: String?,
    val userInfoUri: String?,
)

/**
 * Whether a discovered OIDC document's normalized endpoints match the stored pins (#1411 D6).
 * Matches the four endpoint fields compared by `replacesEntryTrust` (absent `userinfo_endpoint` equals stored null).
 */
fun oidcEndpointsMatch(
    stored: PinnedOidcEndpoints,
    discovered: PinnedOidcEndpoints,
): Boolean =
    stored.authorizationUri == discovered.authorizationUri &&
        stored.tokenUri == discovered.tokenUri &&
        stored.jwksUri == discovered.jwksUri &&
        stored.userInfoUri == discovered.userInfoUri

/**
 * Bounded background renewal of pinned OIDC provider metadata before it expires (#1411 D2–D9, D12).
 *
 * Runs as the first step of the hourly retention tick on every replica. Reads at most [pageSize] active,
 * non-reserved OIDC providers due within [renewalLeadTime], advancing an in-memory cursor in database `id`
 * order so failing providers cannot starve healthy ones. Starts a renewal only while less than
 * [startBudgetNanos] of monotonic time have elapsed since before the page read.
 *
 * Outbound requests run outside any database transaction (D4); a changed discovery endpoint fails before
 * the JWKS GET (D6). The guarded write commits `metadata_expires_at` and one `provider.metadata_renew`
 * audit row in one metadata transaction without moving `revision`, `trust_revision` or `current_version` (D5).
 */
@Suppress("LongParameterList")
class ProviderMetadataRenewal(
    private val repository: AuthProviderRepository,
    private val metadataHttpClient: ProviderMetadataHttpClient,
    transactionManager: PlatformTransactionManager,
    meterRegistry: MeterRegistry? = null,
    private val clock: () -> Instant = Instant::now,
    private val nowNanos: () -> Long = System::nanoTime,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
    private val startBudgetNanos: Long = DEFAULT_START_BUDGET_NANOS,
    private val renewalLeadTime: Duration = DEFAULT_RENEWAL_LEAD_TIME,
) {
    private val transactions = TransactionTemplate(transactionManager)

    @Volatile
    private var lastStartedProviderId: UUID? = null

    private val failedTicks: Counter? =
        meterRegistry?.let { registry ->
            Counter
                .builder(ScheduledJob.FAILED_TICK_METER)
                .description(ScheduledJob.FAILED_TICK_DESCRIPTION)
                .tag(ScheduledJob.JOB_TAG, ScheduledJob.PROVIDER_METADATA_RENEWAL.tag)
                .register(registry)
        }

    data class RenewalOutcome(
        val attempted: Int,
        val renewed: Int,
        val skipped: Int,
        val failed: Int,
    )

    private enum class AttemptResult {
        RENEWED,
        SKIPPED,
        FAILED,
    }

    fun renewOnce(): RenewalOutcome {
        val passStartNanos = nowNanos()
        val dueBy = clock().plus(renewalLeadTime)
        val page = repository.listDueOidcProviders(dueBy, lastStartedProviderId, pageSize)
        var renewed = 0
        var skipped = 0
        var failed = 0
        for (row in page) {
            if (Thread.currentThread().isInterrupted || nowNanos() - passStartNanos >= startBudgetNanos) break
            lastStartedProviderId = row.id
            when (attemptRenewal(row)) {
                AttemptResult.RENEWED -> renewed++
                AttemptResult.SKIPPED -> skipped++
                AttemptResult.FAILED -> failed++
            }
        }
        if (failed > 0) {
            failedTicks?.increment()
        }
        return RenewalOutcome(
            attempted = renewed + skipped + failed,
            renewed = renewed,
            skipped = skipped,
            failed = failed,
        )
    }

    @Suppress("TooGenericExceptionCaught") // D12: one provider's failure of any kind ends only its own attempt
    private fun attemptRenewal(row: AuthProviderRow): AttemptResult =
        try {
            val expectedExpiresAt =
                row.metadataExpiresAt
                    ?: throw ProviderMetadataException("missing_metadata_expiry", "Provider has no metadata_expires_at")
            val pinned = fetchRenewed(row)
            if (commitRenewal(row, expectedExpiresAt, pinned)) {
                LOG.info(
                    "event=auth.provider_metadata_renewed provider_id={} registration_id={} expires_at={}",
                    row.id,
                    row.registrationId,
                    pinned.expiresAt,
                )
                AttemptResult.RENEWED
            } else {
                LOG.debug(
                    "Provider metadata renewal skipped due to concurrent change: provider_id={} registration_id={}",
                    row.id,
                    row.registrationId,
                )
                AttemptResult.SKIPPED
            }
        } catch (e: ProviderMetadataException) {
            logFailure(row, e.reasonCode)
            AttemptResult.FAILED
        } catch (e: RuntimeException) {
            logFailure(row, e.javaClass.simpleName)
            AttemptResult.FAILED
        }

    private fun fetchRenewed(row: AuthProviderRow): PinnedOidcMetadata =
        metadataHttpClient.renewOidcMetadata(
            expectedIssuerUri = row.issuerUri.orEmpty(),
            discoveryUri = row.discoveryUri.orEmpty(),
            storedEndpoints =
                PinnedOidcEndpoints(
                    authorizationUri = row.authorizationUri,
                    tokenUri = row.tokenUri,
                    jwksUri = row.jwksUri,
                    userInfoUri = row.userInfoUri,
                ),
            approvedOrigins = row.approvedOrigins.toSet(),
        )

    private fun commitRenewal(
        row: AuthProviderRow,
        expectedExpiresAt: Instant,
        pinned: PinnedOidcMetadata,
    ): Boolean =
        requireNotNull(
            transactions.execute {
                val updated =
                    repository.renewProviderMetadataExpiry(
                        providerId = row.id,
                        expectedRevision = row.revision,
                        expectedExpiresAt = expectedExpiresAt,
                        newExpiresAt = pinned.expiresAt,
                    )
                if (updated == 0) {
                    false
                } else {
                    repository.appendAudit(
                        correlationId = UUID.randomUUID(),
                        actorUserId = null,
                        providerId = row.id,
                        action = AUDIT_ACTION,
                        outcome = AUDIT_OUTCOME_ALLOWED,
                        reasonCode = AUDIT_REASON_RENEWED,
                        beforeRevision = row.revision,
                        afterRevision = row.revision,
                        details =
                            mapOf(
                                "metadata_digest" to pinned.metadataDigest,
                                "jwks_digest" to pinned.jwksDigest,
                                "previous_expires_at" to expectedExpiresAt.toString(),
                                "new_expires_at" to pinned.expiresAt.toString(),
                            ),
                    )
                    true
                }
            },
        )

    private fun logFailure(
        row: AuthProviderRow,
        reason: String,
    ) {
        LOG.warn(
            "event=auth.provider_metadata_renewal_failed provider_id={} registration_id={} reason={} expires_at={}",
            row.id,
            row.registrationId,
            reason,
            row.metadataExpiresAt,
        )
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 10
        val DEFAULT_RENEWAL_LEAD_TIME: Duration = Duration.ofHours(12)
        val DEFAULT_START_BUDGET_NANOS: Long = Duration.ofSeconds(60).toNanos()
        const val AUDIT_ACTION = "provider.metadata_renew"
        const val AUDIT_OUTCOME_ALLOWED = "ALLOWED"
        const val AUDIT_REASON_RENEWED = "renewed"
        private val LOG = LoggerFactory.getLogger(ProviderMetadataRenewal::class.java)
    }
}
