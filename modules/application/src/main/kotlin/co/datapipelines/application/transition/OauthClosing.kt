package co.datapipelines.application.transition

import co.datapipelines.auth.oauth.OauthSide

/**
 * Whether the current thread closes fences for an OAuth closure, and on which side (#1239 §A.4). A fence store reports a
 * close without saying whose it was; the composite authority asks here, so Business never records a System closure.
 */
internal object OauthClosing {
    private val current = ThreadLocal<OauthSide?>()

    fun side(): OauthSide? = current.get()

    fun <T> of(
        side: OauthSide,
        block: () -> T,
    ): T {
        val outer = current.get()
        current.set(side)
        try {
            return block()
        } finally {
            if (outer == null) current.remove() else current.set(outer)
        }
    }
}
