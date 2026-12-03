package com.example.dashboardrelay

import com.example.dashboardrelay.RelayRequest.Ending
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.reactivestreams.Publisher
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.http.server.reactive.ServerHttpResponseDecorator
import org.springframework.mock.http.server.reactive.MockServerHttpResponse
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * R16, R19, R24 (docs/dashboard-relay.md "One ending"): in the same step as the mark, without waiting for the
 * request's children, the winning claim stops the work and the upstream call and starts its answer, the cut, the
 * envelope or the preflight's 204. The settlement gives the place back and writes the one line whatever
 * fails. Each case holds a child of the request in its cleanup (a child in `NonCancellable` waiting on the test), so
 * anything the claim waits for shows as missing when the claim returns.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalClaimTest {
    private val log = LogRecorder()
    private val fixtures = mutableListOf<Fixture>()

    @AfterEach
    fun detach() = log.close()

    /** A case in virtual time that lets every held cleanup go on every exit, so a failed assertion fails at once. */
    private fun claimTest(body: TestScope.() -> Unit) =
        runTest {
            try {
                body()
            } finally {
                fixtures.forEach { it.allowCleanup.complete(Unit) }
                runCurrent()
            }
        }

    /** One request whose answering, tap and response the test watches; [failing] names the one step that throws. */
    private inner class Fixture(
        val response: ServerHttpResponse = MockServerHttpResponse(),
        private val failing: String? = null,
    ) {
        val effects = mutableListOf<String>()
        val places = StreamPlaces(1).also { check(it.take()) }
        val request = RelayRequest(response, LogEntry(CORRELATION), RequestLog())
        val allowCleanup = CompletableDeferred<Unit>()
        var cleanupEntered = false
        var escaped: Throwable? = null
        lateinit var job: Job

        init {
            fixtures += this
            request.hold(places)
            request.answering =
                object : RelayRequest.Answering {
                    override fun closeUpstream() {
                        effects += "close upstream"
                        if (failing == "closeUpstream") throw IllegalStateException(SECRET)
                    }

                    override fun cut() {
                        effects += "cut"
                        if (failing == "cut") throw IllegalStateException(SECRET)
                    }

                    override suspend fun settleWrites(): Long {
                        if (failing == "settleWrites") throw IllegalStateException(SECRET)
                        return 0
                    }
                }
            request.tap =
                object : RelayTap {
                    override fun released(retained: Long) {
                        effects += "released $retained"
                        if (failing == "released") throw IllegalStateException(SECRET)
                    }
                }
        }

        /** Runs the request: one child held in its cleanup, then [steps]; up to the point where only the child is left. */
        fun TestScope.start(steps: suspend CoroutineScope.() -> Unit) {
            job =
                launch {
                    try {
                        request.run {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    awaitCancellation()
                                } finally {
                                    withContext(NonCancellable) {
                                        cleanupEntered = true
                                        allowCleanup.await()
                                    }
                                }
                            }
                            steps()
                        }
                    } catch (thrown: Throwable) {
                        escaped = thrown
                    }
                }
            runCurrent()
        }

        fun TestScope.letGo() {
            allowCleanup.complete(Unit)
            runCurrent()
        }

        /** The answer's body, if one was written; never waits for one that was not. */
        fun body(): String? = runCatching { (response as MockServerHttpResponse).bodyAsString.block(Duration.ofSeconds(1)) }.getOrNull()

        /** After the request has ended: exactly one line, the place back, nothing thrown out of the request. */
        fun assertEndedOnce(vararg line: String) {
            assertThat(job.isCompleted).describedAs("the request has ended").isTrue()
            assertThat(escaped).describedAs("what left the request's run").isNull()
            assertThat(places.inUse()).describedAs("the stream place").isZero()
            assertThat(log.lines()).hasSize(1)
            assertThat(log.lines().single()).contains(*line)
        }
    }

    @Test
    fun `C1 row 1, a refusal after the headers wins, the upstream's close and the cut have started when the claim returns`() =
        claimTest {
            val f = Fixture()
            var won = false
            var atClaim: List<String> = emptyList()
            with(f) {
                start {
                    request.commit { request.entry.status = OK }
                    won = request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT))
                    atClaim = effects.toList()
                    effects += "claim returned"
                }
                assertThat(cleanupEntered).isTrue()
                assertThat(won).isTrue()
                assertThat(atClaim).describedAs("started by the claim, before it returned").containsExactly("close upstream", "cut")
                assertThat(request.end(Ending.Left)).describedAs("a later departure").isFalse()
                assertThat(effects).containsExactly("close upstream", "cut", "claim returned")
                letGo()
                assertThat(effects.count { it == "cut" }).describedAs("cuts").isEqualTo(1)
                assertEndedOnce("\"status\":200", "\"left\":false")
            }
        }

    @Test
    fun `C1 row 2, a refusal before the headers wins, the envelope is sent and the upstream closed when the claim returns`() =
        claimTest {
            val f = Fixture()
            var won = false
            var committedAtClaim = false
            var bodyAtClaim: String? = null
            var atClaim: List<String> = emptyList()
            with(f) {
                start {
                    won = request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT))
                    committedAtClaim = response.isCommitted
                    bodyAtClaim = body()
                    atClaim = effects.toList()
                }
                assertThat(cleanupEntered).isTrue()
                assertThat(won).isTrue()
                assertThat(committedAtClaim).describedAs("the envelope committed the response before the claim returned").isTrue()
                assertThat(bodyAtClaim).describedAs("the envelope's body when the claim returned").contains("\"code\":\"proxy.upstream_timeout\"")
                assertThat(atClaim).containsExactly("close upstream")
                assertThat(request.end(Ending.Left)).describedAs("a later departure").isFalse()
                letGo()
                var applied = false
                assertThat(request.commit { applied = true }).describedAs("a commit after the claim").isFalse()
                assertThat(applied).isFalse()
                assertThat(response.statusCode?.value()).isEqualTo(GATEWAY_TIMEOUT)
                assertThat(body()).describedAs("one envelope").containsOnlyOnce("\"error\"")
                assertThat(effects).doesNotContain("cut")
                assertEndedOnce("\"status\":504", "\"left\":false")
            }
        }

    @Test
    fun `C1 row 3, the preflight's 204 is sent when the claim returns`() =
        claimTest {
            val f = Fixture()
            var won = false
            var committedAtClaim = false
            with(f) {
                start {
                    won = request.end(Ending.Preflight("https://host.example"))
                    committedAtClaim = response.isCommitted
                }
                assertThat(won).isTrue()
                assertThat(committedAtClaim).describedAs("the 204 committed the response before the claim returned").isTrue()
                assertThat(response.statusCode?.value()).isEqualTo(NO_CONTENT)
                letGo()
                assertEndedOnce("\"status\":204")
            }
        }

    @Test
    fun `C1 row 4a, a departure wins before the headers, no answer, the upstream closed at once, a later refusal does nothing`() =
        claimTest {
            val f = Fixture()
            var won = false
            var atClaim: List<String> = emptyList()
            with(f) {
                start {
                    won = request.end(Ending.Left)
                    atClaim = effects.toList()
                }
                assertThat(won).isTrue()
                assertThat(atClaim).describedAs("the departure's claim").containsExactly("close upstream")
                assertThat(request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT))).describedAs("a later refusal").isFalse()
                letGo()
                assertThat(response.isCommitted).describedAs("no envelope").isFalse()
                assertThat(response.statusCode).isNull()
                assertThat(effects).doesNotContain("cut")
                assertEndedOnce("\"left\":true")
            }
        }

    @Test
    fun `C1 row 4b, a departure wins after the headers, no cut, the upstream closed at once, a later refusal does nothing`() =
        claimTest {
            val f = Fixture()
            var won = false
            var atClaim: List<String> = emptyList()
            with(f) {
                start {
                    request.commit { request.entry.status = OK }
                    won = request.end(Ending.Left)
                    atClaim = effects.toList()
                }
                assertThat(won).isTrue()
                assertThat(atClaim).describedAs("the departure's claim").containsExactly("close upstream")
                assertThat(request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT))).describedAs("a later refusal").isFalse()
                letGo()
                assertThat(effects).doesNotContain("cut")
                assertEndedOnce("\"left\":true")
            }
        }

    @Test
    fun `C1 row 5a, a cut that throws still ends the request once`() =
        claimTest {
            val f = Fixture(failing = "cut")
            var claim: Result<Boolean>? = null
            with(f) {
                start {
                    request.commit { request.entry.status = OK }
                    claim = runCatching { request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT)) }
                }
                assertThat(claim?.getOrNull()).describedAs("the claim: true, nothing thrown (%s)", claim).isTrue()
                letGo()
                assertEndedOnce("\"status\":200")
            }
        }

    @Test
    fun `C1 row 5b, an envelope whose start throws still ends the request once`() =
        claimTest {
            envelopeThatFails { throw IllegalStateException(SECRET) }
        }

    @Test
    fun `C1 row 5c, an envelope whose publisher fails still ends the request once`() =
        claimTest {
            envelopeThatFails { Mono.error(IllegalStateException(SECRET)) }
        }

    private fun TestScope.envelopeThatFails(write: () -> Mono<Void>) {
        val failing =
            object : ServerHttpResponseDecorator(MockServerHttpResponse()) {
                override fun writeWith(body: Publisher<out DataBuffer>): Mono<Void> = write()
            }
        val f = Fixture(response = failing)
        var claim: Result<Boolean>? = null
        with(f) {
            start { claim = runCatching { request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT)) } }
            assertThat(claim?.getOrNull()).describedAs("the claim: true, nothing thrown (%s)", claim).isTrue()
            letGo()
            assertEndedOnce("\"status\":504")
            assertThat(log.warnings()).describedAs("a failed answer is an ordinary ending").isEmpty()
        }
    }

    @Test
    fun `C1 row 6a, the upstream's close throws in the settlement, the place, the line and one warning`() =
        claimTest {
            settlementStepFails("closeUpstream", "upstream-close")
        }

    @Test
    fun `C1 row 6b, the writes' settlement throws, the place, the line and one warning`() =
        claimTest {
            settlementStepFails("settleWrites", "writes-settlement")
        }

    @Test
    fun `C1 row 6c, the tap's release throws, the place, the line and one warning`() =
        claimTest {
            settlementStepFails("released", "tap")
        }

    private fun TestScope.settlementStepFails(
        failing: String,
        step: String,
    ) {
        val f = Fixture(failing = failing)
        with(f) {
            start { request.end(Ending.Finish) }
            letGo()
            assertEndedOnce("\"correlation\":\"$CORRELATION\"")
            val warning = log.warnings().single()
            assertThat(warning).contains(CORRELATION, step, IllegalStateException::class.java.name).doesNotContain(SECRET)
        }
    }

    @Test
    fun `C1 row 7, a commit after a claim applies nothing`() =
        claimTest {
            val f = Fixture()
            var committed: Boolean? = null
            var applied = false
            with(f) {
                start {
                    request.end(Ending.Refuse(RelayContract.Code.UPSTREAM_TIMEOUT))
                    committed = request.commit { applied = true }
                }
                assertThat(committed).isFalse()
                assertThat(applied).isFalse()
                letGo()
                assertEndedOnce("\"status\":504")
            }
        }

    private companion object {
        const val CORRELATION = "c1-fixture-correlation"
        const val SECRET = "upstream words that must not be logged"
        const val OK = 200
        const val NO_CONTENT = 204
        const val GATEWAY_TIMEOUT = 504
    }
}
