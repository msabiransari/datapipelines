package co.datapipelines.web.config

import co.datapipelines.pipeline.release.ReleaseBounds
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.scheduling.annotation.Scheduled
import java.time.Duration

class PagesRecoverySchedulingConfigurationTest {
    @Test
    fun `the sweep is the one fixed-delay job at PT30S`() {
        val method = PagesRecoveryScheduler::class.java.getMethod("sweep")
        method.getAnnotation(Scheduled::class.java).fixedDelay shouldBe 30_000L
        PagesRecoveryScheduler::class.java.methods.count { it.isAnnotationPresent(Scheduled::class.java) } shouldBe 1
    }

    @Test
    fun `a reservation is old enough only after twice the lock budget and at least one tick`() {
        PagesRecoverySchedulingConfiguration.minimumAge(ReleaseBounds()) shouldBe Duration.ofSeconds(30)
        PagesRecoverySchedulingConfiguration.minimumAge(ReleaseBounds(lockWaitSeconds = 40)) shouldBe Duration.ofSeconds(80)
    }
}
