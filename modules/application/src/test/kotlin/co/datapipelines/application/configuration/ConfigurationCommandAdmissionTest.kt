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
    private val memory = CommandMemory()
    private val fixture = CommandFixture(memory)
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
    fun `a degraded preview and save each record one failure`() {
        val tag = fixture.head().tag()
        server.preview(fixture.request(), tag, edit(9)).payload()
        server.preview(fixture.request(), tag, byteArrayOf()).shouldRefuse(
            ConfigurationRefusalCode.INVALID,
            ConfigurationReason.MALFORMED_PROPOSAL,
        )
        fixture.failures().size shouldBe 0
        now = ConfigurationAdmission.Degraded(STORE_UNAVAILABLE)
        fixture.unchanged {
            server.preview(fixture.request(), tag, edit(9)).shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, STORE_UNAVAILABLE)
            fixture.failures().map { it.first() } shouldBe listOf("preview")
            server
                .save(fixture.request(), tag, UUID.randomUUID().toString(), edit(9))
                .shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, STORE_UNAVAILABLE)
            fixture.failures().map { it.first() } shouldBe listOf("preview", "save")
        }
    }

    @Test
    fun `preview audits the deciding admission even if recovery or degradation intervenes`() {
        val degraded = ConfigurationAdmission.Degraded(STORE_UNAVAILABLE)
        val changing =
            object : ConfigurationAdmissionDecision by serving {
                override val admission: ConfigurationAdmission
                    get() {
                        val decision = now
                        now = if (decision == degraded) ConfigurationAdmission.Normal else degraded
                        return decision
                    }
            }
        val service = build.service(InteractiveConfigurationAccess { true }, changing)
        val tag = fixture.head().tag()
        service.preview(fixture.request(), tag, edit(9)).payload()
        now shouldBe degraded
        fixture.failures().size shouldBe 0
        service.preview(fixture.request(), tag, edit(9)).shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, STORE_UNAVAILABLE)
        now shouldBe ConfigurationAdmission.Normal
        fixture.failures().single() shouldBe listOf("preview", ADMIN.actor, "unavailable", null, "[]", CORRELATION.toString())
    }

    @Test
    fun `a failing sink gets one attempt per degraded refusal and preserves the outcome`() {
        val attempts = mutableListOf<String>()
        val broken =
            object : ConfigurationCommandStore by memory {
                override fun recordFailure(failure: CommandFailure) {
                    attempts += failure.kind.wire
                    error("insert refused")
                }
            }
        val service =
            ConfigurationCommands(build.engine, broken, InteractiveConfigurationAccess { true }, serving) {
                build.storageFailures += it
            }
        val tag = fixture.head().tag()
        now = ConfigurationAdmission.Degraded(STORE_UNAVAILABLE)
        service.preview(fixture.request(), tag, edit(9)).shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, STORE_UNAVAILABLE)
        attempts shouldBe listOf("preview")
        service
            .save(fixture.request(), tag, UUID.randomUUID().toString(), edit(9))
            .shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, STORE_UNAVAILABLE)
        attempts shouldBe listOf("preview", "save")
        build.storageFailures.size shouldBe 2
        fixture.failures().size shouldBe 0
    }

    @Test
    fun `no preview, save or replay is answered until the target is served again`() {
        val base = fixture.head()
        val operation = UUID.randomUUID().toString()
        server.save(fixture.request(), base.tag(), operation, edit(7)).payload()
        val head = fixture.head()
        // The audit attempts of one authorized, well-formed preview in each state: only a degraded one is recorded (1365-r3 ruling).
        val refused =
            listOf(
                Triple(ConfigurationAdmission.Starting, NOT_INITIALIZED, 0),
                Triple(ConfigurationAdmission.Degraded(STORE_UNAVAILABLE), STORE_UNAVAILABLE, 1),
                Triple(ConfigurationAdmission.Latched(GENERATION_CHANGED), GENERATION_CHANGED, 0),
            )
        refused.forEach { (state, reason, attempts) ->
            withClue(state) {
                now = state
                fixture.unchanged {
                    val before = fixture.failures()
                    server.preview(fixture.request(), head.tag(), edit(9)).shouldRefuse(ConfigurationRefusalCode.UNAVAILABLE, reason)
                    val added = fixture.failures().drop(before.size)
                    added.size shouldBe attempts
                    added.forEach { it.first() shouldBe "preview" }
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
