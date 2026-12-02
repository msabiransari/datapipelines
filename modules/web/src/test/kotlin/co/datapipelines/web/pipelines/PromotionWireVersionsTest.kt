package co.datapipelines.web.pipelines

import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * A24 (#523 §A) — the wire across versions. A FROZEN copy of the base's (`e5fe755fd`) `Inventory`, `Entry`, `Batch` and
 * `Applied`, annotations and all, reads what this version writes; the new types read what the base wrote. Both through
 * the real mapper (`PipelineJson.objectMapper()`) and, for a request, the real binder (`StrictRequestBodies.bind`).
 */
class PromotionWireVersionsTest {
    private val mapper = PipelineJson.objectMapper()

    // ---- the inventory: A24's three states ----------------------------------------------------------------

    @Test
    fun `the older reader sees the served release, and neither the draft pointer nor the object with no release`() {
        val old = mapper.readValue(LEVEL_ONE_INVENTORY, FrozenInventory::class.java)

        old.pipelines shouldBe listOf(FrozenEntry("acme/a", 2, "h-a2"))
        old.pipelines.map { it.name } shouldBe listOf("acme/a")
    }

    @Test
    fun `the new reader sees T, the pointer word and the served release of each RELEASED object, and nothing of the third`() {
        val inventory = mapper.readValue(LEVEL_ONE_INVENTORY, PromotionWire.Inventory::class.java)

        inventory.promotionSteps shouldBe 1
        val rows = requireNotNull(inventory.storedReleases?.pipelines)
        rows.map { Triple(it.name, it.newestVersion, it.pointer) } shouldBe
            listOf(Triple("acme/a", 5, PromotionWire.Pointer.RELEASE), Triple("acme/b", 3, PromotionWire.Pointer.OTHER))
        rows.map { it.currentVersion } shouldBe listOf(2, null)
        inventory.pipelines.map { it.name } shouldBe listOf("acme/a")
    }

    @Test
    fun `an older target's inventory - the new reader finds no promotion_steps and no stored_releases`() {
        val written = mapper.writeValueAsString(FrozenInventory("uat", false, "acme", listOf(FrozenEntry("acme/a", 2, "h-a2"))))

        val inventory = mapper.readValue(written, PromotionWire.Inventory::class.java)

        inventory.promotionSteps shouldBe null
        inventory.storedReleases shouldBe null
        inventory.pipelines.single().name shouldBe "acme/a"
    }

    @Test
    fun `no draft number, hash or name in the inventory's bytes - the served release's hash IS there`() {
        val bytes = mapper.writeValueAsString(mapper.readValue(LEVEL_ONE_INVENTORY, PromotionWire.Inventory::class.java))

        bytes shouldContain "h-a2"
        bytes shouldNotContain DRAFT_HASH
        bytes shouldNotContain "\"version\":4"
    }

    // ---- the step: the binder, both directions ------------------------------------------------------------

    @Test
    fun `the base's Batch binds a step - run_id dropped as an unknown member`() {
        val old = StrictRequestBodies.bind(mapper.readTree(STEP), FrozenBatch::class.java)

        old.workspace shouldBe "acme"
        old.pipelines.size shouldBe 2
    }

    @Test
    fun `the base's Batch keeps each entry's raw node - pins STILL there`() {
        val old = StrictRequestBodies.bind(mapper.readTree(STEP), FrozenBatch::class.java)

        old.pipelines.map { it.has("pins") } shouldBe listOf(true, true)
        old.pipelines[0]
            .path("pins")[0]
            .path("key")
            .asText() shouldBe "acme/lib"
    }

    @Test
    fun `an old batch binds to the new Batch - run_id is null`() {
        val oldBatch =
            mapper.writeValueAsString(
                FrozenBatch("dev", "ab12cd34", "acme", pipelines = listOf(mapper.readTree("""{"name":"acme/a","version":1}"""))),
            )

        val batch = StrictRequestBodies.bind(mapper.readTree(oldBatch), PromotionWire.Batch::class.java)

        batch.runId shouldBe null
        batch.pipelines
            .single()
            .path("name")
            .asText() shouldBe "acme/a"
    }

    // ---- the answer --------------------------------------------------------------------------------------

    @Test
    fun `the base's Applied reads the new answer - its counts, the objects ignored`() {
        val old = mapper.readValue(ANSWER, FrozenApplied::class.java)

        old.copy(lakeWarnings = null) shouldBe FrozenApplied("acme", "dev", 0, 2, 0, 0, 0, 0)
        old.lakeWarnings?.compared shouldBe true
    }

    @Test
    fun `the new Applied reads the answer's objects, serving_version and outcomes`() {
        val applied = mapper.readValue(ANSWER, PromotionWire.Applied::class.java)

        val row = requireNotNull(applied.objects).single()
        row.objectCreated shouldBe false
        row.servingVersion shouldBe 2
        row.outcomes.map { it.version to it.outcome } shouldBe listOf(3 to "added", 5 to "unchanged")
    }

    // ---- frozen copies of the base (e5fe755fd), annotations and all ------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenInventory(
        @field:JsonProperty("deployment") @get:JsonProperty("deployment") @param:JsonProperty("deployment")
        val deployment: String,
        @field:JsonProperty("authoring_enabled") @get:JsonProperty("authoring_enabled") @param:JsonProperty("authoring_enabled")
        val authoringEnabled: Boolean,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<FrozenEntry> = emptyList(),
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<FrozenEntry> = emptyList(),
        @field:JsonProperty("datasources") @get:JsonProperty("datasources") @param:JsonProperty("datasources")
        val datasources: List<String> = emptyList(),
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<FrozenEntry> = emptyList(),
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<FrozenEntry> = emptyList(),
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<FrozenEntry> = emptyList(),
        @field:JsonProperty("endpoint_capabilities")
        @get:JsonProperty("endpoint_capabilities")
        @param:JsonProperty("endpoint_capabilities")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val endpointCapabilities: PromotionWire.EndpointCapabilities? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenEntry(
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
        val currentVersion: Int,
        @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
        val bodyHash: String,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenBatch(
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("key_fingerprint") @get:JsonProperty("key_fingerprint") @param:JsonProperty("key_fingerprint")
        val keyFingerprint: String,
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<JsonNode> = emptyList(),
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<JsonNode> = emptyList(),
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: List<PromotionWire.EndpointEntry> = emptyList(),
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<JsonNode> = emptyList(),
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<JsonNode> = emptyList(),
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<JsonNode> = emptyList(),
        @field:JsonProperty("lake_references") @get:JsonProperty("lake_references") @param:JsonProperty("lake_references")
        @field:JsonSetter(contentNulls = Nulls.FAIL)
        @param:JsonSetter(contentNulls = Nulls.FAIL)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeReferences: List<PromotionWire.LakeReference>? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenApplied(
        @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
        val workspace: String,
        @field:JsonProperty("source_env") @get:JsonProperty("source_env") @param:JsonProperty("source_env")
        val sourceEnv: String,
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: Int,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: Int,
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: Int = 0,
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: Int = 0,
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: Int = 0,
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: Int = 0,
        @field:JsonProperty("lake_warnings") @get:JsonProperty("lake_warnings") @param:JsonProperty("lake_warnings")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val lakeWarnings: PromotionWire.LakeWarnings? = null,
    )

    private companion object {
        /** The draft release behind `acme/b`'s pointer: on the target's own tables only, never on the wire. */
        const val DRAFT_HASH = "h-b4-draft"

        /** §A's level-1 fixture: a served release (`acme/a`), a draft pointer (`acme/b`), and no row for the third. */
        val LEVEL_ONE_INVENTORY =
            """
            { "deployment": "uat", "authoring_enabled": false, "workspace": "acme", "promotion_steps": 1,
              "pipelines": [ { "name": "acme/a", "current_version": 2, "body_hash": "h-a2" } ],
              "stored_releases": {
                "templates": [], "parameter_sets": [],
                "pipelines": [ { "id": "7c1f0000-0000-4000-8000-000000000001", "name": "acme/a", "newest_version": 5,
                                 "newest_hash": "h-a5", "pointer": "release", "current_version": 2 },
                               { "id": "9e420000-0000-4000-8000-000000000002", "name": "acme/b", "newest_version": 3,
                                 "newest_hash": "h-b3", "pointer": "other", "current_version": null } ],
                "visualizations": [], "dashboards": [] } }
            """.trimIndent()

        /** §A's schematic step with its elided payloads left out: run_id, two entries, each with `pins`. */
        val STEP =
            """
            { "source_env": "dev", "key_fingerprint": "ab12cd34", "workspace": "acme",
              "run_id": "3f2b6c1e-8a57-4d0c-9a41-0c5e2f7b9d10",
              "templates": [], "parameter_sets": [],
              "pipelines": [
                { "id": "7c1f0000-0000-4000-8000-000000000001", "version": 3, "body_hash": "h-a3", "name": "acme/a",
                  "pins": [ { "family": "template", "key": "acme/lib", "version": 4, "id": "acme/lib", "body_hash": "h-l4" } ] },
                { "id": "7c1f0000-0000-4000-8000-000000000001", "version": 5, "body_hash": "h-a5", "name": "acme/a",
                  "pins": [] } ],
              "endpoints": [], "visualizations": [], "dashboards": [],
              "lake_references": [] }
            """.trimIndent()

        /** §A's answer to that step. */
        val ANSWER =
            """
            { "workspace": "acme", "source_env": "dev", "templates": 0, "pipelines": 2, "endpoints": 0, "parameter_sets": 0,
              "visualizations": 0, "dashboards": 0,
              "lake_warnings": { "compared": true, "total": 0, "rows": [] },
              "objects": [ { "family": "pipeline", "id": "7c1f0000-0000-4000-8000-000000000001", "object_created": false,
                             "serving_version": 2,
                             "outcomes": [ { "version": 3, "outcome": "added" }, { "version": 5, "outcome": "unchanged" } ] } ] }
            """.trimIndent()
    }
}
