package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationAdmission
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.scheduler.Admission
import co.datapipelines.scheduler.RunOrigin
import co.datapipelines.scheduler.SchedulerAdmission
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ConfigurationPermitsTest {
    private val configuration = SetAdmission(ConfigurationAdmission.Normal)
    private val unconfirmed = listOf(ConfigurationAdmission.Starting, ConfigurationAdmission.Degraded(ConfigurationReason.BIND_FAILED))
    private val latched = ConfigurationAdmission.Latched(ConfigurationReason.GENERATION_CHANGED)

    @Test
    fun `only the normal admission makes the server ready`() {
        val readiness = ConfigurationReadiness(configuration)
        readiness.admitted shouldBe true

        for (admission in unconfirmed + latched) {
            configuration.admission = admission
            withClue(admission) { readiness.admitted shouldBe false }
        }
    }

    @Test
    fun `only a launch that needs a managed setting is held back while the settings are not confirmed`() {
        val permission = ManagedLaunches(configuration, listOf(ManagedLaunch { it.runId == MANAGED }))
        permission.permits(run(MANAGED)) shouldBe true

        permission.closed shouldBe false

        for (admission in unconfirmed) {
            configuration.admission = admission
            withClue(admission) {
                permission.closed shouldBe false
                permission.permits(run(MANAGED)) shouldBe false
                permission.permits(run(ORDINARY)) shouldBe true
            }
        }
    }

    @Test
    fun `without a launch that needs one every run goes on`() {
        for (admission in unconfirmed) {
            configuration.admission = admission
            withClue(admission) { ManagedLaunches(configuration, emptyList()).permits(run(MANAGED)) shouldBe true }
        }
    }

    @Test
    fun `a latched process starts no run at all, and its gate is closed before any quiescing has begun`() {
        val permission = ManagedLaunches(configuration, emptyList())
        var pauses = 0
        val gate = SchedulerAdmission(Duration.ZERO, { permission.closed }) { pauses++ }.apply { start() }
        gate.admit { "launched" } shouldBe "launched"

        configuration.admission = latched

        permission.permits(run(ORDINARY)) shouldBe false
        permission.permits(run(MANAGED)) shouldBe false
        gate.admit { "launched" } shouldBe null
        gate.start()
        gate.admit { "launched" } shouldBe null
        listOf(gate.isOpen, gate.isFenced, pauses) shouldBe listOf(false, true, 0)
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
