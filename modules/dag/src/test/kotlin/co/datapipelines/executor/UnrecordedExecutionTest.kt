package co.datapipelines.executor

import co.datapipelines.scripting.CompiledScript
import co.datapipelines.scripting.EngineCapabilities
import co.datapipelines.scripting.EvaluationLimits
import co.datapipelines.scripting.JsonataEngine
import co.datapipelines.scripting.ScriptClock
import co.datapipelines.scripting.ScriptEngine
import co.datapipelines.scripting.ScriptEvaluationPool
import co.datapipelines.scripting.ScriptLanguage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class UnrecordedExecutionTest {
    private fun fakeEngine(
        language: ScriptLanguage,
        engineStarts: AtomicInteger,
    ): ScriptEngine =
        object : ScriptEngine {
            override val type: ScriptLanguage = language
            override val capabilities: EngineCapabilities =
                EngineCapabilities(
                    boundsWallClockBetweenSteps = true,
                    boundsDepth = true,
                    boundsHeap = false,
                    boundsStatements = false,
                    interruptible = false,
                )

            override fun compile(body: String): CompiledScript = object : CompiledScript {}

            override fun evaluate(
                script: CompiledScript,
                input: Any?,
                limits: EvaluationLimits,
            ): Any {
                engineStarts.incrementAndGet()
                return emptyList<Any>()
            }
        }

    @Test
    fun `request-bounded script slot wait with sub-millisecond rounding remainder yields DeadlineExpired with zero engine starts`() {
        val pool = ScriptEvaluationPool(size = 1, queue = 2, abandonGrace = Duration.ofSeconds(2), clock = ScriptClock.SYSTEM)
        val holderStarted = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val holder =
            Thread {
                pool.run(EvaluationLimits(wallClock = Duration.ofSeconds(5), maxDepth = 32), "holder") {
                    holderStarted.countDown()
                    releaseHolder.await(5, TimeUnit.SECONDS)
                }
            }.apply { start() }
        holderStarted.await(5, TimeUnit.SECONDS)

        val engineStarts = AtomicInteger(0)
        val capacityFlag = AtomicBoolean(false)
        val engine = fakeEngine(ScriptLanguage.JAVASCRIPT, engineStarts)
        val clockCalls = AtomicInteger(0)
        val base = 1_000_000_000L
        val deadline = base + 40_500_000L
        val controlledClock = {
            when (clockCalls.getAndIncrement()) {
                0, 1 -> base
                else -> base + 40_000_000L
            }
        }
        val unrecorded =
            UnrecordedNodeContext(
                site = "demo",
                purpose = "SITE_READ",
                approvedSources = emptyMap(),
                deadlineNanos = deadline,
                admitted = { true },
                cancelled = { false },
                onCapacityExhausted = { capacityFlag.set(true) },
                nanoClock = controlledClock,
            )
        try {
            shouldThrow<UnrecordedExecutionException.DeadlineExpired> {
                UnrecordedScriptRunner.evaluate(
                    unrecorded = unrecorded,
                    pool = pool,
                    baseLimits = EvaluationLimits(wallClock = Duration.ofSeconds(10), maxDepth = 32),
                    label = "test-script",
                    physicalWorker = null,
                    engine = engine,
                    script = engine.compile(""),
                    inputObject = emptyMap(),
                )
            }
            engineStarts.get() shouldBe 0
            capacityFlag.get() shouldBe false
        } finally {
            releaseHolder.countDown()
            holder.join(2000)
        }
    }

    @Test
    fun `shorter node limit with request time left yields CapacityExhausted and invokes callback with zero engine starts`() {
        val pool = ScriptEvaluationPool(size = 1, queue = 2, abandonGrace = Duration.ofSeconds(2), clock = ScriptClock.SYSTEM)
        val holderStarted = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val holder =
            Thread {
                pool.run(EvaluationLimits(wallClock = Duration.ofSeconds(5), maxDepth = 32), "holder") {
                    holderStarted.countDown()
                    releaseHolder.await(5, TimeUnit.SECONDS)
                }
            }.apply { start() }
        holderStarted.await(5, TimeUnit.SECONDS)

        val engineStarts = AtomicInteger(0)
        val capacityFlag = AtomicBoolean(false)
        val engine = fakeEngine(ScriptLanguage.JSONATA, engineStarts)
        val unrecorded =
            UnrecordedNodeContext(
                site = "demo",
                purpose = "SITE_READ",
                approvedSources = emptyMap(),
                deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                admitted = { true },
                cancelled = { false },
                onCapacityExhausted = { capacityFlag.set(true) },
            )
        try {
            shouldThrow<UnrecordedExecutionException.CapacityExhausted> {
                UnrecordedScriptRunner.evaluate(
                    unrecorded = unrecorded,
                    pool = pool,
                    baseLimits = EvaluationLimits(wallClock = Duration.ofMillis(60), maxDepth = 32),
                    label = "short-node-script",
                    physicalWorker = null,
                    engine = engine,
                    script = engine.compile(""),
                    inputObject = emptyMap(),
                )
            }
            engineStarts.get() shouldBe 0
            capacityFlag.get() shouldBe true
        } finally {
            releaseHolder.countDown()
            holder.join(2000)
        }
    }

    @Test
    fun `sub-second budget stops slow real JSONata evaluation and frees sole slot promptly`() {
        val jsonataEngine = JsonataEngine(ScriptClock.SYSTEM)
        val slowScript = jsonataEngine.compile("[1..5000].([1..5000].(\$ & ''))")
        val fastScript = jsonataEngine.compile("[{'marker': 'jsonata-ok'}]")
        val pool = ScriptEvaluationPool(size = 1, queue = 1, abandonGrace = Duration.ofSeconds(2), clock = ScriptClock.SYSTEM)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250)
        val unrecorded =
            UnrecordedNodeContext(
                site = "demo",
                purpose = "SITE_READ",
                approvedSources = emptyMap(),
                deadlineNanos = deadline,
                admitted = { true },
                cancelled = { false },
            )
        shouldThrow<UnrecordedExecutionException.DeadlineExpired> {
            UnrecordedScriptRunner.evaluate(
                unrecorded = unrecorded,
                pool = pool,
                baseLimits = EvaluationLimits(wallClock = Duration.ofSeconds(10), maxDepth = 64),
                label = "jsonata-slow",
                physicalWorker = null,
                engine = jsonataEngine,
                script = slowScript,
                inputObject = emptyMap(),
            )
        }
        val followupStart = System.nanoTime()
        val freshUnrecorded =
            UnrecordedNodeContext(
                site = "demo",
                purpose = "SITE_READ",
                approvedSources = emptyMap(),
                deadlineNanos = followupStart + TimeUnit.SECONDS.toNanos(2),
                admitted = { true },
                cancelled = { false },
            )
        val followupResult =
            UnrecordedScriptRunner.evaluate(
                unrecorded = freshUnrecorded,
                pool = pool,
                baseLimits = EvaluationLimits(wallClock = Duration.ofSeconds(2), maxDepth = 64),
                label = "jsonata-fast",
                physicalWorker = null,
                engine = jsonataEngine,
                script = fastScript,
                inputObject = emptyMap(),
            )
        val followupElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - followupStart)
        (followupResult as List<*>).size shouldBe 1
        followupElapsedMs shouldBeLessThan 1500L
    }
}
