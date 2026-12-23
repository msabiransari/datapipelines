package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.GENERATION_CHANGED
import co.datapipelines.application.configuration.ConfigurationReason.NOT_INITIALIZED
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

/** A server that may not serve its settings neither prepares nor writes one, and still shows what is stored. */
class ConfigurationCommandAdmissionTest {
    private val fixture = CommandFixture(CommandMemory())
    private val build = fixture.build().start()
    private var now: ConfigurationAdmission = ConfigurationAdmission.Normal
    private val serving =
        object : ConfigurationAdmissionDecision {
            override val admission get() = now

            override fun capture() = error("a command captures nothing")

            override fun reference() = error("a command shows nothing")
        }
    private val server = build.service(InteractiveConfigurationAccess { true }, serving)

    @Test
    fun `no preview, save or replay is answered until the target is served again`() {
        val base = fixture.head()
        val operation = UUID.randomUUID().toString()
        server.save(fixture.request(), base.tag(), operation, edit(7)).payload()
        val head = fixture.head()
        val refused =
            mapOf(
                ConfigurationAdmission.Starting to NOT_INITIALIZED,
                ConfigurationAdmission.Degraded(STORE_UNAVAILABLE) to STORE_UNAVAILABLE,
                ConfigurationAdmission.Latched(GENERATION_CHANGED) to GENERATION_CHANGED,
            )
        refused.forEach { (state, reason) ->
            withClue(state) {
                now = state
                fixture.unchanged {
                    server.preview(fixture.request(), head.tag(), edit(9)).shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, reason)
                    server
                        .save(fixture.request(), head.tag(), UUID.randomUUID().toString(), edit(9))
                        .shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, reason)
                    server
                        .save(fixture.request(), base.tag(), operation, edit(7))
                        .shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, reason)
                }
                server.values(fixture.request()).payload()["revision"].longValue() shouldBe head.revision
                server.history(fixture.request()).payload()["revision"].longValue() shouldBe head.revision
            }
        }
        now = ConfigurationAdmission.Normal
        server.save(fixture.request(), base.tag(), operation, edit(7)).payload()["replayed"].booleanValue() shouldBe true
        server.save(fixture.request(), head.tag(), UUID.randomUUID().toString(), edit(9)).payload()
        fixture.head().revision shouldBe head.revision + 1
    }

    @Test
    fun `authority is decided first`() {
        now = ConfigurationAdmission.Latched(GENERATION_CHANGED)
        val denied = build.service(null, serving)
        denied
            .preview(fixture.request(), fixture.head().tag(), edit(9))
            .shouldRefuse(ConfigurationRefusalCode.DENIED, ConfigurationReason.DENIED)
    }

    @Test
    fun `the host repairs a value that no server may serve`() {
        now = ConfigurationAdmission.Degraded(ConfigurationReason.INVALID_VALUE)
        build.repair(fixture.head(), edit(9)).payload()
        fixture.head().revision shouldBe 2
    }
}
