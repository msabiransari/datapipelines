package co.datapipelines.application.charts

import co.datapipelines.scripting.Availability
import co.datapipelines.scripting.EvaluationLimits
import co.datapipelines.scripting.JavaScriptEngine
import co.datapipelines.scripting.JavaScriptRuntime
import co.datapipelines.scripting.ScriptEvaluationPool
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import java.math.BigDecimal
import java.time.Duration
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * I6 / A3 (design record 2026-11-14-js-rendered-charts §8; brief 985 A.5, G3; on the product's entry since brief 986
 * D10, G5): for every chart fixture at every frame `jsRenderedEmit` drew, the PRODUCT's chart entry
 * ([JsRenderedChartEngine.renderText]: the counted program, `JavaScriptEngine.call`, the script pool and the product's
 * limits) answers the SAME input text with the same canonical JSON text as Node, byte for byte; and the primitives of
 * that answer meet I1, I2, I4 and I5 (A2's second half), checked in the sandbox by the one checker the Node suite runs
 * (`geometry.js`). LA11's helper chooses the same ink in both runtimes (G13).
 *
 * The `_layout` fixture is not part of it: the label row's identity across the runtimes is carried by every chart
 * fixture, whose `render` runs it.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JsRenderedIdentityTest {
    private val sandbox = JsRenderedSandbox()

    // Dedicated Graal isolate and evaluation pool at the product's exact sizes (4 running, 64 queued,
    // 30 s grace) so any timeout, interruption, or native Graal stall here stays isolated from other
    // chart test classes sharing ChartEngines.
    private val identityRuntime =
        JavaScriptRuntime().also { runtime ->
            val availability = runtime.availability()
            check(
                availability is Availability.Available,
            ) { "the JavaScript isolate is unavailable, the chart identity tests cannot run: $availability" }
        }
    private val evaluationPool =
        ScriptEvaluationPool(POOL_SIZE, POOL_QUEUE, Duration.ofSeconds(GRACE_SECONDS), ScriptEvaluationPool.SYSTEM)
    private val chartEngine =
        JsRenderedChartEngine(JavaScriptEngine(identityRuntime), evaluationPool, JsRenderedSandbox.LIMITS)
    private var frameExecutor: ExecutorService = newFrameExecutor()
    private var poolUnquiesced: Throwable? = null

    private fun newDaemonPool(
        size: Int,
        prefix: String,
    ): ExecutorService {
        val seq = AtomicInteger(0)
        return Executors.newFixedThreadPool(size) { task ->
            Thread(task, "$prefix-${seq.incrementAndGet()}").apply { isDaemon = true }
        }
    }

    private fun newFrameExecutor(): ExecutorService = newDaemonPool(workerCount(), "chart-identity-frame")

    private fun requireQuiesced() {
        poolUnquiesced?.let { prior ->
            throw IllegalStateException("prior chart fixture did not reach quiescence", prior)
        }
        val abandonedAlive = evaluationPool.abandonedThreadsAlive()
        check(abandonedAlive == 0) {
            "prior chart evaluation left $abandonedAlive abandoned script-eval thread(s) alive"
        }
    }

    private fun awaitAbandonedEvalThreads(deadlineNanos: Long): Pair<Int, Boolean> {
        var alive = evaluationPool.abandonedThreadsAlive()
        if (alive == 0) return 0 to false
        var interrupted = false
        while (alive > 0) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) break
            val sleepMillis = minOf(ABANDONED_POLL_MILLIS, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L))
            try {
                Thread.sleep(sleepMillis)
            } catch (_: InterruptedException) {
                interrupted = true
            }
            alive = evaluationPool.abandonedThreadsAlive()
        }
        return alive to interrupted
    }

    private fun runPermitProbeAttempt(
        probePool: ExecutorService,
        attemptMs: Long,
        deadlineNanos: Long,
    ): Pair<Boolean, Boolean> {
        val entered = CountDownLatch(POOL_SIZE)
        val probeLimits = EvaluationLimits(wallClock = Duration.ofMillis(attemptMs), maxDepth = 1)
        val futures =
            List(POOL_SIZE) {
                probePool.submit(
                    Callable {
                        evaluationPool.run(probeLimits, "identity-quiesce-probe") {
                            entered.countDown()
                            entered.await(attemptMs, TimeUnit.MILLISECONDS)
                        }
                    },
                )
            }
        var batchSucceeded = true
        var interrupted = false
        for (future in futures) {
            val (ok, intr) = awaitFramePermitProbe(future, deadlineNanos)
            if (intr) interrupted = true
            if (!ok) batchSucceeded = false
        }
        return batchSucceeded to interrupted
    }

    /**
     * Proves every permit of [evaluationPool] is free by acquiring all [POOL_SIZE] running slots
     * simultaneously with a short barrier. Catches both timeout-abandoned threads and any evaluator
     * thread whose caller was interrupted before permit handover.
     */
    private fun awaitAllPoolPermitsFree(deadlineNanos: Long): Pair<Boolean, Boolean> {
        val probePool = newDaemonPool(POOL_SIZE, "chart-identity-permit-probe")
        var interrupted = false
        var allAcquired = false
        try {
            while (!allAcquired) {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) break
                val attemptMs = minOf(PERMIT_PROBE_MILLIS, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L))
                val (ok, intr) = runPermitProbeAttempt(probePool, attemptMs, deadlineNanos)
                if (intr) interrupted = true
                if (ok) allAcquired = true
            }
        } finally {
            probePool.shutdown()
            val (_, drainInterrupted) = awaitTerminationUninterruptibly(probePool, EXECUTOR_DRAIN_SECONDS)
            if (drainInterrupted) interrupted = true
        }
        return allAcquired to interrupted
    }

    private fun awaitFramePermitProbe(
        future: Future<Boolean>,
        deadlineNanos: Long,
    ): Pair<Boolean, Boolean> {
        var interrupted = false
        while (true) {
            val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
            try {
                return future.get(remainingNanos, TimeUnit.NANOSECONDS) to interrupted
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (_: ExecutionException) {
                return false to interrupted
            } catch (_: TimeoutException) {
                return false to interrupted
            }
        }
    }

    private fun awaitTerminationUninterruptibly(
        pool: ExecutorService,
        seconds: Long,
    ): Pair<Boolean, Boolean> {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        var interrupted = false
        while (true) {
            val remainingNanos = (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)
            try {
                return pool.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS) to interrupted
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    }

    private fun recordPoolUnquiesced(error: Throwable) {
        val prior = poolUnquiesced
        if (prior == null) poolUnquiesced = error else prior.addSuppressed(error)
    }

    private fun attachFailure(
        primary: Throwable?,
        secondary: Throwable,
    ): Throwable {
        if (primary == null) return secondary
        primary.addSuppressed(secondary)
        return primary
    }

    private fun drainEvaluationPool(): Pair<Throwable?, Boolean> {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXECUTOR_DRAIN_SECONDS)
        val (alive, intr1) = awaitAbandonedEvalThreads(deadlineNanos)
        val (allPermitsFree, intr2) =
            if (alive == 0) awaitAllPoolPermitsFree(deadlineNanos) else (false to false)
        val interrupted = intr1 || intr2
        val error =
            when {
                alive > 0 -> {
                    IllegalStateException(
                        "chart evaluation pool still has $alive abandoned script-eval thread(s) alive after ${EXECUTOR_DRAIN_SECONDS}s",
                    )
                }

                !allPermitsFree -> {
                    IllegalStateException(
                        "chart evaluation pool did not return all $POOL_SIZE running permits within ${EXECUTOR_DRAIN_SECONDS}s",
                    )
                }

                else -> {
                    null
                }
            }
        return error to interrupted
    }

    private fun closeBoundedDaemon(
        threadName: String,
        action: () -> Unit,
    ): Boolean {
        val closer = Thread({ runCatching(action) }, threadName).apply { isDaemon = true }
        closer.start()
        return try {
            closer.join(CLOSE_TIMEOUT_MILLIS)
            false
        } catch (_: InterruptedException) {
            true
        }
    }

    private fun closeResources(
        unquiesced: Boolean,
        priorFailure: Throwable?,
    ): Pair<Throwable?, Boolean> {
        var failure = priorFailure
        var interrupted = false
        if (unquiesced) {
            if (closeBoundedDaemon("chart-identity-sandbox-close") { sandbox.close() }) interrupted = true
            if (closeBoundedDaemon("chart-identity-runtime-close") { identityRuntime.close() }) interrupted = true
            return failure to interrupted
        }
        runCatching { sandbox.close() }.exceptionOrNull()?.let { failure = attachFailure(failure, it) }
        runCatching { identityRuntime.close() }.exceptionOrNull()?.let { failure = attachFailure(failure, it) }
        return failure to interrupted
    }

    private fun drainFrameExecutorForClose(): Pair<Throwable?, Boolean> {
        if (poolUnquiesced != null) {
            frameExecutor.shutdownNow()
            val (_, drainIntr) = awaitTerminationUninterruptibly(frameExecutor, CLOSE_DRAIN_SECONDS)
            return null to drainIntr
        }
        frameExecutor.shutdown()
        val (terminated, drainInterrupted) = awaitTerminationUninterruptibly(frameExecutor, EXECUTOR_DRAIN_SECONDS)
        var interrupted = drainInterrupted
        var failure: Throwable? =
            if (terminated) {
                null
            } else {
                IllegalStateException("chart identity frame executor did not drain within ${EXECUTOR_DRAIN_SECONDS}s")
            }
        if (failure != null || evaluationPool.abandonedThreadsAlive() > 0) {
            val (poolError, poolInterrupted) = drainEvaluationPool()
            if (poolInterrupted) interrupted = true
            if (poolError != null) failure = attachFailure(failure, poolError)
        }
        return failure to interrupted
    }

    @AfterAll
    fun close() {
        var interrupted = false
        var closeFailure: Throwable? = null
        try {
            val (drainFailure, drainInterrupted) = drainFrameExecutorForClose()
            closeFailure = drainFailure
            interrupted = drainInterrupted
        } finally {
            val (finalFailure, closeInterrupted) = closeResources(poolUnquiesced != null || closeFailure != null, closeFailure)
            closeFailure = finalFailure
            if (interrupted || closeInterrupted) Thread.currentThread().interrupt()
        }
        closeFailure?.let { throw it }
    }

    /** `bar/<name>/<w>x<h>` → grouped by `bar/<name>`, frames in emitted order. */
    private val pictures: Map<String, List<String>> by lazy {
        ChartGuardFiles
            .resource("${ChartGuardFiles.EMITTED}/index.txt")
            .lines()
            .filter(String::isNotBlank)
            .groupBy({ it.substringBeforeLast('/') }, { it.substringAfterLast('/') })
    }

    @Test
    fun `Node emitted every chart fixture of the source tree, each at the same frames, and nothing else`() {
        val expected = ChartGuardFiles.fixtureTypes().flatMap { t -> ChartGuardFiles.chartFixtures(t).map { "$t/$it" } }.toSet()
        expected.size shouldBeGreaterThanOrEqual FIXTURE_FLOOR
        pictures.keys shouldBe expected
        val frames = pictures.values.first()
        frames.size shouldBeGreaterThanOrEqual FRAME_FLOOR
        pictures.filterValues { it != frames }.keys.toList() shouldBe emptyList()
    }

    @TestFactory
    fun `the product's entry draws each chart fixture byte for byte as Node did, and the picture meets I1 I2 I4 I5`(): List<DynamicTest> {
        check(pictures.size >= FIXTURE_FLOOR) { "only ${pictures.size} chart fixtures emitted (floor $FIXTURE_FLOOR)" }
        return pictures.entries
            .chunked(CHECK_BATCH_FIXTURES)
            .flatMap { batch ->
                val batchOutcome = lazy { runCatching { evaluateFixtureBatch(batch) } }
                batch.map { entry ->
                    val (fixture, frames) = entry
                    DynamicTest.dynamicTest(fixture) {
                        val evaluated =
                            batchOutcome.value.fold(
                                onSuccess = { it.getValue(fixture) },
                                onFailure = { batchError ->
                                    // If a batch threw an ordinary exception while the evaluation pool remained
                                    // quiesced, re-run this single fixture alone so only the offending case fails.
                                    if (shouldRethrowBatchFailure(batchError)) throw batchError
                                    evaluateFixtureBatch(listOf(entry)).getValue(fixture)
                                },
                            )
                        assertEvaluatedPicturesOf(fixture, frames, evaluated.first, evaluated.second)
                    }
                }
            }
    }

    private fun shouldRethrowBatchFailure(error: Throwable): Boolean =
        isFatalFailure(error) || Thread.currentThread().isInterrupted || poolUnquiesced != null

    private fun isFatalFailure(root: Throwable): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val queue = ArrayDeque<Throwable>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!seen.add(current)) continue
            if (current is Error || current is InterruptedException) return true
            current.cause?.let(queue::addLast)
            current.suppressed.forEach(queue::addLast)
        }
        return false
    }

    private fun workerCount(): Int =
        (System.getProperty("dp.chart.guard.workers")?.toIntOrNull() ?: DEFAULT_WORKERS).coerceIn(1, MAX_WORKERS)

    private data class TimedFrame(
        val value: String,
        val completedNanos: Long,
    )

    private data class FrameWaitOutcome(
        val value: String?,
        val failure: Throwable?,
        val interrupted: Boolean,
    )

    private fun resolveTimedFrame(
        timed: TimedFrame,
        deadlineNanos: Long,
        firstFailure: Throwable?,
        interrupted: Boolean,
    ): FrameWaitOutcome {
        val failure =
            firstFailure
                ?: if (timed.completedNanos > deadlineNanos) {
                    TimeoutException("chart identity frame completed past ${FRAME_WAIT_SECONDS}s deadline")
                } else {
                    null
                }
        return FrameWaitOutcome(if (failure == null) timed.value else null, failure, interrupted)
    }

    private fun awaitFrame(
        future: Future<TimedFrame>,
        deadlineNanos: Long,
    ): FrameWaitOutcome {
        var interrupted = false
        var firstFailure: Throwable? = null
        while (true) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L && !future.isDone) {
                return FrameWaitOutcome(
                    null,
                    firstFailure ?: TimeoutException("chart identity frame render exceeded ${FRAME_WAIT_SECONDS}s deadline"),
                    interrupted,
                )
            }
            try {
                val timed = future.get(remainingNanos.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
                return resolveTimedFrame(timed, deadlineNanos, firstFailure, interrupted)
            } catch (e: InterruptedException) {
                interrupted = true
                if (firstFailure == null) firstFailure = e
            } catch (e: ExecutionException) {
                return FrameWaitOutcome(null, firstFailure ?: (e.cause ?: e), interrupted)
            } catch (e: TimeoutException) {
                return FrameWaitOutcome(null, firstFailure ?: e, interrupted)
            }
        }
    }

    private fun mergeFailures(candidates: List<Throwable?>): Throwable? {
        val nonNull = candidates.filterNotNull()
        val fatal = nonNull.firstOrNull(::isFatalFailure)
        var primary = fatal ?: nonNull.firstOrNull()
        for (extra in nonNull) {
            if (extra !== primary) {
                primary = attachFailure(primary, extra)
            }
        }
        return primary
    }

    private fun harvestDoneFutureFailures(futures: List<Future<TimedFrame>>): List<Throwable> =
        futures.mapNotNull { future ->
            if (!future.isDone || future.isCancelled) return@mapNotNull null
            val err = runCatching { future.get() }.exceptionOrNull() ?: return@mapNotNull null
            if (err is ExecutionException) err.cause ?: err else err
        }

    private fun renderFrames(inputs: List<String>): List<String> {
        requireQuiesced()
        val pool = frameExecutor
        // Start the batch deadline BEFORE submission and verify every worker's completion timestamp
        // against it so a frame completed after the deadline can never pass as on-time.
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(FRAME_WAIT_SECONDS)
        val futures =
            inputs.map { input ->
                pool.submit(
                    Callable {
                        try {
                            TimedFrame(chartEngine.renderText(input), System.nanoTime())
                        } finally {
                            // Clear any worker-thread interrupt bit set by ScriptEvaluationPool.awaitInterrupted
                            // so a reused pool worker never carries a stale interrupt into a later fixture.
                            Thread.interrupted()
                        }
                    },
                )
            }
        // Always drain every submitted frame without cancelling (and across interrupts) so
        // ScriptEvaluationPool workers finish and release their permits before the next fixture runs.
        val outcomes = futures.map { awaitFrame(it, deadlineNanos) }
        var interrupted = outcomes.any { it.interrupted }
        var firstFailure = mergeFailures(outcomes.map { it.failure })
        var replacePool = false
        if (futures.any { !it.isDone }) {
            pool.shutdown()
            val (terminated, drainInterrupted) = awaitTerminationUninterruptibly(pool, EXECUTOR_DRAIN_SECONDS)
            if (drainInterrupted) interrupted = true
            val drainError =
                IllegalStateException(
                    "chart identity frame render still in flight after ${FRAME_WAIT_SECONDS}s (quiesced=$terminated)",
                )
            if (terminated) replacePool = true else recordPoolUnquiesced(drainError)
            firstFailure = mergeFailures(listOf(firstFailure, drainError))
        }
        // Harvest completed futures unconditionally: a worker that threw an Error right after
        // awaitFrame timed out (and before futures.any { !it.isDone } ran) is already done here.
        firstFailure = mergeFailures(listOf(firstFailure) + harvestDoneFutureFailures(futures))
        // Whenever any failure occurred or an abandoned thread is present, verify every evaluation
        // pool permit has returned (covering both timeout abandonment and interrupted evaluators).
        if (firstFailure != null || evaluationPool.abandonedThreadsAlive() > 0) {
            val (poolError, poolInterrupted) = drainEvaluationPool()
            if (poolInterrupted) interrupted = true
            if (poolError != null) {
                recordPoolUnquiesced(poolError)
                firstFailure = attachFailure(firstFailure, poolError)
                replacePool = false
            }
        }
        if (replacePool) {
            // Quiescence was restored; replace the retired pool so subsequent fixtures still run.
            frameExecutor = newFrameExecutor()
        }
        if (interrupted) Thread.currentThread().interrupt()
        firstFailure?.let { throw it }
        return outcomes.map { checkNotNull(it.value) }
    }

    private fun evaluateFixtureBatch(
        batch: List<Map.Entry<String, List<String>>>,
    ): Map<String, Pair<List<String>, List<Map<String, Any?>>>> {
        val slices =
            batch.map { (fixture, frames) ->
                val base = "${ChartGuardFiles.EMITTED}/$fixture"
                fixture to frames.map { ChartGuardFiles.resource("$base/$it.input.json") }
            }
        val flatInputs = slices.flatMap { it.second }
        val flatAnswers = renderFrames(flatInputs)
        val flatChecked = checked(flatInputs, flatAnswers)
        var offset = 0
        return buildMap(slices.size) {
            for ((fixture, inputs) in slices) {
                val end = offset + inputs.size
                put(fixture, flatAnswers.subList(offset, end) to flatChecked.subList(offset, end))
                offset = end
            }
        }
    }

    private fun assertEvaluatedPicturesOf(
        fixture: String,
        frames: List<String>,
        answers: List<String>,
        results: List<Map<String, Any?>>,
    ) {
        val base = "${ChartGuardFiles.EMITTED}/$fixture"
        val different = frames.filterIndexed { i, frame -> answers[i] != ChartGuardFiles.resource("$base/$frame.output.json") }
        results.size shouldBe frames.size
        val violations = mutableListOf<String>()
        frames.forEachIndexed { i, frame ->
            @Suppress("UNCHECKED_CAST")
            (results[i]["violations"] as List<Map<String, Any?>>).forEach { v -> violations += "$frame ${v["inv"]}: ${v["what"]}" }
        }
        different shouldBe emptyList()
        violations shouldBe emptyList()
    }

    /** The checker over the entry's [answers], each at its input's frame. */
    @Suppress("UNCHECKED_CAST")
    private fun checked(
        inputs: List<String>,
        answers: List<String>,
    ): List<Map<String, Any?>> =
        sandbox.evaluate(CHECK, mapOf("inputs" to inputs, "answers" to answers), withInvariants = true) as List<Map<String, Any?>>

    @Test
    fun `the ink on a fill is chosen the same in the sandbox as in Node (LA11)`() {
        val node = ChartGuardFiles.resource("${ChartGuardFiles.EMITTED}/on-fill.json")
        val sandboxText = sandbox.evaluate(ON_FILL, null) as String
        sandboxText shouldBe node
        // 8 series + 7 ramp steps, two themes, and the grey: the comparison saw every choice.
        Regex("\"token\"").findAll(node).count() shouldBe ON_FILL_CHOICES
    }

    @Test
    fun `the checker the sandbox runs sees texts and marks (non-vacuity)`() {
        val fixture = pictures.keys.first { it.startsWith("bar/") }
        val frame = pictures.getValue(fixture).first()
        val input = ChartGuardFiles.resource("${ChartGuardFiles.EMITTED}/$fixture/$frame.input.json")
        val r = checked(listOf(input), renderFrames(listOf(input)))
        (r.single()["texts"] as Number).toInt() shouldBeGreaterThan 0
        (r.single()["marks"] as Number).toInt() shouldBeGreaterThan 0
    }

    @Test
    fun `tick text keeps each tick's value in the sandbox, read back by this test's own decimal reader (R2)`() {
        val direct =
            sandbox.evaluate(
                """
                var cases = [[[0, 0.0001, 0.0002], null], [[0, 0.00001, 0.00002, 0.00003], null],
                  [[0, 0.0000025, 0.000005, 0.0000075, 0.00001], null], [[0, 0.0001, 0.0002], "percent"],
                  [[0, 2.5e17, 5e17, 7.5e17, 1e18], null], [[1e-9], null],
                  [[-1.7976931348623157e308, 1.7976931348623157e308], null], [[0, 2.5e-9, 5e-9], "percent"], [[0.0000105], null],
                  [[0, 250000000, 500000000, 750000000, 1000000000, 1250000000], null], [[0, 1250, 2500], null],
                  [[-1250000000, -1000000000, 0], null], [[-2790.9621305348655, 2311.2831141308657], "decimal(2)"]];
                return cases.map(function (c) { return JsRendered.text.ticks(c[0], c[1]).join("|"); }).join("\n");
                """.trimIndent(),
                null,
            ) as String
        direct.lines() shouldBe
            listOf(
                "0|0.0001|0.0002",
                "0|0.00001|0.00002|0.00003",
                // From 10^15 up and below 10^-5 an axis writes the e form, the power's minus U+2212 (#1059, owner 2026-11-21).
                "0|2.5e\u22126|5e\u22126|7.5e\u22126|1e\u22125",
                "0%|0.01%|0.02%",
                "0|2.5e17|5e17|7.5e17|1e18",
                "1e\u22129",
                "\u22121.797693e308|1.797693e308",
                "0%|2.5e\u22127%|5e\u22127%",
                "0.0000105",
                // The short form carries up to two digits after the point (#1089, owner 2026-11-22); plain digits at two
                // digits are tried before any third digit, so the unrounded ends below keep two digits.
                "0|250M|500M|750M|1B|1.25B",
                "0|1.25K|2.5K",
                "\u22121.25B|\u22121B|0",
                "\u22122,790.96|2,311.28",
            )
        // This test's reader reads every one of those labels, the e form's exponent as written.
        direct.lines().flatMap { it.split("|") }.forEach { readLabel(it) }
        readLabel("1e\u22129") shouldBe BigDecimal("1E-9")
        readLabel("5e\u22127%") shouldBe BigDecimal("5E-9")
        readLabel("1.25B") shouldBe BigDecimal("1250000000")
        readLabel("\u22121.25K") shouldBe BigDecimal("-1250")
        for ((fixture, most) in SMALL_VALUE_FIXTURES) {
            for (frame in listOf("960x540", "300x180")) {
                val input = ChartGuardFiles.resource("${ChartGuardFiles.EMITTED}/$fixture/$frame.input.json")
                val texts = sandbox.evaluate(VALUE_TICKS, mapOf("inputs" to listOf(input))) as String
                val values = texts.split("|").map(::readLabel)
                val where = "$fixture $frame: $texts"
                check(values.size >= 2) { where }
                values.first().signum() shouldBe 0
                val step = values[1] - values[0]
                (step.signum() > 0) shouldBe true
                values.zipWithNext { a, b -> (b - a).compareTo(step) }.all { it == 0 }.let { check(it) { "unevenly spaced: $where" } }
                check(values.last() >= BigDecimal(most)) { "the axis does not cover $most: $where" }
            }
        }
    }

    /**
     * A tick label's exact value, by this test alone: grouping commas dropped, U+2212 read as minus, % moved two places,
     * a unit letter of the short form (K, M, B, T) moved three places each (#1089).
     */
    private fun readLabel(label: String): BigDecimal {
        val t = label.replace(",", "").replace('\u2212', '-')
        val unit = SHORT_UNITS.indexOf(t.last())
        return when {
            t.endsWith("%") -> BigDecimal(t.dropLast(1)).movePointLeft(2)
            unit >= 0 -> BigDecimal(t.dropLast(1)).movePointRight(UNIT_PLACES * (unit + 1))
            else -> BigDecimal(t)
        }
    }

    private companion object {
        const val POOL_SIZE = 4
        const val POOL_QUEUE = 64
        const val GRACE_SECONDS = 30L
        const val DEFAULT_WORKERS = 4
        const val MAX_WORKERS = 4
        const val CHECK_BATCH_FIXTURES = 8
        const val FRAME_WAIT_SECONDS = 60L
        const val EXECUTOR_DRAIN_SECONDS = 60L
        const val ABANDONED_POLL_MILLIS = 50L
        const val PERMIT_PROBE_MILLIS = 500L
        const val CLOSE_DRAIN_SECONDS = 2L
        const val CLOSE_TIMEOUT_MILLIS = 2_000L

        /** The short form's unit letters, each a thousand times the one before it, and the places one letter moves. */
        const val SHORT_UNITS = "KMBT"
        const val UNIT_PLACES = 3

        /** #985 R2's rendered fixtures and the largest value each delivers (read from the fixture files). */
        val SMALL_VALUE_FIXTURES = listOf("bar/ticks-small-decimal" to "0.0002", "bar/ticks-small-percent" to "0.00003")

        /** The value axis's tick texts of a vertical bar, bottom to top, joined by "|". */
        val VALUE_TICKS =
            """
            var given = JSON.parse(input.inputs[0]), r = JsRendered.render(given), plot = r.index.plot;
            return r.primitives.filter(function (p) {
              return p.k === "text" && p.role === "tick" && p.anchor === "end" && !p.rotate && p.x < plot.x;
            }).sort(function (a, b) { return b.y - a.y; }).map(function (p) { return p.shown === null || p.shown === undefined ? p.text : p.shown; }).join("|");
            """.trimIndent()

        /**
         * The chart fixtures the emitter must have drawn, at least: the bar count (lane 985's 43, brief 1050's twelve shaded
         * bars, brief 1053's fifteen two-sided bars and one sequential bar of seven steps).
         */
        const val FIXTURE_FLOOR = 71

        /** emit.mjs's frames: one per level, one below the smallest, and the full and compact boundaries (#985 R1). */
        const val FRAME_FLOOR = 7

        const val ON_FILL_CHOICES = 31

        /** Per entry answer: I1 I2 I4 I5 over its primitives at its input's frame, and what the checker saw. */
        val CHECK =
            """
            var out = [];
            for (var i = 0; i < input.inputs.length; i++) {
              var given = JSON.parse(input.inputs[i]);
              var r = JSON.parse(input.answers[i]);
              var v = G.violations(r.primitives, given.frame.w, given.frame.h);
              out.push({ violations: v.violations, texts: v.texts, marks: v.marks });
            }
            return out;
            """.trimIndent()

        /** emit.mjs's on-fill loop, verbatim in meaning: the same choices in the same order, as JSON text. */
        val ON_FILL =
            """
            var T = JsRendered.theme, choices = [];
            ["light", "dark"].forEach(function (theme) {
              var d = T.defaults(theme), light = d["--chart-on-fill-light"].slice(), dark = d["--chart-on-fill-dark"].slice();
              [["--chart-series-", 8], ["--chart-seq-", 7]].forEach(function (p) {
                for (var i = 1; i <= p[1]; i++) {
                  var fill = d[p[0] + i].slice();
                  choices.push({ theme: theme, token: p[0] + i, fill: fill, light: light, dark: dark, ink: T.onFill(fill, light, dark), swapped: T.onFill(fill, dark, light) });
                }
              });
            });
            var d = T.defaults("light"), light = d["--chart-on-fill-light"].slice(), dark = d["--chart-on-fill-dark"].slice(), grey = [128, 128, 128];
            choices.push({ theme: "light", token: "grey-128", fill: grey, light: light, dark: dark, ink: T.onFill(grey, light, dark), swapped: T.onFill(grey, dark, light) });
            return JSON.stringify(choices);
            """.trimIndent()
    }
}
