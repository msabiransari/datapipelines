package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStatus
import co.datapipelines.web.configuration.ConfigurationReadiness
import co.datapipelines.web.configuration.ConfigurationReconciliationJob
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.context.ApplicationContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicInteger

/** Proves that a shared-suite reset leaves the live [context] with the configuration it serves, and still admitted. */
internal class LiveAdmission(
    private val context: ApplicationContext,
    private val port: Int,
) {
    private data class Served(
        val head: ConfigurationHead?,
        val boot: String?,
    )

    fun shouldSurvive(reset: () -> Unit) {
        tick()
        val before = served()
        reset()
        tick()
        withClue("a real read of the primary after the reset finds the same installation and the same registration") {
            served() shouldBe before
            context.getBean(ConfigurationReadiness::class.java).admitted shouldBe true
            ready() shouldBe 200
        }
        withClue("the scheduler's gate lets one launch in, and nothing polls in API mode") { admittedLaunches() shouldBe 1 }
    }

    private fun tick() = context.getBean(ConfigurationReconciliationJob::class.java).reconcile()

    private fun served(): Served {
        val status = context.getBean(ConfigurationStatus::class.java).read()
        val boot = status["serving_boot_id"].textValue()
        check(status["instances"].any { it["boot_id"].textValue() == boot }) { "the live context does not report" }
        return Served(
            context
                .getBean(ConfigurationSnapshotProvider::class.java)
                .capture()
                ?.target
                ?.id,
            boot,
        )
    }

    private fun ready(): Int {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/ready")).build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }

    private fun admittedLaunches(): Int {
        val type = Class.forName("co.datapipelines.scheduler.SchedulerAdmission")
        val launches = AtomicInteger()
        type.getMethod("admit", Function0::class.java).invoke(context.getBean(type), { launches.incrementAndGet() })
        return launches.get()
    }
}
