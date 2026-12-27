package co.datapipelines.integration

import io.kotest.matchers.shouldNotBe
import io.restassured.response.Response
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.util.concurrent.TimeUnit

/** The limiter store of one suite alone (#1239), so that it can be emptied and cut off without touching any other suite. */
internal class LiveLimiter : AutoCloseable {
    private val redis =
        GenericContainer(DockerImageName.parse("redis:7-alpine"))
            .withCommand("redis-server", "--maxmemory-policy", "noeviction")
            .withExposedPorts(PORT)
            .apply { start() }

    val settings =
        mapOf(
            "datapipelines.redis.host" to redis.host,
            "datapipelines.redis.port" to redis.getMappedPort(PORT).toString(),
            "datapipelines.redis.command-timeout-seconds" to "1",
        )

    /** Every allowance is whole again, with enough of the current minute left to measure one. */
    fun empty() {
        OauthAnswers.withinOneWindow()
        val answer = redis.execInContainer("redis-cli", "FLUSHALL")
        check(answer.exitCode == 0) { "the limiter store was not emptied: ${answer.stderr}" }
    }

    /** Runs [block] while the store answers nobody. The primary stays as it is. */
    fun <T> cut(block: () -> T): T {
        redis.dockerClient.pauseContainerCmd(redis.containerId).exec()
        try {
            return block()
        } finally {
            redis.dockerClient.unpauseContainerCmd(redis.containerId).exec()
        }
    }

    /** Waits until [charged], a request that pays and does nothing else, is no longer refused for want of the store. */
    fun awaitBack(charged: () -> Response) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(BACK_SECONDS)
        var status = charged().statusCode
        while (status == OauthAnswers.UNAVAILABLE && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            status = charged().statusCode
        }
        status shouldNotBe OauthAnswers.UNAVAILABLE
        empty()
    }

    override fun close() = redis.stop()

    private companion object {
        const val PORT = 6379
        const val BACK_SECONDS = 30L
        const val POLL_MILLIS = 200L
    }
}
