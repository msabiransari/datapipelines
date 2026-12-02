package co.datapipelines.web.pipelines

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #523 §A — "What the receiver answers to what arrives", rows 2 to 13, one case per row, through the real
 * [PromotionReceiveService.apply] with its collaborators mocked. Each case asserts the row's code, its status, and the
 * `details` map EXACTLY (so every member the row does not name is asserted absent). A step that passes every row reaches
 * the workspace: the inventory double answers `workspace.not_found`, which is how a case shows "neither row answers".
 * The families are a STRICT double: no case here may reach one.
 */
class PromotionReceiveStepShapeTest {
    private val mapper = PipelineJson.objectMapper()
    private val inventory = mockk<PromotionInventoryService>()

    private fun service(authoring: Boolean = false) =
        PromotionReceiveService(
            inventory,
            mockk<PromotionStepFamilies>(),
            mockk(relaxed = true),
            TransactionTemplate(mockk(relaxed = true)),
            authoring,
        )

    private val peer =
        AuthenticatedPrincipal(
            userId = UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    init {
        every { inventory.contextFor(any()) } answers { throw WorkspaceNotFoundException(firstArg()) }
    }

    // ---- builders -------------------------------------------------------------------------------------

    private fun pin(
        id: String,
        version: Int,
        family: String = "pipeline",
        key: String = "acme/$id",
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("family", family)
            put("key", key)
            put("version", version)
            put("id", id)
            put("body_hash", "h-$id-$version")
        }

    private fun entry(
        id: String,
        version: Int,
        vararg pins: ObjectNode,
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("id", id)
            put("name", "acme/$id")
            put("version", version)
            put("body_hash", "h-$id-$version")
            putArray("pins").addAll(pins.toList())
        }

    private fun stepNode(
        runId: String? = RUN_ID,
        workspace: String = "acme",
        arms: Map<String, List<JsonNode>> = mapOf("pipelines" to listOf(entry(A, 1))),
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("source_env", "dev")
            put("key_fingerprint", "fp")
            put("workspace", workspace)
            if (runId != null) put("run_id", runId)
            arms.forEach { (arm, entries) -> putArray(arm).addAll(entries) }
        }

    private fun step(
        runId: String? = RUN_ID,
        workspace: String = "acme",
        arms: Map<String, List<JsonNode>> = mapOf("pipelines" to listOf(entry(A, 1))),
    ): PromotionWire.Batch = StrictRequestBodies.bind(stepNode(runId, workspace, arms), PromotionWire.Batch::class.java)

    private fun refused(
        batch: PromotionWire.Batch,
        authoring: Boolean = false,
    ): ApiException = shouldThrow<ApiException> { service(authoring).apply(batch, peer) }

    private fun ApiException.shouldAnswer(
        code: String,
        status: Int,
        details: Map<String, Any?>,
    ) = assertSoftly {
        withClue("code") { this.code shouldBe code }
        withClue("status") { ApiErrorCatalog.statusFor(code).value() shouldBe status }
        withClue("details, exactly") { this.details shouldBe details }
    }

    private fun malformed(
        reason: String,
        vararg members: Pair<String, Any?>,
    ) = mapOf("reason" to reason) + members

    /** The step passed rows 2 to 13: the receiver resolved the workspace (here: the inventory's refusal). */
    private fun reachesTheWorkspace(batch: PromotionWire.Batch) {
        shouldThrow<WorkspaceNotFoundException> { service().apply(batch, peer) }
        verify(exactly = 1) { inventory.contextFor(batch.workspace) }
        clearMocks(inventory, answers = false, recordedCalls = true)
    }

    private fun neverResolved() = verify(exactly = 0) { inventory.contextFor(any()) }

    // ---- rows ----------------------------------------------------------------------------------------

    @Test
    fun `row 2 - authoring on answers target_is_authoring whatever the body holds, an old batch included`() {
        refused(step(), authoring = true)
            .shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING, 409, mapOf("authoring_enabled" to true))
        // (i) of the combined fixtures: an old batch (no run_id, no pins) that binds, on a server with authoring ON.
        val old = step(runId = null, arms = mapOf("pipelines" to listOf(mapper.createObjectNode().put("name", "p").put("version", 1))))
        refused(old, authoring = true).code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING
        neverResolved()
    }

    @Test
    fun `row 3 - no run_id answers sender_outdated with no details, even with two arms`() {
        refused(step(runId = null)).shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED, 409, emptyMap())
        val twoArms = mapOf("templates" to listOf<JsonNode>(entry("t", 1)), "pipelines" to listOf<JsonNode>(entry(A, 1)))
        refused(step(runId = null, arms = twoArms)).shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED, 409, emptyMap())
        neverResolved()
    }

    @Test
    fun `row 4 - a run_id that is not a UUID's canonical text answers run_id_invalid, before row 5`() {
        listOf("not-a-uuid", RUN_ID.uppercase(), "").forEach { runId ->
            withClue(runId) {
                refused(step(runId = runId)).shouldAnswer(STEP_MALFORMED, 400, malformed("run_id_invalid"))
            }
        }
        refused(step(runId = "not-a-uuid", arms = emptyMap())).shouldAnswer(STEP_MALFORMED, 400, malformed("run_id_invalid"))
        neverResolved()
    }

    @Test
    fun `row 5 - no arm has an entry answers no_entry`() {
        refused(step(arms = emptyMap())).shouldAnswer(STEP_MALFORMED, 400, malformed("no_entry"))
        refused(step(arms = mapOf("pipelines" to emptyList()))).shouldAnswer(STEP_MALFORMED, 400, malformed("no_entry"))
        neverResolved()
    }

    @Test
    fun `row 6 - two arms answer two_arms naming them in the table's order, the endpoints arm counting`() {
        val templatesAndPipelines = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1)), "templates" to listOf<JsonNode>(entry("t", 1)))
        refused(step(arms = templatesAndPipelines))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("two_arms", "arms" to listOf("templates", "pipelines")))
        val withEndpoints = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1)), "endpoints" to listOf<JsonNode>(endpoint()))
        refused(step(arms = withEndpoints))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("two_arms", "arms" to listOf("pipelines", "endpoints")))
        // (iii) of the combined fixtures: a two-arm step naming a workspace that does not exist answers row 6 ...
        refused(step(workspace = "nowhere", arms = templatesAndPipelines)).details["reason"] shouldBe "two_arms"
        neverResolved()
        // ... and the control, a valid step naming that workspace, gets the workspace's refusal and DID resolve it.
        reachesTheWorkspace(step(workspace = "nowhere"))
    }

    @Test
    fun `row 7 - the endpoints arm alone answers steps_unsupported, required 2 and reported 1, no reason`() {
        refused(step(arms = mapOf("endpoints" to listOf<JsonNode>(endpoint()))))
            .shouldAnswer(PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED, 409, mapOf("required" to 2, "reported" to 1))
        neverResolved()
    }

    @Test
    fun `row 8 - an entry without a non-empty string id answers identity_missing with its path, before row 9`() {
        val noIdNoVersion = mapper.createObjectNode().apply { putArray("pins") }
        // An entry valid but for its id comes first: with row 8 gone it is the case that answers another code.
        listOf<JsonNode>(
            entry(A, 1).put("id", ""),
            noIdNoVersion,
            entry(A, 1).put("id", 7),
            mapper.createArrayNode(),
        ).forEach { bad ->
            withClue(bad.toString()) {
                refused(step(arms = mapOf("pipelines" to listOf(bad))))
                    .shouldAnswer(STEP_MALFORMED, 400, malformed("identity_missing", "arm" to "pipelines", "path" to "pipelines[0].id"))
            }
        }
        neverResolved()
    }

    @Test
    fun `row 9 - a version that is not a JSON integer of 1 or more answers version_missing`() {
        listOf<(ObjectNode) -> Unit>(
            { it.put("version", "3") },
            { it.put("version", 1.5) },
            { it.put("version", 0) },
            { it.put("version", -1) },
            { it.remove("version") },
        ).forEach { edit ->
            val bad = entry(A, 1).also(edit)
            withClue(bad.toString()) {
                refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(B, 1, pin(A, 1)), bad))))
                    .shouldAnswer(STEP_MALFORMED, 400, malformed("version_missing", "arm" to "pipelines", "path" to "pipelines[1].version"))
            }
        }
        neverResolved()
    }

    @Test
    fun `row 10 - pins_missing for an entry without an array pins, after a valid entry 0`() {
        val noPins = entry(B, 1).also { it.remove("pins") }
        refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1, pin(B, 1)), noPins))))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("pins_missing", "arm" to "pipelines", "path" to "pipelines[1].pins"))
        refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1).put("pins", "[]")))))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("pins_missing", "arm" to "pipelines", "path" to "pipelines[0].pins"))
        neverResolved()
    }

    @Test
    fun `row 10 - pins_invalid names the offending member of the offending row`() {
        val cases =
            listOf(
                listOf(pin(B, 1).put("version", "3")) to "pipelines[0].pins[0].version",
                listOf(pin(B, 1).put("version", 0)) to "pipelines[0].pins[0].version",
                listOf(pin(B, 1, family = "notebook")) to "pipelines[0].pins[0].family",
                listOf(pin(B, 1).put("key", "")) to "pipelines[0].pins[0].key",
                listOf(pin(B, 1).also { it.remove("body_hash") }) to "pipelines[0].pins[0].body_hash",
                listOf(pin(B, 1), pin(B, 1)) to "pipelines[0].pins[1]",
            )
        cases.forEach { (pins, path) ->
            withClue(path) {
                refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1, *pins.toTypedArray())))))
                    .shouldAnswer(STEP_MALFORMED, 400, malformed("pins_invalid", "arm" to "pipelines", "path" to path))
            }
        }
        val notAnObject = entry(A, 1).also { it.putArray("pins").add("x") }
        refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(notAnObject))))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("pins_invalid", "arm" to "pipelines", "path" to "pipelines[0].pins[0]"))
        neverResolved()
    }

    @Test
    fun `rows 11 and 12 - a tied group in a working or a non-working order passes both rows`() {
        // B1 (no pin), A1 (calls B at 1), B2 (calls A at 1): A reaches B and B reaches A.
        reachesTheWorkspace(
            step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(B, 1), entry(A, 1, pin(B, 1)), entry(B, 2, pin(A, 1))))),
        )
        // A1, B1, B2: the order of a step is not a shape (§D refuses it with the missing dependency).
        reachesTheWorkspace(
            step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1, pin(B, 1)), entry(B, 1), entry(B, 2, pin(A, 1))))),
        )
        // One id never meets row 11.
        reachesTheWorkspace(step())
    }

    @Test
    fun `row 11 - objects_not_tied when the step's own pins do not tie its ids`() {
        val untied =
            listOf(
                // The row that ties A to B taken out of A1's pins.
                listOf(entry(B, 1), entry(A, 1), entry(B, 2, pin(A, 1))),
                // Two ids with pins [].
                listOf(entry(A, 1), entry(B, 1)),
                // A1's row names B at a version the step does not carry.
                listOf(entry(B, 1), entry(A, 1, pin(B, 3)), entry(B, 2, pin(A, 1))),
                // A row of another family never draws an edge.
                listOf(entry(B, 1), entry(A, 1, pin(B, 1, family = "template")), entry(B, 2, pin(A, 1))),
            )
        untied.forEachIndexed { index, entries ->
            withClue("case $index") {
                refused(step(arms = mapOf("pipelines" to entries)))
                    .shouldAnswer(STEP_MALFORMED, 400, malformed("objects_not_tied", "arm" to "pipelines"))
            }
        }
        neverResolved()
    }

    @Test
    fun `row 12 - versions_not_ascending when one id's versions do not strictly ascend`() {
        refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(B, 2, pin(A, 1)), entry(A, 1, pin(B, 1)), entry(B, 1)))))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("versions_not_ascending", "arm" to "pipelines"))
        refused(step(arms = mapOf("pipelines" to listOf<JsonNode>(entry(A, 1), entry(A, 1)))))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("versions_not_ascending", "arm" to "pipelines"))
        neverResolved()
    }

    @Test
    fun `row 13 - an empty resolved namespace answers #791's own 400, after rows 3 to 12`() {
        val root = stepNode()
        root.putArray("lake_references").add(
            mapper.readTree(
                """{"family": "pipeline", "name": "acme/a", "version": 1, "node_id": "n", "datasource": "lake_main",
                   "written": {"catalog": null, "schema": null, "table": "t"}, "resolved": {"namespace": [], "table": "t"}}""",
            ),
        )
        val withEmptyNamespace = StrictRequestBodies.bind(root, PromotionWire.Batch::class.java)
        refused(withEmptyNamespace).shouldAnswer(
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
            400,
            mapOf("reason" to "wrong_type", "path" to "lake_references[0].resolved.namespace", "expected" to "a non-empty array"),
        )
        neverResolved()
    }

    @Test
    fun `row 1 - a body the binder refuses never reaches the receiver, authoring on or off`() {
        val root = stepNode()
        root.putObject("pipelines")
        shouldThrow<ApiException> { StrictRequestBodies.bind(root, PromotionWire.Batch::class.java) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        // A run_id that is not a JSON string is the binder's too.
        val numericRunId = stepNode().put("run_id", 7)
        shouldThrow<ApiException> { StrictRequestBodies.bind(numericRunId, PromotionWire.Batch::class.java) }.code shouldBe
            PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        neverResolved()
    }

    private fun endpoint(): JsonNode = mapper.readTree("""{"path": "/a", "pipeline": "acme/a", "timeout_seconds": 30}""")

    private companion object {
        const val RUN_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
        const val A = "a0000000-0000-4000-8000-00000000000a"
        const val B = "b0000000-0000-4000-8000-00000000000b"
        const val STEP_MALFORMED = PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
    }
}
