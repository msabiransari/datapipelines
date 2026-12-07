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

    /** level 2 — row 7 at level 2: the `endpoints` arm alone is a step; `steps_unsupported` is never raised by this server. */
    @Test
    fun `row 7 - the endpoints arm alone goes on to the workspace at level 2`() {
        reachesTheWorkspace(api(apiEntry(version = 1), apiEntry(version = 2)))
        reachesTheWorkspace(api(apiEntry(method = "POST", version = 1)))
    }

    @Test
    fun `row 8 at level 2 - an API entry without a string path or one of the four methods answers identity_missing, path first`() {
        val cases =
            listOf(
                apiEntry().omitting("path") to "endpoints[0].path",
                apiEntry().having("path", 7L) to "endpoints[0].path",
                apiEntry().having("path", "") to "endpoints[0].path",
                apiEntry().omitting("path").omitting("method") to "endpoints[0].path",
                apiEntry().omitting("method") to "endpoints[0].method",
                apiEntry().having("method", "PATCH") to "endpoints[0].method",
                apiEntry().having("method", "get") to "endpoints[0].method",
                apiEntry().having("method", 1L) to "endpoints[0].method",
            )
        cases.forEach { (entry, path) ->
            withClue("$entry") {
                refused(api(entry)).shouldAnswer(STEP_MALFORMED, 400, malformed("identity_missing", "arm" to "endpoints", "path" to path))
            }
        }
        val notAnObject = step(arms = mapOf("endpoints" to listOf<JsonNode>(mapper.readTree("7"))))
        refused(notAnObject)
            .shouldAnswer(STEP_MALFORMED, 400, malformed("identity_missing", "arm" to "endpoints", "path" to "endpoints[0].path"))
        neverResolved()
    }

    @Test
    fun `row 9 at level 2 - an API version that is not an integer of 1 to 2147483647 answers version_missing`() {
        listOf<Any?>(0L, -1L, 2_147_483_648L, 4_294_967_297L, 1.5, "1", null, ABSENT).forEach { value ->
            withClue("version $value") {
                refused(api(apiEntry().having("version", value)))
                    .shouldAnswer(STEP_MALFORMED, 400, malformed("version_missing", "arm" to "endpoints", "path" to "endpoints[0].version"))
            }
        }
        neverResolved()
    }

    @Test
    fun `row 10 at level 2 - pins absent answers pins_missing, and pins that are not one pipeline row answer pins_invalid`() {
        refused(api(apiEntry().omitting("pins")))
            .shouldAnswer(STEP_MALFORMED, 400, malformed("pins_missing", "arm" to "endpoints", "path" to "endpoints[0].pins"))
        val invalid =
            listOf(
                apiEntry().having("pins", "x") to "endpoints[0].pins",
                apiEntry().apply { putArray("pins") } to "endpoints[0].pins",
                apiEntry().apply { (get("pins") as com.fasterxml.jackson.databind.node.ArrayNode).add(pin(A, 1)) } to "endpoints[0].pins",
                apiEntry().apply { putArray("pins").add(pin(A, 1, family = "template")) } to "endpoints[0].pins[0].family",
                apiEntry().apply { putArray("pins").add(pin(A, 1).put("version", 0)) } to "endpoints[0].pins[0].version",
                apiEntry().apply { putArray("pins").add(pin(A, 1).put("version", 2_147_483_648L)) } to "endpoints[0].pins[0].version",
                apiEntry().apply { putArray("pins").add(pin(A, 1).apply { remove("id") }) } to "endpoints[0].pins[0].id",
            )
        invalid.forEach { (entry, path) ->
            withClue(path) {
                refused(api(entry)).shouldAnswer(STEP_MALFORMED, 400, malformed("pins_invalid", "arm" to "endpoints", "path" to path))
            }
        }
        neverResolved()
    }

    @Test
    fun `row 10a - a member of an API entry absent, null or of another type or range answers entry_invalid naming it`() {
        val cases =
            listOf<Pair<ObjectNode, String>>(
                apiEntry().omitting("body_hash") to "body_hash",
                apiEntry().having("body_hash", null) to "body_hash",
                apiEntry().having("body_hash", 7L) to "body_hash",
                apiEntry().omitting("pipeline") to "pipeline",
                apiEntry().having("pipeline", "  ") to "pipeline",
                apiEntry().having("pipeline_version", 0L) to "pipeline_version",
                apiEntry().having("pipeline_version", 2_147_483_648L) to "pipeline_version",
                apiEntry().having("pipeline_version", "1") to "pipeline_version",
                apiEntry().having("timeout_seconds", 2_147_483_648L) to "timeout_seconds",
                apiEntry().having("timeout_seconds", -2_147_483_649L) to "timeout_seconds",
                apiEntry().having("timeout_seconds", 30.5) to "timeout_seconds",
                apiEntry().having("timeout_seconds", "30") to "timeout_seconds",
                apiEntry().having("timeout_seconds", null) to "timeout_seconds",
                apiEntry().having("description", null) to "description",
                apiEntry().omitting("description") to "description",
                apiEntry().having("description", 1L) to "description",
                // Members in the table's order, the first one found.
                apiEntry().omitting("description").having("pipeline", "") to "pipeline",
            )
        cases.forEach { (entry, member) ->
            withClue("$member in $entry") {
                refused(api(entry))
                    .shouldAnswer(STEP_MALFORMED, 400, malformed("entry_invalid", "arm" to "endpoints", "path" to "endpoints[0].$member"))
            }
        }
        neverResolved()
    }

    @Test
    fun `the integers at level 2 - representable values go on, and a value that narrows to an allowed one is refused`() {
        withClue("the upper bound and a negative timeout are representable: the step goes on (the bounds are point 4's)") {
            reachesTheWorkspace(api(apiEntry(version = MAX_INT, pipelineVersion = MAX_INT).having("timeout_seconds", MAX_INT.toLong())))
            reachesTheWorkspace(api(apiEntry().having("timeout_seconds", -1L)))
            reachesTheWorkspace(api(apiEntry().having("description", "")))
        }
        val witnesses =
            listOf(
                Triple(
                    apiEntry(pipelineVersion = 1).having("pipeline_version", WRAPS_TO_ONE),
                    "entry_invalid",
                    "endpoints[0].pipeline_version",
                ),
                Triple(
                    apiEntry(pipelineVersion = 1).apply { putArray("pins").add(apiPin(1).put("version", WRAPS_TO_ONE)) },
                    "pins_invalid",
                    "endpoints[0].pins[0].version",
                ),
                Triple(apiEntry().having("version", WRAPS_TO_ONE), "version_missing", "endpoints[0].version"),
                Triple(apiEntry().having("timeout_seconds", WRAPS_TO_NEGATIVE), "entry_invalid", "endpoints[0].timeout_seconds"),
            )
        assertSoftly {
            witnesses.forEach { (entry, reason, path) ->
                withClue("a value that narrows to an allowed one: $path") {
                    refused(api(entry)).shouldAnswer(STEP_MALFORMED, 400, malformed(reason, "arm" to "endpoints", "path" to path))
                }
            }
        }
    }

    @Test
    fun `the precedence at level 2 - rows 8, 9, 10 and 10a entry by entry, then row 11, then row 12`() {
        val cases =
            listOf(
                listOf(apiEntry().omitting("method").omitting("pins")) to
                    malformed("identity_missing", "arm" to "endpoints", "path" to "endpoints[0].method"),
                listOf(apiEntry().omitting("pins").omitting("pipeline")) to
                    malformed("pins_missing", "arm" to "endpoints", "path" to "endpoints[0].pins"),
                listOf(apiEntry().having("pipeline", "").having("version", 0L)) to
                    malformed("version_missing", "arm" to "endpoints", "path" to "endpoints[0].version"),
                listOf(apiEntry(version = 1).having("pipeline", ""), apiEntry(version = 2).omitting("path")) to
                    malformed("entry_invalid", "arm" to "endpoints", "path" to "endpoints[0].pipeline"),
                listOf(apiEntry(version = 1), apiEntry(path = "/acme/v1/other", version = 2).omitting("timeout_seconds")) to
                    malformed("entry_invalid", "arm" to "endpoints", "path" to "endpoints[1].timeout_seconds"),
                listOf(apiEntry(version = 2), apiEntry(version = 1)) to malformed("versions_not_ascending", "arm" to "endpoints"),
            )
        cases.forEach { (entries, details) ->
            withClue("$entries") { refused(api(*entries.toTypedArray())).shouldAnswer(STEP_MALFORMED, 400, details) }
        }
        neverResolved()
    }

    /**
     * Row 11 at level 2: two routes in one step are refused WHERE ROW 11 STANDS — the outcome is captured first, then the
     * workspace is shown never resolved, then the refusal is asserted. The control, the valid one-route step through the
     * same mocks, DID resolve it.
     */
    @Test
    fun `row 11 at level 2 - two routes in one step answer objects_not_tied before the workspace is resolved`() {
        reachesTheWorkspace(api(apiEntry(version = 1), apiEntry(version = 2)))

        val pairs =
            listOf(
                listOf(apiEntry(version = 1), apiEntry(path = "/acme/v1/other", version = 2)),
                listOf(apiEntry(method = "GET", version = 1), apiEntry(method = "POST", version = 2)),
            )
        pairs.forEach { entries ->
            val outcome = runCatching { service().apply(api(*entries.toTypedArray()), peer) }
            neverResolved()
            val refusal = outcome.exceptionOrNull() as? ApiException ?: error("expected row 11's refusal, got $outcome")
            refusal.shouldAnswer(STEP_MALFORMED, 400, malformed("objects_not_tied", "arm" to "endpoints"))
        }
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

    /** level 2 — one valid level-2 API entry: §A's nine members, in the table's order, its one `pins` row naming the pipeline. */
    private fun apiEntry(
        path: String = "/acme/v1/orders",
        method: String = "GET",
        version: Int = 1,
        pipelineVersion: Int = 1,
    ): ObjectNode =
        mapper.createObjectNode().apply {
            put("path", path)
            put("method", method)
            put("version", version)
            put("body_hash", "h-api-$version")
            put("pipeline", "acme/orders")
            put("pipeline_version", pipelineVersion)
            put("timeout_seconds", 30)
            put("description", "Orders")
            putArray("pins").add(apiPin(pipelineVersion))
        }

    private fun apiPin(version: Int): ObjectNode = pin(A, version, key = "acme/orders")

    private fun api(vararg entries: ObjectNode): PromotionWire.Batch = step(arms = mapOf("endpoints" to entries.toList()))

    private fun ObjectNode.omitting(member: String): ObjectNode = apply { remove(member) }

    /** [member] set to [value] as that JSON type: a `Long` an integral number, a `Double` a fraction, [ABSENT] removed. */
    private fun ObjectNode.having(
        member: String,
        value: Any?,
    ): ObjectNode =
        apply {
            when (value) {
                ABSENT -> remove(member)
                null -> putNull(member)
                is Long -> put(member, value)
                is Int -> put(member, value)
                is Double -> put(member, value)
                is String -> put(member, value)
                else -> error("no JSON form for $value")
            }
        }

    private companion object {
        const val RUN_ID = "0b6c2f4e-1d3a-4c5b-8e7f-9a0b1c2d3e4f"
        const val A = "a0000000-0000-4000-8000-00000000000a"
        const val B = "b0000000-0000-4000-8000-00000000000b"
        const val STEP_MALFORMED = PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
        const val MAX_INT = Int.MAX_VALUE
        const val WRAPS_TO_ONE = 4_294_967_297L

        /** One past `Int.MAX_VALUE`: narrowed to an `Int` it is `Int.MIN_VALUE`, a value row 10a would admit for a timeout. */
        const val WRAPS_TO_NEGATIVE = 2_147_483_648L

        /** A member removed by [with]. */
        val ABSENT = Any()
    }
}
