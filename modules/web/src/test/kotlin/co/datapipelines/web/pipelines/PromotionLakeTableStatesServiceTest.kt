package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeNameStates
import co.datapipelines.application.lake.LakeTableIdentity
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #792 §B — the REAL [PromotionLakeTableStatesService]; the workspace lookup and [LakeNameStates] are fakes that record.
 * The service does not trim (the route does, `PromotionControllerTest`), resolves the workspace FIRST, calls `states`
 * exactly once, and maps each answered position back in the order asked.
 */
class PromotionLakeTableStatesServiceTest {
    private val acme = UUID.randomUUID()
    private val lookups = mutableListOf<String>()
    private val asked = mutableListOf<List<LakeNameStates.Asked>>()
    private val states = mockk<LakeNameStates>()
    private val service =
        PromotionLakeTableStatesService(
            { name ->
                lookups += name
                if (name == " acme ") acme else throw WorkspaceNotFoundException(name)
            },
            states,
        )

    init {
        every { states.states(acme, any()) } answers {
            val rows = secondArg<List<LakeNameStates.Asked>>()
            asked += rows
            rows.map { row ->
                when (row.table) {
                    "events" -> LakeNameStates.Answered(row, "available", LakeTableIdentity(listOf("north", "east"), "events"))
                    else -> LakeNameStates.Answered(row, "unresolved", null)
                }
            }
        }
    }

    @Test
    fun `a known workspace - one lookup of the name as given, one states call in order, resolved mapped member for member`() {
        val rows = listOf(row("lake_main", "lakecat", "north", "events"), row("lake_main", null, null, "orders"))

        val answer = service.answer(" acme ", rows)

        lookups shouldBe listOf(" acme ")
        asked shouldBe
            listOf(
                listOf(
                    LakeNameStates.Asked("lake_main", "lakecat", "north", "events"),
                    LakeNameStates.Asked("lake_main", null, null, "orders"),
                ),
            )
        answer.rows.map { it.datasource to it.written } shouldBe rows.map { it.datasource to it.written }
        answer.rows.map { it.state } shouldBe listOf("available", "unresolved")
        answer.rows[0].resolved shouldBe PromotionWire.LakeIdentity(listOf("north", "east"), "events")
        val tree = StrictRequestBodies.MAPPER.valueToTree<JsonNode>(answer)
        tree.at("/rows/0/resolved/namespace").map { it.asText() } shouldBe listOf("north", "east")
        tree.at("/rows/1").has("resolved") shouldBe false
        tree
            .at("/rows/1/written")
            .fieldNames()
            .asSequence()
            .toList() shouldBe listOf("catalog", "schema", "table")
        tree.at("/rows/1/written/catalog").isNull shouldBe true
    }

    @Test
    fun `an empty list with a known workspace - one lookup, one states call with nothing, an empty answer`() {
        service.answer(" acme ", emptyList()).rows.shouldBeEmpty()

        lookups shouldBe listOf(" acme ")
        asked shouldBe listOf(emptyList())
    }

    @Test
    fun `an unknown workspace is not_found and states is never called, with rows or without`() {
        listOf(emptyList(), listOf(row("lake_main", null, null, "events"))).forEach { rows ->
            val refusal = shouldThrow<WorkspaceNotFoundException> { service.answer("acme", rows) }
            refusal.details shouldBe mapOf("workspace" to "acme")
        }

        lookups shouldBe listOf("acme", "acme")
        verify(exactly = 0) { states.states(any(), any()) }
    }

    private fun row(
        datasource: String,
        catalog: String?,
        schema: String?,
        table: String,
    ) = PromotionWire.LakeTableStatesRow(datasource, PromotionWire.LakeWrittenName(catalog, schema, table))
}
