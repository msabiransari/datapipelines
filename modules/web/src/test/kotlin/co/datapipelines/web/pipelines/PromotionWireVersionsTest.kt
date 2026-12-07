package co.datapipelines.web.pipelines

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * A24 (#523 §A; §A at level 2) — the wire across versions. A FROZEN copy of the base's (`e5fe755fd`) `Inventory`,
 * `Entry`, `Batch` and `Applied`, annotations and all, reads what this version writes; the new types read what the base wrote. Both through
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

    // ---- level 2: the four pairs, each naming its reader, its payload and what is observed ----------------

    /** Pair (a): a level-2 inventory, as this lane's types write it, read by the FROZEN base inventory: it binds, five arms equal. */
    @Test
    fun `pair a - the base's inventory reader binds a level-2 inventory and its five arms are equal`() {
        val written = mapper.writeValueAsString(mapper.readValue(LEVEL_TWO_INVENTORY, PromotionWire.Inventory::class.java))
        val current = mapper.readValue(written, PromotionWire.Inventory::class.java)

        val old = mapper.readValue(written, BaseInventory::class.java)

        old.promotionSteps shouldBe 2
        val oldArms = requireNotNull(old.storedReleases)
        val newArms = requireNotNull(current.storedReleases)
        listOf(
            oldArms.templates to newArms.templates,
            oldArms.parameterSets to newArms.parameterSets,
            oldArms.pipelines to newArms.pipelines,
            oldArms.visualizations to newArms.visualizations,
            oldArms.dashboards to newArms.dashboards,
        ).forEach { (frozen, live) ->
            frozen.orEmpty().map { listOf(it.id, it.name, it.newestVersion, it.newestHash, it.pointer, it.currentVersion) } shouldBe
                live.orEmpty().map { listOf(it.id, it.name, it.newestVersion, it.newestHash, it.pointer, it.currentVersion) }
        }
        withClue("non-vacuity: the pipelines arm holds a row and the API arm is written") {
            oldArms.pipelines.orEmpty().size shouldBe 1
            mapper.readTree(written).at("/stored_releases/endpoints").size() shouldBe 2
        }
    }

    /** Pair (b), a step of ONE object: the new `Applied` written, read by the FROZEN base `Applied`; the member names are the base's. */
    @Test
    fun `pair b - the base's Applied reads the new answer to a one-object step member for member`() {
        val answer =
            PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "dev",
                templates = 0,
                pipelines = 2,
                lakeWarnings = PromotionWire.LakeWarnings(compared = true),
                objects =
                    listOf(
                        PromotionWire.AppliedObject("pipeline", A_ID, false, 2, listOf(outcome(3, "added"), outcome(5, "unchanged"))),
                    ),
            )
        val written = mapper.writeValueAsString(answer)

        mapper.readValue(written, BaseApplied::class.java) shouldBe
            BaseApplied(
                "acme",
                "dev",
                0,
                2,
                lakeWarnings = PromotionWire.LakeWarnings(compared = true),
                objects =
                    listOf(
                        BaseAppliedObject("pipeline", A_ID, false, 2, listOf(baseOutcome(3, "added"), baseOutcome(5, "unchanged"))),
                    ),
            )
        mapper
            .readTree(written)
            .fieldNames()
            .asSequence()
            .toSet() shouldBe BASE_APPLIED_MEMBERS
    }

    /**
     * Pair (b), #523's group B1, A1, B2 (A is `acme/a`, B is `acme/b`): two rows in the order of each object's first entry,
     * B's first, then A's; no `callable_keys`, no `bound_nodes`. The RED twins — A's row dropped, the rows in the plan's
     * order — are not what the frozen reader holds.
     */
    @Test
    fun `pair b - the base's Applied reads the new answer to a group in the answer's order, B first, and no number`() {
        val answer =
            PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "dev",
                templates = 0,
                pipelines = 3,
                lakeWarnings = PromotionWire.LakeWarnings(compared = true),
                objects =
                    listOf(
                        PromotionWire.AppliedObject("pipeline", B_ID, true, 2, listOf(outcome(1, "added"), outcome(2, "added"))),
                        PromotionWire.AppliedObject("pipeline", A_ID, true, 1, listOf(outcome(1, "added"))),
                    ),
            )
        val written = mapper.writeValueAsString(answer)
        val held = mapper.readValue(written, BaseApplied::class.java)

        val b = BaseAppliedObject("pipeline", B_ID, true, 2, listOf(baseOutcome(1, "added"), baseOutcome(2, "added")))
        val a = BaseAppliedObject("pipeline", A_ID, true, 1, listOf(baseOutcome(1, "added")))
        val expected = BaseApplied("acme", "dev", 0, 3, lakeWarnings = PromotionWire.LakeWarnings(compared = true), objects = listOf(b, a))
        held shouldBe expected
        mapper
            .readTree(written)
            .fieldNames()
            .asSequence()
            .toSet() shouldBe BASE_APPLIED_MEMBERS
        withClue("RED twin: A's row dropped") { (held == expected.copy(objects = listOf(b))) shouldBe false }
        withClue("RED twin: the rows in the plan's order") { (held == expected.copy(objects = listOf(a, b))) shouldBe false }
    }

    /** Pair (c), its inventory half: a level-1 inventory read by the new types — level 1, no `endpoints` arm, decodable. */
    @Test
    fun `pair c - the new types read a level-1 inventory as level 1 with no endpoints arm and decodable`() {
        val inventory = mapper.readValue(LEVEL_ONE_INVENTORY, PromotionWire.Inventory::class.java)

        inventory.promotionSteps shouldBe 1
        requireNotNull(inventory.storedReleases).endpoints shouldBe null
        PromotionStoredReleases.readable(inventory) shouldBe true
        withClue("at level 2 the same lists without the API arm are NOT decodable") {
            PromotionStoredReleases.readable(inventory.copy(promotionSteps = 2)) shouldBe false
        }
    }

    /** Pair (d): fixture S, what the new types write for its values, compared decoded; its RED twin lacks `lake_references`. */
    @Test
    fun `pair d - fixture S equals what the new types write for its values`() {
        val entries =
            listOf(
                apiEntry(
                    "GET",
                    3,
                    "h-o3",
                    "acme/orders/by_region.sql",
                    5,
                    30,
                    "Orders by region",
                    "7c1f0d3a-5b2e-4c6f-8a90-1b2c3d4e5f60",
                    "h-p5",
                ),
                apiEntry("GET", 4, "h-o4", "acme/orders/by_region_v2.sql", 1, 60, "", "9d2e1f4b-6c3a-4d7e-9b01-2c3d4e5f6a71", "h-q1"),
            )
        val batch =
            PromotionWire.Batch(
                sourceEnv = "dev",
                keyFingerprint = "ab12cd34",
                workspace = "acme",
                endpoints = entries,
                lakeReferences = emptyList(),
                runId = "3f2b0c1e-6a4d-4c7e-9b1a-2d5e8f0a1b2c",
            )
        val written = mapper.readTree(mapper.writeValueAsString(batch))
        val fixture = mapper.readTree(FIXTURE_S)

        written shouldBe fixture
        withClue("RED twin: S without lake_references") {
            (written == (fixture.deepCopy() as ObjectNode).apply { remove("lake_references") }) shouldBe false
        }
        withClue("the bound step reads S's entries as nodes") {
            StrictRequestBodies.bind(fixture, PromotionWire.Batch::class.java).endpoints shouldBe entries
        }
    }

    /**
     * Pair (d): A-CREATED and A-EXISTING through the new types; RED twins without `lake_warnings`, without
     * `bound_nodes`, with `callable_keys`.
     */
    @Test
    @Suppress("LongMethod") // two fixtures and their three red twins, each spelled out beside the type it pins
    fun `pair d - fixtures A-CREATED and A-EXISTING equal what the new types write`() {
        val route = "/acme/orders/{region}"
        val created =
            mapper.readTree(
                mapper.writeValueAsString(
                    PromotionWire.Applied(
                        workspace = "acme",
                        sourceEnv = "dev",
                        templates = 0,
                        pipelines = 0,
                        endpoints = 2,
                        lakeWarnings = PromotionWire.LakeWarnings(compared = true),
                        objects =
                            listOf(
                                PromotionWire.AppliedObject(
                                    "api_endpoint",
                                    route,
                                    true,
                                    4,
                                    listOf(outcome(3, "added"), outcome(4, "added")),
                                ),
                            ),
                        callableKeys = 1,
                        boundNodes = 1,
                    ),
                ),
            )
        val existing =
            mapper.readTree(
                mapper.writeValueAsString(
                    PromotionWire.Applied(
                        workspace = "acme",
                        sourceEnv = "dev",
                        templates = 0,
                        pipelines = 0,
                        endpoints = 2,
                        lakeWarnings = PromotionWire.LakeWarnings(compared = true),
                        objects =
                            listOf(
                                PromotionWire.AppliedObject(
                                    "api_endpoint",
                                    route,
                                    false,
                                    3,
                                    listOf(outcome(3, "unchanged"), outcome(4, "added")),
                                ),
                            ),
                    ),
                ),
            )

        created shouldBe mapper.readTree(FIXTURE_A_CREATED)
        existing shouldBe mapper.readTree(FIXTURE_A_EXISTING)
        val createdFixture = mapper.readTree(FIXTURE_A_CREATED) as ObjectNode
        withClue("RED twin: A-CREATED without lake_warnings") {
            (created == createdFixture.deepCopy().apply { remove("lake_warnings") }) shouldBe false
        }
        withClue("RED twin: A-CREATED without bound_nodes") {
            (created == createdFixture.deepCopy().apply { remove("bound_nodes") }) shouldBe false
        }
        withClue("RED twin: A-EXISTING with callable_keys added") {
            (existing == (mapper.readTree(FIXTURE_A_EXISTING) as ObjectNode).apply { put("callable_keys", 0) }) shouldBe false
        }
    }

    /**
     * Pair (d): A-CHANGED — the `details` of `target_changed` for release 3 of the route, the object named by its route key,
     * as THE RECEIVER writes them: fixture S applied by the real `PromotionReceiveService` over an API port whose release 3
     * is stored (the same hash) at the first look and gone at the second, the one way that refusal is raised.
     */
    @Test
    fun `pair d - fixture A-CHANGED equals the details the receiver writes for an API object`() {
        val step = StrictRequestBodies.bind(mapper.readTree(FIXTURE_S), PromotionWire.Batch::class.java)
        val refused = runCatching { changedReceiver().apply(step, PEER) }.exceptionOrNull()
        withClue("the receiver refused with target_changed: $refused") {
            (refused as? ApiException)?.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED
        }
        val written = mapper.readTree(mapper.writeValueAsString((refused as ApiException).details))

        written shouldBe mapper.readTree(FIXTURE_A_CHANGED)
        withClue("RED twin: A-CHANGED without version") {
            (written == (mapper.readTree(FIXTURE_A_CHANGED) as ObjectNode).apply { remove("version") }) shouldBe false
        }
    }

    /**
     * The receiver for A-CHANGED: an API port whose every release reads as stored with the sent hash at the FIRST look and
     * absent at every later one (the target changed between the two), the five other ports never reached.
     */
    private fun changedReceiver(): PromotionReceiveService {
        val looks = HashMap<Pair<String, Int>, Int>()
        val hashes = HashMap<Pair<String, Int>, String>()
        val api =
            object : PromotionStepPort {
                override val family = FamilyKey.API_ENDPOINT

                override fun read(
                    workspaceId: UUID,
                    entry: PromotionStepShape.Entry,
                ): StepItem {
                    val hash = entry.body.path("body_hash").asText()
                    hashes[entry.id to entry.version] = hash
                    return StepItem(entry, hash, entry.id, entry.pins.map { StepPinKey(it.family, it.key, it.version) }.toSet(), entry.body)
                }

                override fun storedVersion(
                    workspaceId: UUID,
                    id: String,
                    version: Int,
                ): StepStoredVersion? {
                    val seen = looks.merge(id to version, 1, Int::plus)
                    return if (seen == 1 && version == CHANGED_VERSION) StepStoredVersion(true, hashes.getValue(id to version)) else null
                }

                override fun storedObject(
                    workspaceId: UUID,
                    id: String,
                ) = null

                override fun identityOf(
                    workspaceId: UUID,
                    key: String,
                ) = null

                override fun prepareRow(
                    workspaceId: UUID,
                    highest: StepItem,
                    stored: Boolean,
                    actor: UUID,
                ) = error("A-CHANGED is refused before a row is prepared")

                override fun land(
                    workspaceId: UUID,
                    item: StepItem,
                    actor: UUID,
                ) = error("A-CHANGED is refused before a release lands")

                override fun conflict(
                    workspaceId: UUID,
                    item: StepItem,
                ) = IllegalStateException("A-CHANGED has no conflict")

                override fun setPointer(
                    workspaceId: UUID,
                    highest: StepItem,
                ) = error("A-CHANGED is refused before a pointer is set")
            }
        val others =
            listOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD)
                .map { key -> mockk<PromotionStepPort> { every { family } returns key } }
        val inventory =
            mockk<PromotionInventoryService> {
                every { contextFor("acme") } returns WorkspaceContext(WORKSPACE_ID, "acme")
            }
        return PromotionReceiveService(
            inventory,
            PromotionStepFamilies(listOf(api) + others),
            mockk(relaxed = true),
            TransactionTemplate(mockk(relaxed = true)),
            authoringEnabled = false,
        )
    }

    @Test
    fun `observation - the base's Batch reads fixture S`() {
        val old = StrictRequestBodies.bind(mapper.readTree(FIXTURE_S), BaseBatch::class.java)

        old.workspace shouldBe "acme"
        old.runId shouldBe "3f2b0c1e-6a4d-4c7e-9b1a-2d5e8f0a1b2c"
        old.endpoints.map { Triple(it.path, it.method, it.pipelineVersion) } shouldBe
            listOf(Triple("/acme/orders/{region}", "GET", 5), Triple("/acme/orders/{region}", "GET", 1))
    }

    @Suppress("LongParameterList") // the API entry's members, each a parameter so a case names the one it changes
    private fun apiEntry(
        method: String,
        version: Int,
        hash: String,
        pipeline: String,
        pipelineVersion: Int,
        timeout: Int,
        description: String,
        pinId: String,
        pinHash: String,
    ): JsonNode =
        (
            mapper.valueToTree<ObjectNode>(
                PromotionWire.EndpointEntry(
                    "/acme/orders/{region}",
                    method,
                    version,
                    hash,
                    pipeline,
                    pipelineVersion,
                    timeout,
                    description,
                ),
            )
        ).apply {
            putArray("pins")
                .addObject()
                .put("family", "pipeline")
                .put("key", pipeline)
                .put("version", pipelineVersion)
                .put("id", pinId)
                .put("body_hash", pinHash)
        }

    private fun outcome(
        version: Int,
        word: String,
    ) = PromotionWire.AppliedOutcome(version, word)

    private fun baseOutcome(
        version: Int,
        word: String,
    ) = BaseAppliedOutcome(version, word)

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
        val endpoints: List<FrozenEndpointEntry> = emptyList(),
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

    /**
     * FROZEN: the predecessors' `PromotionWire.EndpointEntry` — the same type at `e5fe755fd` and at level 2's base
     * (`c46bd9563`), `PromotionWire.kt:347-382`; level 2 replaced the live type with the level-2 entry.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class FrozenEndpointEntry(
        @field:JsonProperty("path") @get:JsonProperty("path") @param:JsonProperty("path")
        val path: String,
        @field:JsonProperty("pipeline") @get:JsonProperty("pipeline") @param:JsonProperty("pipeline")
        val pipeline: String,
        @field:JsonProperty("timeout_seconds") @get:JsonProperty("timeout_seconds") @param:JsonProperty("timeout_seconds")
        val timeoutSeconds: Int? = null,
        @field:JsonProperty("description") @get:JsonProperty("description") @param:JsonProperty("description")
        val description: String = "",
        @field:JsonProperty("method") @get:JsonProperty("method") @param:JsonProperty("method")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val method: String? = null,
        @field:JsonProperty("pipeline_version") @get:JsonProperty("pipeline_version") @param:JsonProperty("pipeline_version")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val pipelineVersion: Int? = null,
        @field:JsonProperty("pipeline_body_hash")
        @get:JsonProperty("pipeline_body_hash")
        @param:JsonProperty("pipeline_body_hash")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val pipelineBodyHash: String? = null,
        @field:JsonProperty("request_body") @get:JsonProperty("request_body") @param:JsonProperty("request_body")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val requestBody: String? = null,
    ) {
        @get:JsonIgnore
        val isMethodEntry: Boolean get() = method != null && method != "GET"
    }

    // ---- #792 §A.1: the base's inventory, frozen before the member exists ---------------------------------------------

    @Test
    fun `before 792 - two runs of the real inventory service over the fixture write the same bytes`() {
        InventoryBefore792.bytes() shouldBe InventoryBefore792.bytes()
    }

    @Test
    fun `before 792 - the frozen reader decodes the base's own output to the expected value, every nested list non-empty`() {
        val decoded = mapper.readValue(InventoryBefore792.frozenFile(), Before792Inventory::class.java)

        decoded shouldBe InventoryBefore792.EXPECTED
        InventoryBefore792.nestedLists(decoded).forEach { (path, list) -> withClue(path) { list.isNullOrEmpty() shouldBe false } }
    }

    /** #792 pair (a) — a sender of this version reads the base's target: it reads, the member is absent, it cannot answer. */
    @Test
    fun `792 pair a - this Inventory reads the base's output, the member is absent and it cannot answer`() {
        val read = mapper.readValue(InventoryBefore792.frozenFile(), PromotionWire.Inventory::class.java)

        read.lakeTableStates shouldBe null
        read.canAnswerLakeTableStates() shouldBe false
        mapper.readTree(InventoryBefore792.frozenFile()).has("lake_table_states") shouldBe false
    }

    /**
     * #792 pair (b) — a sender of the base reads this version's target: the frozen reader over THIS lane's real output for
     * the same fixture decodes to the expected value, member for member, every nested list non-empty; and over the frozen
     * file to the same value. Decoded values are compared, never two JSON trees.
     */
    @Test
    fun `792 pair b - the base's reader decodes this version's output to the expected value, nested lists included`() {
        val current = InventoryBefore792.bytes()
        mapper.readTree(current).path("lake_table_states").booleanValue() shouldBe true

        val decoded = mapper.readValue(current, Before792Inventory::class.java)

        decoded shouldBe InventoryBefore792.EXPECTED
        InventoryBefore792.nestedLists(decoded).forEach { (path, list) -> withClue(path) { list.isNullOrEmpty() shouldBe false } }
        mapper.readValue(InventoryBefore792.frozenFile(), Before792Inventory::class.java) shouldBe decoded
    }

    /** #792 pair (c) — both of this version: this Inventory over this lane's real output can answer. */
    @Test
    fun `792 pair c - this Inventory over this version's output can answer`() {
        mapper.readValue(InventoryBefore792.bytes(), PromotionWire.Inventory::class.java).canAnswerLakeTableStates() shouldBe true
    }

    /**
     * #792 RED twins — the member as a STRING is refused by the strict reader the client reads an inventory with
     * ([co.datapipelines.pipeline.PipelineJson], coercion of scalars off: `treeToValue` on the envelope's `data`), as a
     * string `promotion_steps` is; `false` and `null` read and cannot answer.
     */
    @Test
    fun `792 red twins - a string member is refused by the client's reader, false and null cannot answer`() {
        val current = mapper.readTree(InventoryBefore792.bytes()) as com.fasterxml.jackson.databind.node.ObjectNode

        val asString = current.deepCopy().put("lake_table_states", "true")
        val stepsAsString = current.deepCopy().put("promotion_steps", "2")
        listOf(asString, stepsAsString).forEach { document ->
            withClue(document.toString().take(80)) {
                shouldThrow<com.fasterxml.jackson.databind.exc.MismatchedInputException> {
                    mapper.treeToValue(document, PromotionWire.Inventory::class.java)
                }
            }
        }
        mapper
            .treeToValue(current.deepCopy().put("lake_table_states", false), PromotionWire.Inventory::class.java)
            .canAnswerLakeTableStates() shouldBe false
        mapper
            .treeToValue(current.deepCopy().putNull("lake_table_states"), PromotionWire.Inventory::class.java)
            .canAnswerLakeTableStates() shouldBe false
    }

    // ---- frozen copies of level 2's base (c46bd9563): the level-1 wire, annotations and all -------------------------

    /** FROZEN: the base's `PromotionWire.Inventory` (`PromotionWire.kt:33-105`), its helper functions left out. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseInventory(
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
        @field:JsonProperty("promotion_steps") @get:JsonProperty("promotion_steps") @param:JsonProperty("promotion_steps")
        val promotionSteps: Int? = null,
        @field:JsonProperty("stored_releases") @get:JsonProperty("stored_releases") @param:JsonProperty("stored_releases")
        val storedReleases: BaseStoredReleases? = null,
    )

    /** FROZEN: the base's `PromotionWire.StoredReleases` (`PromotionWire.kt:427-444`): the five arms. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseStoredReleases(
        @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
        val templates: List<BaseStoredRelease>? = null,
        @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
        val parameterSets: List<BaseStoredRelease>? = null,
        @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
        val pipelines: List<BaseStoredRelease>? = null,
        @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
        val visualizations: List<BaseStoredRelease>? = null,
        @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
        val dashboards: List<BaseStoredRelease>? = null,
    )

    /** FROZEN: the base's `PromotionWire.StoredRelease` (`PromotionWire.kt:446-460`). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseStoredRelease(
        @field:JsonProperty("id") @get:JsonProperty("id") @param:JsonProperty("id")
        val id: String,
        @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
        val name: String,
        @field:JsonProperty("newest_version") @get:JsonProperty("newest_version") @param:JsonProperty("newest_version")
        val newestVersion: Int,
        @field:JsonProperty("newest_hash") @get:JsonProperty("newest_hash") @param:JsonProperty("newest_hash")
        val newestHash: String,
        @field:JsonProperty("pointer") @get:JsonProperty("pointer") @param:JsonProperty("pointer")
        val pointer: String,
        @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val currentVersion: Int?,
    )

    /** FROZEN: the base's `PromotionWire.Applied` (`PromotionWire.kt:386-425`). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseApplied(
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
        @field:JsonProperty("objects") @get:JsonProperty("objects") @param:JsonProperty("objects")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val objects: List<BaseAppliedObject>? = null,
    )

    /** FROZEN: the base's `PromotionWire.AppliedObject` (`PromotionWire.kt:468-482`). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseAppliedObject(
        @field:JsonProperty("family") @get:JsonProperty("family") @param:JsonProperty("family")
        val family: String,
        @field:JsonProperty("id") @get:JsonProperty("id") @param:JsonProperty("id")
        val id: String,
        @field:JsonProperty("object_created") @get:JsonProperty("object_created") @param:JsonProperty("object_created")
        val objectCreated: Boolean,
        @field:JsonProperty("serving_version") @get:JsonProperty("serving_version") @param:JsonProperty("serving_version")
        @JsonInclude(JsonInclude.Include.ALWAYS)
        val servingVersion: Int?,
        @field:JsonProperty("outcomes") @get:JsonProperty("outcomes") @param:JsonProperty("outcomes")
        val outcomes: List<BaseAppliedOutcome>,
    )

    /** FROZEN: the base's `PromotionWire.AppliedOutcome` (`PromotionWire.kt:484-494`), its constants left out. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseAppliedOutcome(
        @field:JsonProperty("version") @get:JsonProperty("version") @param:JsonProperty("version")
        val version: Int,
        @field:JsonProperty("outcome") @get:JsonProperty("outcome") @param:JsonProperty("outcome")
        val outcome: String,
    )

    /** FROZEN: the base's `PromotionWire.Batch` (`PromotionWire.kt:157-227`), its entry the predecessors' [FrozenEndpointEntry]. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class BaseBatch(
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
        val endpoints: List<FrozenEndpointEntry> = emptyList(),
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
        @field:JsonProperty("run_id") @get:JsonProperty("run_id") @param:JsonProperty("run_id")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val runId: String? = null,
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

        const val A_ID = "7c1f0000-0000-4000-8000-00000000000a"
        const val B_ID = "7c1f0000-0000-4000-8000-00000000000b"

        /** The base `Applied`'s member names, as it writes an answer with objects and lake warnings. */
        val BASE_APPLIED_MEMBERS =
            setOf(
                "workspace",
                "source_env",
                "templates",
                "pipelines",
                "endpoints",
                "parameter_sets",
                "visualizations",
                "dashboards",
                "lake_warnings",
                "objects",
            )

        /** level 2 §A's inventory at level 2: one pipeline row and the two rows of the API arm. */
        val LEVEL_TWO_INVENTORY =
            """
            { "deployment": "uat", "authoring_enabled": false, "workspace": "acme", "promotion_steps": 2,
              "endpoint_capabilities": { "methods": ["POST", "PUT", "DELETE"], "exact_pin": true,
                                         "request_body_modes": ["none", "optional", "required"] },
              "stored_releases": {
                "templates": [], "parameter_sets": [],
                "pipelines": [ { "id": "7c1f0000-0000-4000-8000-000000000001", "name": "acme/orders/by_region.sql",
                                 "newest_version": 5, "newest_hash": "h-p5", "pointer": "release", "current_version": 5 } ],
                "visualizations": [], "dashboards": [],
                "endpoints": [
                  { "path": "/acme/orders/{region}", "method": "GET",  "newest_version": 4, "newest_hash": "h-o4", "pointer": "release", "current_version": 4 },
                  { "path": "/acme/orders/{region}", "method": "POST", "newest_version": 1, "newest_hash": "h-p1", "pointer": "none", "current_version": null } ] } }
            """.trimIndent()

        /** level 2 §A's FIXTURE S, verbatim (wire-only: its hashes are the hashes of nothing). */
        val FIXTURE_S =
            """
            { "source_env": "dev", "key_fingerprint": "ab12cd34", "workspace": "acme",
              "run_id": "3f2b0c1e-6a4d-4c7e-9b1a-2d5e8f0a1b2c",
              "templates": [], "parameter_sets": [], "pipelines": [], "visualizations": [], "dashboards": [],
              "endpoints": [
                { "path": "/acme/orders/{region}", "method": "GET", "version": 3, "body_hash": "h-o3",
                  "pipeline": "acme/orders/by_region.sql", "pipeline_version": 5, "timeout_seconds": 30, "description": "Orders by region",
                  "pins": [ { "family": "pipeline", "key": "acme/orders/by_region.sql", "version": 5,
                              "id": "7c1f0d3a-5b2e-4c6f-8a90-1b2c3d4e5f60", "body_hash": "h-p5" } ] },
                { "path": "/acme/orders/{region}", "method": "GET", "version": 4, "body_hash": "h-o4",
                  "pipeline": "acme/orders/by_region_v2.sql", "pipeline_version": 1, "timeout_seconds": 60, "description": "",
                  "pins": [ { "family": "pipeline", "key": "acme/orders/by_region_v2.sql", "version": 1,
                              "id": "9d2e1f4b-6c3a-4d7e-9b01-2c3d4e5f6a71", "body_hash": "h-q1" } ] } ],
              "lake_references": [] }
            """.trimIndent()

        /** level 2 §A's FIXTURE A-CREATED, verbatim. */
        val FIXTURE_A_CREATED =
            """
            { "workspace": "acme", "source_env": "dev",
              "templates": 0, "pipelines": 0, "endpoints": 2, "parameter_sets": 0, "visualizations": 0, "dashboards": 0,
              "lake_warnings": { "compared": true, "total": 0, "rows": [] },
              "objects": [ { "family": "api_endpoint", "id": "/acme/orders/{region}",
                             "object_created": true, "serving_version": 4,
                             "outcomes": [ { "version": 3, "outcome": "added" }, { "version": 4, "outcome": "added" } ] } ],
              "callable_keys": 1, "bound_nodes": 1 }
            """.trimIndent()

        /** level 2 §A's FIXTURE A-EXISTING, verbatim. */
        val FIXTURE_A_EXISTING =
            """
            { "workspace": "acme", "source_env": "dev",
              "templates": 0, "pipelines": 0, "endpoints": 2, "parameter_sets": 0, "visualizations": 0, "dashboards": 0,
              "lake_warnings": { "compared": true, "total": 0, "rows": [] },
              "objects": [ { "family": "api_endpoint", "id": "/acme/orders/{region}",
                             "object_created": false, "serving_version": 3,
                             "outcomes": [ { "version": 3, "outcome": "unchanged" }, { "version": 4, "outcome": "added" } ] } ] }
            """.trimIndent()

        /** A-CHANGED's release: the first of fixture S's two, stored at the first look and gone at the second. */
        const val CHANGED_VERSION = 3

        val WORKSPACE_ID: UUID = UUID.fromString("11111111-2222-3333-4444-555555555555")

        /** The peer the receiver attributes a step to: a promotion receiver's server key. */
        val PEER =
            AuthenticatedPrincipal(
                userId = UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
                email = "peer@keys.invalid",
                displayName = "peer",
                authMethod = AuthMethod.PROMOTION,
                keyId = "PEER00000001",
                keyKind = ApiKeyKind.SERVER,
                keyRole = KeyRole.PROMOTION_RECEIVER,
            )

        /** level 2 §A's FIXTURE A-CHANGED, verbatim. */
        const val FIXTURE_A_CHANGED = """{ "object": { "family": "api_endpoint", "id": "/acme/orders/{region}" }, "version": 3 }"""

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

/**
 * #792 §A.1 — the inventory as the base BEFORE #792 (`ddd334d07`) wrote it, frozen in the lane's first commit: ONE
 * deterministic fixture over the REAL [PromotionInventoryService] (its collaborators answer fixed ids, names, versions
 * and hashes; one object of every family, so every nested list has an element, `stored_releases.endpoints` included),
 * the base's own output of it (`promotion-wire/inventory-before-792.json`, written by the real mapper, never typed), a
 * FROZEN reader (`Before792…`, copies of the base's `Inventory` and every type nested in it, annotations and all) and
 * ONE expected value of that reader, built by hand from the fixture's constants. #523's `Frozen…` and #879's `Base…`
 * classes above are other lanes' frozen bases and are neither edited nor reused.
 */
internal object InventoryBefore792 {
    const val RESOURCE = "/promotion-wire/inventory-before-792.json"
    private val WORKSPACE_ID: UUID = UUID.fromString("7920a000-0000-4000-8000-000000000001")
    private val PIPELINE_ID: UUID = UUID.fromString("7920a000-0000-4000-8000-000000000002")
    private val SET_ID: UUID = UUID.fromString("7920a000-0000-4000-8000-000000000003")
    private val CHART_ID: UUID = UUID.fromString("7920a000-0000-4000-8000-000000000004")
    private val DASHBOARD_ID: UUID = UUID.fromString("7920a000-0000-4000-8000-000000000005")
    private val OWNER_ID: UUID = UUID.fromString("7920a000-0000-4000-8000-000000000006")
    private val AT: java.time.Instant = java.time.Instant.parse("2026-12-04T00:00:00Z")
    private const val RELEASE = PromotionWire.Pointer.RELEASE

    /** The real service over collaborators that answer this fixture and nothing else. */
    @Suppress("LongMethod") // one stub per collaborator the real service reads, each answering only this fixture
    fun service(): PromotionInventoryService {
        val workspaces =
            mockk<co.datapipelines.auth.WorkspaceRepository> {
                every { findByName("acme") } returns
                    co.datapipelines.auth.Workspace(
                        WORKSPACE_ID,
                        "acme",
                        "Acme",
                        isPersonal = false,
                        createdBy = null,
                        isDeleted = false,
                        createdAt = AT,
                    )
            }
        val pipelines =
            mockk<co.datapipelines.pipeline.PipelineRepository> {
                every { findAll(WORKSPACE_ID) } returns
                    listOf(co.datapipelines.pipeline.PipelineRecord(PIPELINE_ID, "acme/p", "P", "", OWNER_ID, 3, AT, AT))
                every { findCurrentVersionDetail(WORKSPACE_ID, PIPELINE_ID) } returns
                    co.datapipelines.pipeline.PipelineVersionDetail(
                        PIPELINE_ID,
                        3,
                        co.datapipelines.pipeline.PipelineVersionStatus.RELEASED,
                        "h-p3",
                        AT,
                        OWNER_ID,
                    )
            }
        val templates =
            mockk<co.datapipelines.templates.TemplateRepository> {
                every { list(workspaceId = WORKSPACE_ID, offset = 0, limit = 200, releasedOnly = true) } returns
                    listOf(
                        co.datapipelines.templates.Template(
                            id = "acme/t.sql",
                            version = 2,
                            dialect = co.datapipelines.typesystem.Dialect.POSTGRES,
                            displayName = "T",
                            description = "",
                            body = "",
                            bodyHash = "h-t2",
                            createdAt = AT,
                            createdBy = OWNER_ID,
                        ),
                    )
            }
        val datasources =
            mockk<co.datapipelines.datasources.DatasourceRegistry> {
                every { listVisible(dialect = null, workspaceId = WORKSPACE_ID) } returns
                    listOf(
                        co.datapipelines.datasources.Datasource(
                            name = "lake_main",
                            displayName = "Lake",
                            dialect = co.datapipelines.typesystem.Dialect.LAKE,
                            jdbcUrl = "jdbc:duckdb:",
                            ownerWorkspaceId = WORKSPACE_ID,
                        ),
                    )
            }
        val released = co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
        val parameterSets =
            mockk<co.datapipelines.parameters.ParameterSetRepository> {
                every { findCurrentVersions(WORKSPACE_ID) } returns
                    listOf(co.datapipelines.parameters.CurrentParameterSetVersion(SET_ID, "acme/s", "S", 4, "h-s4", released))
            }
        val visualizations =
            mockk<co.datapipelines.visualization.VisualizationService> {
                every { currentVersions(WORKSPACE_ID) } returns
                    listOf(co.datapipelines.visualization.CurrentArtifactVersion(CHART_ID, "acme/v", "V", 5, "h-v5", released))
            }
        val dashboards =
            mockk<co.datapipelines.visualization.DashboardService> {
                every { currentVersions(WORKSPACE_ID) } returns
                    listOf(co.datapipelines.visualization.CurrentArtifactVersion(DASHBOARD_ID, "acme/d", "D", 6, "h-d6", released))
            }
        val row = {
            id: UUID,
            name: String,
            version: Int,
            ->
            StoredReleaseRow(id.toString(), name, name, version, "h-$version", RELEASE, version)
        }
        val storedReleases =
            mockk<PromotionStoredReleases> {
                every { projection(WORKSPACE_ID) } returns
                    PromotionStoredReleases.Projection(
                        templates = listOf(StoredReleaseRow("acme/t.sql", "acme/t.sql", "T", 2, "h-2", RELEASE, 2)),
                        parameterSets = listOf(row(SET_ID, "acme/s", 4)),
                        pipelines = listOf(row(PIPELINE_ID, "acme/p", 3)),
                        visualizations = listOf(row(CHART_ID, "acme/v", 5)),
                        dashboards = listOf(row(DASHBOARD_ID, "acme/d", 6)),
                        endpoints =
                            listOf(
                                co.datapipelines.application.endpoints.StoredEndpointReleaseRow(
                                    path = "/acme/orders",
                                    method = "POST",
                                    legacy = false,
                                    newestVersion = 7,
                                    newestHash = "h-7",
                                    pointer = RELEASE,
                                    currentVersion = 7,
                                ),
                            ),
                    )
            }
        return PromotionInventoryService(
            workspaces = workspaces,
            pipelines = pipelines,
            templates = templates,
            datasources = datasources,
            deploymentName = "uat",
            authoringEnabled = false,
            parameterSets = parameterSets,
            visualizations = visualizations,
            dashboards = dashboards,
            storedReleases = storedReleases,
        )
    }

    /** The real service's output for the fixture, written by the real mapper. */
    fun bytes(): String = PipelineJson.objectMapper().writeValueAsString(service().inventoryOf("acme"))

    /** The base's output, as the first commit froze it. */
    fun frozenFile(): String = requireNotNull(InventoryBefore792::class.java.getResource(RESOURCE)) { "missing $RESOURCE" }.readText()

    /** The expected value of the frozen reader, every member at every depth written out from the constants above. */
    val EXPECTED =
        Before792Inventory(
            deployment = "uat",
            authoringEnabled = false,
            workspace = "acme",
            pipelines = listOf(Before792Entry("acme/p", 3, "h-p3")),
            templates = listOf(Before792Entry("acme/t.sql", 2, "h-t2")),
            datasources = listOf("lake_main"),
            parameterSets = listOf(Before792Entry("acme/s", 4, "h-s4")),
            visualizations = listOf(Before792Entry("acme/v", 5, "h-v5")),
            dashboards = listOf(Before792Entry("acme/d", 6, "h-d6")),
            endpointCapabilities =
                Before792EndpointCapabilities(
                    methods = listOf("POST", "PUT", "DELETE"),
                    exactPin = true,
                    requestBodyModes = listOf("none", "optional", "required"),
                ),
            promotionSteps = 2,
            storedReleases =
                Before792StoredReleases(
                    templates = listOf(Before792StoredRelease("acme/t.sql", "acme/t.sql", 2, "h-2", RELEASE, 2)),
                    parameterSets = listOf(Before792StoredRelease(SET_ID.toString(), "acme/s", 4, "h-4", RELEASE, 4)),
                    pipelines = listOf(Before792StoredRelease(PIPELINE_ID.toString(), "acme/p", 3, "h-3", RELEASE, 3)),
                    visualizations = listOf(Before792StoredRelease(CHART_ID.toString(), "acme/v", 5, "h-5", RELEASE, 5)),
                    dashboards = listOf(Before792StoredRelease(DASHBOARD_ID.toString(), "acme/d", 6, "h-6", RELEASE, 6)),
                    endpoints = listOf(Before792StoredEndpointRelease("/acme/orders", "POST", 7, "h-7", RELEASE, 7)),
                ),
        )

    /** Every nested list of a decoded value, by its wire path: each must hold an element. */
    fun nestedLists(value: Before792Inventory): Map<String, List<*>?> {
        val stored = value.storedReleases
        return linkedMapOf(
            "pipelines" to value.pipelines,
            "templates" to value.templates,
            "datasources" to value.datasources,
            "parameter_sets" to value.parameterSets,
            "visualizations" to value.visualizations,
            "dashboards" to value.dashboards,
            "endpoint_capabilities.methods" to value.endpointCapabilities?.methods,
            "endpoint_capabilities.request_body_modes" to value.endpointCapabilities?.requestBodyModes,
            "stored_releases.templates" to stored?.templates,
            "stored_releases.parameter_sets" to stored?.parameterSets,
            "stored_releases.pipelines" to stored?.pipelines,
            "stored_releases.visualizations" to stored?.visualizations,
            "stored_releases.dashboards" to stored?.dashboards,
            "stored_releases.endpoints" to stored?.endpoints,
        )
    }
}

/** FROZEN (#792): the base's `PromotionWire.Inventory` (`ddd334d07`, `PromotionWire.kt:33-90`), its helper functions left out. */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Before792Inventory(
    @field:JsonProperty("deployment") @get:JsonProperty("deployment") @param:JsonProperty("deployment")
    val deployment: String,
    @field:JsonProperty("authoring_enabled") @get:JsonProperty("authoring_enabled") @param:JsonProperty("authoring_enabled")
    val authoringEnabled: Boolean,
    @field:JsonProperty("workspace") @get:JsonProperty("workspace") @param:JsonProperty("workspace")
    val workspace: String,
    @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
    val pipelines: List<Before792Entry> = emptyList(),
    @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
    val templates: List<Before792Entry> = emptyList(),
    @field:JsonProperty("datasources") @get:JsonProperty("datasources") @param:JsonProperty("datasources")
    val datasources: List<String> = emptyList(),
    @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
    val parameterSets: List<Before792Entry> = emptyList(),
    @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
    val visualizations: List<Before792Entry> = emptyList(),
    @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
    val dashboards: List<Before792Entry> = emptyList(),
    @field:JsonProperty("endpoint_capabilities")
    @get:JsonProperty("endpoint_capabilities")
    @param:JsonProperty("endpoint_capabilities")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val endpointCapabilities: Before792EndpointCapabilities? = null,
    @field:JsonProperty("promotion_steps") @get:JsonProperty("promotion_steps") @param:JsonProperty("promotion_steps")
    val promotionSteps: Int? = null,
    @field:JsonProperty("stored_releases") @get:JsonProperty("stored_releases") @param:JsonProperty("stored_releases")
    val storedReleases: Before792StoredReleases? = null,
)

/** FROZEN (#792): the base's `PromotionWire.EndpointCapabilities` (`PromotionWire.kt:115-126`). */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Before792EndpointCapabilities(
    @field:JsonProperty("methods") @get:JsonProperty("methods") @param:JsonProperty("methods")
    val methods: List<String> = emptyList(),
    @field:JsonProperty("exact_pin") @get:JsonProperty("exact_pin") @param:JsonProperty("exact_pin")
    val exactPin: Boolean = false,
    @field:JsonProperty("request_body_modes")
    @get:JsonProperty("request_body_modes")
    @param:JsonProperty("request_body_modes")
    val requestBodyModes: List<String> = emptyList(),
)

/** FROZEN (#792): the base's `PromotionWire.Entry` (`PromotionWire.kt:129-137`). */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Before792Entry(
    @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
    val name: String,
    @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
    val currentVersion: Int,
    @field:JsonProperty("body_hash") @get:JsonProperty("body_hash") @param:JsonProperty("body_hash")
    val bodyHash: String,
)

/** FROZEN (#792): the base's `PromotionWire.StoredReleases` (`PromotionWire.kt:420-437`): six lists. */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Before792StoredReleases(
    @field:JsonProperty("templates") @get:JsonProperty("templates") @param:JsonProperty("templates")
    val templates: List<Before792StoredRelease>? = null,
    @field:JsonProperty("parameter_sets") @get:JsonProperty("parameter_sets") @param:JsonProperty("parameter_sets")
    val parameterSets: List<Before792StoredRelease>? = null,
    @field:JsonProperty("pipelines") @get:JsonProperty("pipelines") @param:JsonProperty("pipelines")
    val pipelines: List<Before792StoredRelease>? = null,
    @field:JsonProperty("visualizations") @get:JsonProperty("visualizations") @param:JsonProperty("visualizations")
    val visualizations: List<Before792StoredRelease>? = null,
    @field:JsonProperty("dashboards") @get:JsonProperty("dashboards") @param:JsonProperty("dashboards")
    val dashboards: List<Before792StoredRelease>? = null,
    @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val endpoints: List<Before792StoredEndpointRelease>? = null,
)

/** FROZEN (#792): the base's `PromotionWire.StoredEndpointRelease` (`PromotionWire.kt:443-457`). */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Before792StoredEndpointRelease(
    @field:JsonProperty("path") @get:JsonProperty("path") @param:JsonProperty("path")
    val path: String,
    @field:JsonProperty("method") @get:JsonProperty("method") @param:JsonProperty("method")
    val method: String,
    @field:JsonProperty("newest_version") @get:JsonProperty("newest_version") @param:JsonProperty("newest_version")
    val newestVersion: Int,
    @field:JsonProperty("newest_hash") @get:JsonProperty("newest_hash") @param:JsonProperty("newest_hash")
    val newestHash: String,
    @field:JsonProperty("pointer") @get:JsonProperty("pointer") @param:JsonProperty("pointer")
    val pointer: String,
    @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    val currentVersion: Int?,
)

/** FROZEN (#792): the base's `PromotionWire.StoredRelease` (`PromotionWire.kt:465-479`). */
@JsonIgnoreProperties(ignoreUnknown = true)
internal data class Before792StoredRelease(
    @field:JsonProperty("id") @get:JsonProperty("id") @param:JsonProperty("id")
    val id: String,
    @field:JsonProperty("name") @get:JsonProperty("name") @param:JsonProperty("name")
    val name: String,
    @field:JsonProperty("newest_version") @get:JsonProperty("newest_version") @param:JsonProperty("newest_version")
    val newestVersion: Int,
    @field:JsonProperty("newest_hash") @get:JsonProperty("newest_hash") @param:JsonProperty("newest_hash")
    val newestHash: String,
    @field:JsonProperty("pointer") @get:JsonProperty("pointer") @param:JsonProperty("pointer")
    val pointer: String,
    @field:JsonProperty("current_version") @get:JsonProperty("current_version") @param:JsonProperty("current_version")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    val currentVersion: Int?,
)
