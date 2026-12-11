package co.datapipelines.integration

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The end-of-trickle wait of [ManagedLakeReadsTrickleE2eTest]: a thread — and, when the run owns one, the
 * event that announces its real end — is waited for within the product's own patience for the chain the
 * thread may still be in ([productRequestChainMillis], read by reflection so the test tree never restates
 * the factors). On expiry the failure carries the waited-for state and the caller's diagnostic clue, so a
 * red names where the thread was instead of saying only that a fixed patience ran out.
 *
 * A pure helper: no Spring, no fixture, no container. [ThreadEndWaitTest] is its unit test;
 * the trickle class's three sites are its only callers.
 */
internal object ThreadEndWait {
    /**
     * The product's whole-request chain patience (90,100 ms at the SHA that introduced this helper): one
     * thread's full retry ladder from trigger to last attempt. Read once per process; a class or method that
     * moved fails by name, never by falling back to a constant.
     */
    internal val productRequestChainMillis: Long by lazy { reflectRequestChainMillis(PRODUCT_BOUNDS_CLASS, REQUEST_CHAIN_METHOD) }

    /**
     * Waits for [latch] (the thread's own end-of-run event, when given) and then for every [threads] to die,
     * against one shared deadline of [boundMillis] from entry. Returns the elapsed milliseconds on success —
     * the caller's success line. On expiry throws [AssertionError] with the site [label], the elapsed time,
     * the bound, the latch state, every still-alive thread's name, state and stack, and [clue] — which is
     * evaluated only now, so a green site pays nothing for its diagnostics.
     */
    internal fun awaitEnd(
        label: String,
        boundMillis: Long,
        latch: CountDownLatch? = null,
        threads: List<Thread> = emptyList(),
        clue: () -> String = { "" },
    ): Long {
        val start = System.nanoTime()
        var expired = latch?.let { !it.await(boundMillis, TimeUnit.MILLISECONDS) } ?: false
        threads.forEach { thread ->
            val remaining = boundMillis - elapsedSince(start)
            if (remaining > 0) thread.join(remaining)
            if (thread.isAlive) expired = true
        }
        val elapsed = elapsedSince(start)
        if (!expired) return elapsed
        throw AssertionError(endOfWaitFailure(label, boundMillis, elapsed, latch, threads, clue()))
    }

    /**
     * Reads [methodName] on [className] with every defaulted argument at its default: the product computes
     * the bound, the test never restates it. Any reflective failure is an [AssertionError] naming the class
     * and method — a move or rename is a red, not a silent fallback.
     */
    internal fun reflectRequestChainMillis(
        className: String,
        methodName: String,
    ): Long =
        try {
            val bounds = Class.forName(className)
            val instance = bounds.getDeclaredField("INSTANCE").get(null)
            bounds
                .getMethod(
                    methodName,
                    bounds,
                    java.lang.Long.TYPE,
                    java.lang.Integer.TYPE,
                    java.lang.Long.TYPE,
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE,
                    Any::class.java,
                ).invoke(null, instance, 0L, 0, 0L, 0, ALL_DEFAULTS_MASK, null) as Long
        } catch (failure: ReflectiveOperationException) {
            throw AssertionError(
                "the product request-chain bound is unreadable: $className.$methodName moved or renamed — " +
                    "update the reflection instead of restating the factors",
                failure,
            )
        }

    private fun endOfWaitFailure(
        label: String,
        boundMillis: Long,
        elapsed: Long,
        latch: CountDownLatch?,
        threads: List<Thread>,
        clue: String,
    ): String =
        buildString {
            append("READER_END site=").append(label)
            append(" waited_ms=").append(elapsed)
            append(" bound_ms=").append(boundMillis)
            latch?.let { append(" latch_open=").append(it.count != 0L) }
            threads.filter { it.isAlive }.forEach { thread ->
                append("\n  alive: ").append(thread.name).append(" state=").append(thread.state)
                thread.stackTrace.forEach { frame -> append("\n    at ").append(frame) }
            }
            if (clue.isNotBlank()) append('\n').append(clue)
        }

    private fun elapsedSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / NANOS_PER_MILLI

    private const val PRODUCT_BOUNDS_CLASS = "co.datapipelines.datasources.LakeHttpBounds"

    private const val REQUEST_CHAIN_METHOD = "requestChainMillis\$default"

    private const val ALL_DEFAULTS_MASK = 0b1111

    private const val NANOS_PER_MILLI = 1_000_000L
}
