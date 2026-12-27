package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/** What one protocol step decided. Only [Done] commits: a refusal or an outage leaves nothing the step wrote. */
internal sealed interface Step<out T> {
    data class Done<T>(
        val value: T,
    ) : Step<T>

    /** The request is not authorized. [reason] is for the log and the audit, never for the caller. */
    data class Refused(
        val error: OauthError,
        val reason: String,
    ) : Step<Nothing>

    /** Something the decision needs cannot answer; the same request may succeed later. */
    data class Unavailable(
        val reason: String,
    ) : Step<Nothing>
}

/** Continues with [next] when this step is done; a refusal or an outage passes through. */
internal inline fun <T, R> Step<T>.then(next: (T) -> Step<R>): Step<R> =
    when (this) {
        is Step.Done -> next(value)
        is Step.Refused -> this
        is Step.Unavailable -> this
    }

/** The value of a step that is done; anything else ends the surrounding step the same way. */
internal fun <T> Step<T>.orStop(): T =
    when (this) {
        is Step.Done -> value
        is Step.Refused -> throw StepStopped(this)
        is Step.Unavailable -> throw StepStopped(this)
    }

/** Ends a step from any depth of its checks; the surrounding [OauthTransactions.run] turns it into its [step]. */
internal class StepStopped(
    val step: Step<Nothing>,
) : RuntimeException(null, null, false, false)

internal fun refuse(
    error: OauthError,
    reason: String,
): Nothing = throw StepStopped(Step.Refused(error, reason))

internal fun unavailable(reason: String): Nothing = throw StepStopped(Step.Unavailable(reason))

/**
 * Short READ COMMITTED transactions of the protocol on the metadata primary. Lock waits and statements are bounded, so a
 * protocol request never waits for a held row longer than [bound]; running into the bound or losing the database is an
 * outage the client may retry, never a refusal.
 */
internal class OauthTransactions(
    transactionManager: PlatformTransactionManager,
    private val jdbc: NamedParameterJdbcTemplate,
    private val bound: Duration = Duration.ofSeconds(2),
) {
    private val template =
        TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    /** The caller's own transaction. There must be one, and a step that stops in it can only be rolled back. */
    private val joining =
        TransactionTemplate(transactionManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_MANDATORY }

    fun <T : Any> run(block: () -> T): Step<T> = within(template, block)

    /**
     * Runs [block] inside the caller's transaction, whose remaining statements get the same bounds. Without a transaction it
     * is an outage; a refusal or outage marks the caller's transaction for rollback.
     */
    fun <T : Any> join(block: () -> T): Step<T> = within(joining, block)

    private fun <T : Any> within(
        transaction: TransactionTemplate,
        block: () -> T,
    ): Step<T> =
        guarded {
            val value =
                transaction.execute {
                    jdbc.queryForObject(
                        "SELECT pg_catalog.set_config('lock_timeout', :bound, true) || " +
                            "pg_catalog.set_config('statement_timeout', :bound, true)",
                        mapOf("bound" to "${bound.toMillis()}ms"),
                        String::class.java,
                    )
                    block()
                }
            Step.Done(requireNotNull(value) { "a protocol transaction returns a value" })
        }

    /** A step outside a transaction, with the same mapping of refusals and outages. */
    fun <T : Any> read(block: () -> T): Step<T> = guarded { Step.Done(block()) }

    private fun <T> guarded(block: () -> Step<T>): Step<T> =
        try {
            block()
        } catch (e: StepStopped) {
            e.step
        } catch (e: DataAccessException) {
            outage(e)
        } catch (e: TransactionException) {
            outage(e)
        }

    private fun outage(e: RuntimeException): Step.Unavailable {
        LOG.warn("event=oauth.metadata_unavailable cause={}", e.javaClass.simpleName)
        return Step.Unavailable("metadata_unavailable")
    }

    private companion object {
        val LOG = LoggerFactory.getLogger(OauthTransactions::class.java)
    }
}
