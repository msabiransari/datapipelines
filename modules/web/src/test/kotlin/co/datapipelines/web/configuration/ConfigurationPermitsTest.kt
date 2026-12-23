package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.scheduler.Admission
import co.datapipelines.scheduler.RunOrigin
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ConfigurationPermitsTest {
    private val configuration = SetAdmission(ConfigurationAdmission.Normal)
    private val everyOther =
        listOf(
            ConfigurationAdmission.Starting,
            ConfigurationAdmission.Degraded(ConfigurationReason.BIND_FAILED),
            ConfigurationAdmission.Latched(ConfigurationReason.GENERATION_CHANGED),
        )

    @Test
    fun `only the normal admission makes the server ready`() {
        val readiness = ConfigurationReadiness(configuration)
        readiness.admitted shouldBe true

        for (admission in everyOther) {
            configuration.admission = admission
            withClue(admission) { readiness.admitted shouldBe false }
        }
    }

    @Test
    fun `only a launch that needs a managed setting is held back`() {
        val permission = ManagedLaunches(configuration, listOf(ManagedLaunch { it.runId == MANAGED }))
        permission.permits(run(MANAGED)) shouldBe true

        for (admission in everyOther) {
            configuration.admission = admission
            withClue(admission) {
                permission.permits(run(MANAGED)) shouldBe false
                permission.permits(run(ORDINARY)) shouldBe true
            }
        }
    }

    @Test
    fun `without a launch that needs one every run goes on`() {
        configuration.admission = everyOther.last()

        ManagedLaunches(configuration, emptyList()).permits(run(MANAGED)) shouldBe true
    }

    private fun run(id: UUID): Admission {
        val empty = JsonNodeFactory.instance.objectNode()
        return Admission(id, id, null, RunOrigin.MANUAL, null, Instant.EPOCH, "UTC", empty, empty, 1)
    }

    private companion object {
        val MANAGED: UUID = UUID(0, 1)
        val ORDINARY: UUID = UUID(0, 2)
    }
}
