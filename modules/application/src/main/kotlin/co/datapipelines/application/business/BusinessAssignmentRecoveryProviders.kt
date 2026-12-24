package co.datapipelines.application.business

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import java.time.Instant

/**
 * The only caller of the two installed recovery providers. A provider that throws has answered "unavailable": the
 * attempt goes on with an observation that proves nothing, so that the command is refused and audited like any other.
 * That covers checked exceptions too: an adapter written in Kotlin can throw an IOException without declaring it.
 */
internal class BusinessAssignmentRecoveryProviders(
    private val scopeObserver: BusinessAssignmentScopeObserver?,
    private val evidenceProvider: BusinessAssignmentEvidenceProvider?,
) {
    val observesScope: Boolean get() = scopeObserver != null

    val providesEvidence: Boolean get() = evidenceProvider != null

    /** Null only when no observer is installed. */
    fun observe(scope: BusinessAssignmentRecoveryScope): BusinessAssignmentScopeObservation? =
        scopeObserver?.let { observer ->
            guarded(SCOPE_OBSERVER, UnavailableScope) { observer.observe(scope).orClosed(SCOPE_OBSERVER, ::PinnedScope) }
        }

    /** Null when no provider is installed or when it holds no evidence for [scope]. */
    fun observe(
        scope: BusinessAssignmentRecoveryScope,
        deadline: Instant,
    ): BusinessAssignmentEvidenceObservation? =
        evidenceProvider?.let { provider ->
            guarded(EVIDENCE_PROVIDER, UnavailableEvidence) {
                provider.observe(scope, deadline)?.orClosed(EVIDENCE_PROVIDER, ::PinnedEvidence)
            }
        }

    /** Reads the observation's facts once, now; an observation whose facts cannot be read is closed again. */
    private fun <T : AutoCloseable, R> T.orClosed(
        provider: String,
        pin: (T) -> R,
    ): R {
        var pinned = false
        try {
            return pin(this).also { pinned = true }
        } finally {
            if (!pinned) closeQuietly(provider, this)
        }
    }

    private class PinnedScope(
        private val observed: BusinessAssignmentScopeObservation,
    ) : BusinessAssignmentScopeObservation {
        override val admission = observed.admission

        override fun isCurrent(): Boolean = currentOrFalse(SCOPE_OBSERVER, observed::isCurrent)

        override fun close() = closeQuietly(SCOPE_OBSERVER, observed)
    }

    private class PinnedEvidence(
        private val observed: BusinessAssignmentEvidenceObservation,
    ) : BusinessAssignmentEvidenceObservation {
        override val continuations = observed.continuations
        override val settlements = observed.settlements

        override fun isCurrent(): Boolean = currentOrFalse(EVIDENCE_PROVIDER, observed::isCurrent)

        override fun close() = closeQuietly(EVIDENCE_PROVIDER, observed)
    }

    private object UnavailableScope : BusinessAssignmentScopeObservation {
        override val admission = BusinessAssignmentScopeAdmission.Unknown

        override fun isCurrent() = false

        override fun close() = Unit
    }

    private object UnavailableEvidence : BusinessAssignmentEvidenceObservation {
        override val continuations = emptyList<BusinessAssignmentContinuationEvidence>()
        override val settlements = emptyList<BusinessAssignmentSettlementEvidence>()

        override fun isCurrent() = false

        override fun close() = Unit
    }

    companion object {
        private const val SCOPE_OBSERVER = "scope_observer"
        private const val EVIDENCE_PROVIDER = "evidence_provider"
        private val log = LoggerFactory.getLogger(BusinessAssignmentRecoveryProviders::class.java)

        /** True for the answer of a provider that threw, and for no answer a provider gave itself. */
        fun isUnavailable(observation: AutoCloseable?): Boolean = observation === UnavailableScope || observation === UnavailableEvidence

        @Suppress("TooGenericExceptionCaught") // Whatever a provider throws, it proved nothing.
        private fun <T> guarded(
            provider: String,
            unavailable: T,
            call: () -> T,
        ): T =
            try {
                call()
            } catch (ex: Exception) {
                logFailure(provider, "observe", ex)
                unavailable
            }

        /** The check reads the caller's transaction: a failure of the database stays one, any other proves nothing. */
        @Suppress("TooGenericExceptionCaught")
        private fun currentOrFalse(
            provider: String,
            check: () -> Boolean,
        ): Boolean =
            try {
                check()
            } catch (ex: DataAccessException) {
                throw ex
            } catch (ex: Exception) {
                logFailure(provider, "is_current", ex)
                false
            }

        /** Closed after the decision: a failure here may replace neither a committed answer nor the refusal's audit. */
        @Suppress("TooGenericExceptionCaught")
        private fun closeQuietly(
            provider: String,
            observation: AutoCloseable,
        ) = try {
            observation.close()
        } catch (ex: Exception) {
            logFailure(provider, "close", ex)
        }

        /** The provider's own message may name people or evidence, so only its type is logged. */
        private fun logFailure(
            provider: String,
            step: String,
            cause: Exception,
        ) {
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            log.warn("Business recovery provider failed: provider={} step={} failure={}", provider, step, cause.javaClass.simpleName)
        }
    }
}
