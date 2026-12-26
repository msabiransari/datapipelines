package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationHead
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.data.redis.connection.DefaultMessage
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Every trigger ends in one read of the primary that began after it, on a thread of its own. */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class ConfigurationWakeTest {
    private val wake = ConfigurationWake()

    /** One permit for each read that has begun, and one for each that may end. */
    private val begun = Semaphore(0)
    private val mayEnd = Semaphore(0)
    private val ended = Semaphore(0)
    private val reads = AtomicInteger()

    @AfterEach
    fun stop() {
        mayEnd.release(MANY)
        wake.stop(WAIT_MILLIS)
    }

    @Test
    fun `wake-ups during a read are answered by exactly one more read`() {
        wake.start(::heldRead)
        wake.wake(ConfigurationWakeCause.HINT)
        begun.acquire()
        repeat(MANY) { wake.wake(ConfigurationWakeCause.HINT) }
        reads.get() shouldBe 1

        mayEnd.release()
        begun.acquire()
        mayEnd.release()
        ended.acquire(2)
        settled()

        reads.get() shouldBe 2
    }

    @Test
    fun `the caller does not wait for the read, and the read has its own thread`() {
        val threads = CopyOnWriteArrayList<String>()
        wake.start {
            threads += Thread.currentThread().name
            heldRead()
        }

        wake.wake(ConfigurationWakeCause.COMMIT)
        begun.acquire()

        threads.single() shouldBe "dp-configuration"
        ended.availablePermits() shouldBe 0
    }

    @Test
    fun `a read that throws does not stop the next one`() {
        wake.start {
            begun.release()
            check(reads.incrementAndGet() > 1) { "the first read fails" }
            ended.release()
        }

        wake.wake(ConfigurationWakeCause.TICK)
        begun.acquire()
        settled()
        wake.wake(ConfigurationWakeCause.TICK)
        ended.acquire()

        reads.get() shouldBe 2
    }

    @Test
    fun `a wake-up before the start and one after the stop are dropped`() {
        wake.wake(ConfigurationWakeCause.HINT)
        wake.start(::heldRead)
        mayEnd.release(MANY)
        settled()
        reads.get() shouldBe 0

        wake.stop(WAIT_MILLIS)
        wake.wake(ConfigurationWakeCause.HINT)

        reads.get() shouldBe 0
    }

    @Test
    fun `a commit wakes this server and tells the others, and a transport that fails or is absent changes nothing here`() {
        val told = CopyOnWriteArrayList<ConfigurationHead>()
        val transports =
            listOf<ConfigurationHintPublisher?>(
                ConfigurationHintPublisher { told += it },
                ConfigurationHintPublisher { error("the broker is away") },
                null,
            )
        wake.start(::heldRead)
        mayEnd.release(MANY)

        for (transport in transports) {
            ServerConfigurationNotifier(wake) { transport }.committed(HEAD.generation, HEAD.revision)
            ended.acquire()
            settled()
        }

        reads.get() shouldBe transports.size
        told.toList() shouldBe listOf(HEAD)
    }

    @Test
    fun `a valid hint of any generation and every subscription ask for a read, and a refused message does not`() {
        val listener = ConfigurationHintListener(wake)
        wake.start(::heldRead)
        mayEnd.release(MANY)

        listener.onMessage(DefaultMessage(CHANNEL, ConfigurationHint.encode(HEAD).toByteArray()), null)
        ended.acquire()
        settled()
        listener.onChannelSubscribed(CHANNEL, 1)
        ended.acquire()
        settled()
        listener.onMessage(DefaultMessage(CHANNEL, "{}".toByteArray()), null)
        settled()

        reads.get() shouldBe 2
    }

    private fun heldRead() {
        reads.incrementAndGet()
        begun.release()
        mayEnd.acquire()
        ended.release()
    }

    /** Returns once the thread of the wake has nothing left to do, so a count can be judged. */
    private fun settled() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
        while (wake.busy) {
            check(System.nanoTime() < deadline) { "the wake-up thread did not come to rest" }
            Thread.sleep(1)
        }
    }

    private companion object {
        const val MANY = 100
        const val WAIT_MILLIS = 10_000L
        val CHANNEL = ConfigurationHint.CHANNEL.toByteArray()
        val HEAD = ConfigurationHead(UUID.fromString("00000000-0000-4000-8000-000000001363"), 7)
    }
}
