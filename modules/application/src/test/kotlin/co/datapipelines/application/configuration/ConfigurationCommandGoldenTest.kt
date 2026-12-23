package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The documents rows 8 to 10 share, compared with what the real service returns and stores over one scripted installation. */
class ConfigurationCommandGoldenTest {
    private val fixture = CommandFixture()

    private fun at(minute: Int) {
        fixture.now = fixture.now.plusSeconds(60L * minute - fixture.now.epochSecond % 3600)
    }

    @Test
    fun `every operation returns its documented example`() {
        val proposal = CommandDocuments.JSON.writeValueAsBytes(golden("proposal"))
        val request = fixture.request()
        val first = fixture.build().start()
        first.preview(fixture.head(), proposal).payload() shouldBe golden("preview")
        first
            .preview(fixture.head(), edit(0))
            .refusal()
            .details()
            .wire() shouldBe golden("validation-error")

        at(minute = 1)
        val operation = id("0b1")
        val base = fixture.head()
        first.save(base, proposal, operation).payload() shouldBe golden("receipt")
        first.save(base, proposal, operation).payload() shouldBe golden("receipt").replayed()
        stored("command_json") shouldBe golden("stored-command")

        at(minute = 2)
        val third = fixture.build(CommandFixture.releases(3)).start()
        third.server.historyDetail(request, 3).payload() shouldBe golden("history-detail")

        at(minute = 3)
        third.repair(fixture.head(), reset(), id("0b2")).payload()["changed_keys"].map { it.textValue() } shouldBe listOf(DAYS)
        third.server.catalog(request).payload() shouldBe golden("catalog")
        third.server.values(request).payload() shouldBe golden("values")
        third.host.export(fixture.request(OPERATOR)).payload() shouldBe golden("values")
        third.server.history(request).payload() shouldBe golden("history")

        at(minute = 4)
        fixture.generation = SECOND
        val old = fixture.head()
        third.rotate(old, id("0b3")).payload() shouldBe golden("rotation-receipt")
        third.rotate(old, id("0b3")).refusal().reason shouldBe ConfigurationReason.GENERATION_CHANGED
        val next = fixture.build(CommandFixture.releases(3))
        next.rotate(old, id("0b3")).payload() shouldBe golden("rotation-receipt").replayed()
    }

    private fun JsonNode.replayed(): JsonNode = deepCopy<ObjectNode>().put("replayed", true)

    private fun stored(column: String) =
        CommandDocuments.JSON.readTree(
            SharedPostgres.ownerJdbc.queryForObject("SELECT $column FROM public.system_config_commands", String::class.java),
        )
}
