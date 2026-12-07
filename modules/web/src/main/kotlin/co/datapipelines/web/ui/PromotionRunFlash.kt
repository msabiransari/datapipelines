package co.datapipelines.web.ui

import jakarta.servlet.http.HttpSession
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * #523 (§F) — the promotion page's HELD result. What R6 asks the result block to show (per step, per release) does not
 * fit a query string, so the press holds it here and the redirect carries only a token.
 *
 * It borrows [ReleaseFlash]'s storage (one session attribute, a time limit) and NOT its reading rule: a take that does
 * not match removes NOTHING, so a stale link can never destroy a fresh result. The one exception is an entry past its
 * time limit, which any take removes.
 *
 * ## One lock
 * [hold], [take] and the removal of an expired entry each run WHOLLY inside this bean's one private lock, for every
 * session: a replacement and a consumption can never interleave. It is not `WebUtils.getSessionMutex` (that returns the
 * container's session object unless an `HttpSessionMutexListener` is registered, and none is). What it covers is a read
 * and a write of one attribute.
 *
 * The token is never logged.
 */
class PromotionRunFlash(
    private val clock: Clock = Clock.systemUTC(),
    /** A hook between [take]'s read and its removal — the race test parks a thread here; production leaves it empty. */
    private val afterRead: () -> Unit = {},
) {
    private val lock = Any()

    /** What one press held: the run's tree (§C) or a refusal before the first push. */
    sealed interface Content {
        /** The run's tree, as [co.datapipelines.web.pipelines.PromotionRun.asTree] built it. */
        data class Run(
            val tree: Map<String, Any?>,
        ) : Content {
            val state: String get() = tree["state"] as String
        }

        /** A refusal before the first push: the code, the message and the details as the refusal carried them. */
        data class Refusal(
            val code: String,
            val message: String,
            val details: Map<String, Any?>,
        ) : Content
    }

    /** One held entry: the token, its owner, its workspace, when it was held, and its content. */
    data class Entry(
        val token: String,
        val actor: UUID,
        val workspace: UUID,
        val heldAt: Instant,
        val content: Content,
    )

    /** Replaces this session's entry with [content] and answers the new token. */
    fun hold(
        session: HttpSession,
        actor: UUID,
        workspace: UUID,
        content: Content,
    ): String =
        synchronized(lock) {
            val token = UUID.randomUUID().toString()
            session.setAttribute(SESSION_KEY, Entry(token, actor, workspace, clock.instant(), content))
            token
        }

    /**
     * As one step: the entry, removed, when [token], [actor], [workspace] and the time limit ALL match; otherwise nothing,
     * and nothing removed — except an entry past its time limit, which is removed.
     */
    fun take(
        session: HttpSession,
        token: String,
        actor: UUID,
        workspace: UUID,
    ): Entry? =
        synchronized(lock) {
            val entry = session.getAttribute(SESSION_KEY) as? Entry ?: return@synchronized null
            afterRead()
            val expired = Duration.between(entry.heldAt, clock.instant()) > TTL
            when {
                expired -> {
                    session.removeAttribute(SESSION_KEY)
                    null
                }

                entry.token == token && entry.actor == actor && entry.workspace == workspace -> {
                    session.removeAttribute(SESSION_KEY)
                    entry
                }

                else -> {
                    null
                }
            }
        }

    companion object {
        /** The session attribute's one key; a new press replaces whatever it held. */
        const val SESSION_KEY = "dp.promotion.run.flash"

        /** The held result's lifetime, from [hold]: the result is about the press that JUST happened. */
        val TTL: Duration = Duration.ofSeconds(60)
    }
}
