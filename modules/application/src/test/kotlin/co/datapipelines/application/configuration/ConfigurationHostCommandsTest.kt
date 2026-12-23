package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.TextNode
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import co.datapipelines.application.configuration.ConfigurationReason as Reason
import co.datapipelines.application.configuration.ConfigurationRefusalCode as Code

/** The host's repair and rotation, over a store in memory. */
class ConfigurationHostCommandsTest {
    private val rows = CommandMemory()
    private val fixture = CommandFixture(rows)

    @Test
    fun `a repair mends a head that no save or export accepts`() {
        fixture.build().start()
        rows.damage { it.revise(values = it.values + (DAYS to TextNode.valueOf(CANARY))) }
        val build = fixture.build()
        val base = fixture.head()
        fixture.unchanged {
            build.host.export(fixture.request(OPERATOR)).shouldRefuse(Code.UNAVAILABLE, Reason.INVALID_VALUE, DAYS)
            build.repair(base, edit(0)).shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
            build.repair(base, edit("x", key = NOTE)).shouldRefuse(Code.INVALID, Reason.INVALID_VALUE, DAYS)
            build.repair(base, restore(1)).shouldRefuse(Code.INVALID, Reason.MALFORMED_PROPOSAL)
            build.repair(base, "{".toByteArray()).shouldRefuse(Code.INVALID, Reason.MALFORMED_PROPOSAL)
            build.rotate(base).shouldRefuse(Code.UNAVAILABLE, Reason.INVALID_VALUE, DAYS)
        }
        build.repair(base, reset()).payload()["revision"].longValue() shouldBe 2
        val history =
            build.server
                .history(fixture.request(), limit = 1)
                .payload()["items"]
                .single()
        history["changes"].single()["before"].isNull shouldBe true
        history["actor"].textValue() shouldBe "host:Operator One"
        history.toString() shouldNotContain CANARY
        rows.durable().last() shouldNotContain CANARY
        build.host
            .export(fixture.request(OPERATOR))
            .payload()["values"][DAYS]
            .intValue() shouldBe 14
    }

    @Test
    fun `a repair restores a lost target but not a lost baseline`() {
        fixture.build().start()
        rows.damage { it.revise(values = it.values - DAYS) }
        val build = fixture.build()
        build.server
            .preview(fixture.request(), fixture.head().tag(), edit(7))
            .shouldRefuse(Code.UNAVAILABLE, Reason.MISSING_MANAGED_VALUE, DAYS)
        build.repair(fixture.head(), edit(7)).payload()
        rows.damage { it.revise(origins = it.origins - DAYS) }
        fixture.unchanged {
            build.repair(fixture.head(), reset()).shouldRefuse(Code.UNAVAILABLE, Reason.INVALID_STATE, DAYS)
        }
    }

    @Test
    fun `a rotation carries the head into one new generation`() {
        val build = fixture.build().start()
        build.save(fixture.head(), edit(7)).payload()
        val old = fixture.head()
        fixture.generation = SECOND
        fixture
            .build()
            .rotate(old, id("0b1"))
            .payload()["new_generation"]
            .textValue() shouldBe SECOND.toString()
        fixture.head() shouldBe ConfigurationHead(SECOND, 1)

        val next = fixture.build().start()
        next.save(fixture.head(), reset()).payload()
        fixture.unchanged {
            val again = fixture.build()
            again.rotate(old, id("0b1")).payload()["head_revision"].longValue() shouldBe 1
            val conflicts =
                listOf(
                    again.rotate(old, id("0b1"), caller = ConfigurationCaller.Host("Another")),
                    again.rotate(old, id("0b1"), reason = "Another"),
                    again.rotate(old, id("0b1"), backup = "another"),
                    again.rotate(old.copy(revision = 1), id("0b1")),
                )
            conflicts.forEach { it.shouldRefuse(Code.COMMAND_CONFLICT, Reason.COMMAND_CONFLICT) }
            again.rotate(old, id("0b2")).shouldRefuse(Code.STALE, Reason.STALE)
            again.save(old, edit(9)).shouldRefuse(Code.STALE, Reason.STALE)
            again.repair(old, edit(9)).shouldRefuse(Code.STALE, Reason.STALE)
        }
        val detail = next.server.historyDetail(fixture.request(), 1).payload()
        detail["values"][DAYS].intValue() shouldBe 7
        detail["origins"][DAYS]["value"].intValue() shouldBe 14
        detail["changes"].shouldBeEmpty()

        fixture.generation = id("003")
        fixture.build().rotate(fixture.head(), id("0b3")).payload()
        fixture.build().rotate(old, id("0b1")).shouldRefuse(Code.STALE, Reason.STALE)
    }

    @Test
    fun `a failing notifier changes nothing about a committed save`() {
        val build = fixture.build().start()
        build.failSignal = true
        build.save(fixture.head(), edit(7)).payload()["replayed"].booleanValue() shouldBe false
        build.signals shouldBe listOf(fixture.head())
        build.provider
            .capture()
            ?.target
            ?.id shouldBe fixture.head()
        fixture.counts() shouldBe listOf(2, 1, 2)
    }

    @Test
    fun `a repair is judged by the engine without a store`() {
        val engine = EngineFixture()
        val head = engine.boot()
        val broken = checkNotNull(engine.store.state).withValues(head) { it - WINDOW }

        fun repair(vararg edits: ConfigurationEdit) = engine.engine.prepareRepair(broken, head.id, edits.toList())
        (repair(ConfigurationEdit.Reset(WINDOW)) as ConfigurationOutcome.Prepared)
            .snapshot.target.values
            .keys shouldBe head.values.keys
        (repair(ConfigurationEdit.Reset(LIMIT)) as ConfigurationOutcome.Refused).reason shouldBe Reason.NO_CHANGE
        engine.store.writes.size shouldBe 1
    }

    private fun ConfigurationState.withValues(
        head: ConfigurationRevision,
        change: (Map<String, JsonNode?>) -> Map<String, JsonNode?>,
    ): ConfigurationState {
        val revision =
            ConfigurationRevision(
                head.id,
                head.savedAt,
                head.installedCatalog,
                change(head.values),
                head.origins,
                head.minimumReaderVersion,
            )
        return ConfigurationState(false, head.id.generation, head.id.revision, NOW, true, revision)
    }
}
