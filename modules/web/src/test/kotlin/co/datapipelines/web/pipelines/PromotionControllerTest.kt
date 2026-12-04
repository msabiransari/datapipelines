package co.datapipelines.web.pipelines

import co.datapipelines.application.lake.LakeDefaultCatalogs
import co.datapipelines.application.lake.LakeNameStates
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceNotFoundException
import co.datapipelines.datasources.LakeRegisteredTable
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.datasources.SqlTableReferenceExtractor
import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.api.CorrelationId
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

/**
 * [PromotionController] — the two receiver routes' unit contract beside the
 * two-deployment E2E that exercises them over HTTP: `inventory` delegates with the
 * TRIMMED workspace name (the sender sends names, and whitespace is not identity),
 * and `push` hands the step to the receive service as bound and answers its report as the
 * envelope's `data` — since #523 the step's answer: the six counts and one `objects` row per
 * object of the step (rest-api §18.2). The URL-space key gate (`PromotionServerKeyFilter`) is
 * that filter's own suite's subject.
 *
 * #792 — the third route, `lakeTableStates`, over the REAL [PromotionLakeTableStatesService] and the real
 * [LakeNameStates] on [LakeA2Deployment]'s fakes (§A.2's registry). The registry fake and the workspace lookup COUNT
 * their reads, so a refusal the route makes "before any read" is asserted by a count of zero.
 */
class PromotionControllerTest {
    private val inventoryService = mockk<PromotionInventoryService>()
    private val receiveService = mockk<PromotionReceiveService>()
    private val registryReads = mutableListOf<String>()
    private val lookups = mutableListOf<String>()
    private val lakeTableStatesService =
        PromotionLakeTableStatesService(
            { name ->
                lookups += name
                LakeA2Deployment.workspaceIdOf(name)
            },
            LakeA2Deployment.states(registryReads),
        )
    private val controller = PromotionController(inventoryService, receiveService, lakeTableStatesService)
    private val peer =
        AuthenticatedPrincipal(
            userId = UUID.randomUUID(),
            email = "dpk_peer@keys.invalid",
            displayName = "prod-receiver",
            authMethod = AuthMethod.PROMOTION,
            keyId = "dpk_PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    @AfterEach
    fun clearContext() {
        SecurityContextHolder.clearContext()
        MDC.remove(CorrelationId.MDC_KEY)
    }

    /** #792 §A.2 — the literal request file in, the literal answer file out, compared as JSON trees. */
    @Test
    fun `the lake question - the request file in, the answer file out, under the fixed correlation id`() {
        MDC.put(CorrelationId.MDC_KEY, LakeA2Deployment.CORRELATION_ID)

        val answer = controller.lakeTableStates(LakeA2Deployment.resource("lake-table-states-request.json"))

        StrictRequestBodies.MAPPER.valueToTree<JsonNode>(answer) shouldBe LakeA2Deployment.resource("lake-table-states-answer.json")
        lookups shouldContainExactly listOf("acme")
    }

    /**
     * #792 (record A27) — R10's example, on the receiver: the record's three-row request and answer as LITERALS, each
     * equal to rows 2, 3 and 7 of the two fixture files (selected by datasource AND the three written parts), and the
     * route's answer to the literal request equal to the literal answer.
     */
    @Test
    fun `R10's example - three rows of the fixture, and the route answers the record's literal answer`() {
        MDC.put(CorrelationId.MDC_KEY, LakeA2Deployment.CORRELATION_ID)
        val request = StrictRequestBodies.MAPPER.readTree(LakeA2Deployment.R10_REQUEST)
        val literal = StrictRequestBodies.MAPPER.readTree(LakeA2Deployment.R10_ANSWER)

        withClue("the record's documents are rows 2, 3 and 7 of the fixture files") {
            LakeA2Deployment.r10Of("lake-table-states-request.json") shouldBe request
            LakeA2Deployment.r10Of("lake-table-states-answer.json") shouldBe literal
        }
        val answer = StrictRequestBodies.MAPPER.valueToTree<JsonNode>(controller.lakeTableStates(request))

        answer shouldBe literal
        answer.at("/data/rows").map { it.path("state").asText() } shouldBe listOf("absent", "unresolved", "not_checked")
        answer.at("/data/rows").map { it.has("resolved") } shouldBe listOf(true, false, false)
    }

    /** #792 route 2 — more than 500 rows: the route's own refusal, by path, before any read. */
    @Test
    fun `the lake question refuses 501 rows before any read`() {
        val refusal = shouldThrow<ApiException> { controller.lakeTableStates(lakeBody("acme", List(501) { ROW })) }

        refusal.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        refusal.message shouldBe "'rows' must be an array of at most 500 rows."
        refusal.details shouldBe mapOf("reason" to "wrong_type", "path" to "rows", "expected" to "an array of at most 500 rows")
        (lookups + registryReads) shouldBe emptyList()
    }

    /** #792 route 3 — a null row, named by the index of the FIRST null, before any read. */
    @Test
    fun `the lake question refuses a null row by its first index before any read`() {
        val refusal = shouldThrow<ApiException> { controller.lakeTableStates(lakeBody("acme", listOf(ROW, "null", ROW, "null"))) }

        refusal.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
        refusal.message shouldBe "'rows[1]' must be an object."
        refusal.details shouldBe mapOf("reason" to "wrong_type", "path" to "rows[1]", "expected" to "an object")
        (lookups + registryReads) shouldBe emptyList()
    }

    /** #792 U1 and U2 — two defects at once: the route's count comes before its null check, both before the lookup. */
    @Test
    fun `U1 and U2 - the row count first, then the first null, both before the unknown workspace`() {
        val u1 = shouldThrow<ApiException> { controller.lakeTableStates(lakeBody("zz-unknown", listOf("null") + List(500) { ROW })) }
        val u2 =
            shouldThrow<ApiException> {
                controller.lakeTableStates(lakeBody("zz-unknown", List(500) { if (it == 3 || it == 7) "null" else ROW }))
            }

        u1.details["path"] shouldBe "rows"
        u2.details["path"] shouldBe "rows[3]"
        u2.message shouldBe "'rows[3]' must be an object."
        (lookups + registryReads) shouldBe emptyList()
    }

    /** #792 route 4 — an unknown name (after the trim; a blank one too) is the inventory's own 404, the name carried. */
    @Test
    fun `the lake question answers an unknown or blank workspace with the inventory's own not_found`() {
        listOf("zz-missing-792" to "zz-missing-792", "   " to "", " zz-missing-792 " to "zz-missing-792").forEach { (sent, asked) ->
            withClue("workspace '$sent'") {
                val refusal = shouldThrow<WorkspaceNotFoundException> { controller.lakeTableStates(lakeBody(sent, listOf(ROW))) }

                refusal.message shouldBe "Workspace '$asked' not found."
                refusal.details shouldBe mapOf("workspace" to asked)
            }
        }
        lookups shouldBe listOf("zz-missing-792", "", "zz-missing-792")
        registryReads shouldBe emptyList()
    }

    /** #792 — the binder's RED twins: each refusal names its path, and the service is never reached. */
    @Test
    fun `the lake question's binder refuses each malformed body by path before any read`() {
        val cases =
            listOf(
                """{"workspace":"acme"}""" to Triple("missing", "rows", null),
                """{"workspace":"acme","rows":[{"datasource":"lake_main"}]}""" to Triple("missing", "rows[0].written", null),
                """{"workspace":"acme","rows":[{"datasource":"lake_main","written":{}}]}""" to
                    Triple("missing", "rows[0].written.table", null),
                """{"workspace":"acme","rows":[{"datasource":12,"written":{"table":"t"}}]}""" to
                    Triple("wrong_type", "rows[0].datasource", "a string"),
                """{"workspace":"acme","rows":[{"datasource":"d","written":{"schema":true,"table":"t"}}]}""" to
                    Triple("wrong_type", "rows[0].written.schema", "a string"),
                """{"workspace":"acme","rows":{}}""" to Triple("wrong_type", "rows", "an array"),
            )
        cases.forEach { (body, expected) ->
            withClue(body) {
                val refusal = shouldThrow<ApiException> { controller.lakeTableStates(StrictRequestBodies.MAPPER.readTree(body)) }

                refusal.code shouldBe PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE
                refusal.details["reason"] shouldBe expected.first
                refusal.details["path"] shouldBe expected.second
                refusal.details["expected"] shouldBe expected.third
            }
        }
        (lookups + registryReads) shouldBe emptyList()
    }

    /**
     * #792 — the admitted shapes, each answered: 500 rows; an unknown member (a cross-version wire); a `written` with only
     * `table` (answered with its three members); the same row twice (two answers); a padded workspace (the ROUTE trims).
     */
    @Test
    fun `the lake question admits 500 rows, an unknown member, a bare written, a repeated row and a padded workspace`() {
        val five = controller.lakeTableStates(lakeBody("acme", List(500) { ROW })).data
        val unknown =
            controller.lakeTableStates(
                StrictRequestBodies.MAPPER.readTree(
                    """{"workspace":"acme","from_the_future":1,"rows":[{"datasource":"pg_ops","later":2,"written":{"table":"t","x":3}}]}""",
                ),
            )
        val twice = controller.lakeTableStates(lakeBody(" acme ", listOf(ROW, ROW))).data

        five.rows.size shouldBe 500
        unknown.data.rows
            .single()
            .state shouldBe "not_checked"
        StrictRequestBodies.MAPPER.valueToTree<JsonNode>(unknown).at("/data/rows/0/written") shouldBe
            StrictRequestBodies.MAPPER.readTree("""{"catalog":null,"schema":null,"table":"t"}""")
        twice.rows.size shouldBe 2
        twice.rows[0] shouldBe twice.rows[1]
        lookups shouldBe listOf("acme", "acme", "acme")
    }

    /**
     * #792 measurement B2 (receiver side) — the bytes of the route's answer to 500 rows whose written schema and table are
     * each 64 characters long, on `lake_main` (so every row resolves and is answered `absent` WITH its `resolved`: the
     * largest row the route writes), serialized by the module's JSON mapper inside the success envelope. Printed; no
     * number is a gate.
     */
    @Test
    fun `B2 - the route's answer to 500 rows of 64-character names`() {
        val long = "n".repeat(NAME_LENGTH - 4)
        val rows = List(500) { """{"datasource":"lake_main","written":{"schema":"s%03d$long","table":"t%03d$long"}}""".format(it, it) }

        val answer = controller.lakeTableStates(lakeBody("acme", rows))

        answer.data.rows
            .map { it.state }
            .distinct() shouldBe listOf("absent")
        val bytes = StrictRequestBodies.MAPPER.writeValueAsBytes(answer).size
        println("event=792.b2 side=receiver rows=500 name_chars=$NAME_LENGTH answer_bytes=$bytes")
    }

    private fun lakeBody(
        workspace: String,
        rows: List<String>,
    ): JsonNode = StrictRequestBodies.MAPPER.readTree("""{"workspace":"$workspace","rows":[${rows.joinToString(",")}]}""")

    @Test
    fun `inventory returns the service's answer`() {
        val inventory =
            PromotionWire.Inventory(
                deployment = "prod",
                authoringEnabled = false,
                workspace = "acme",
                pipelines = listOf(PromotionWire.Entry("p", 1, "h")),
                templates = emptyList(),
                datasources = listOf("pg"),
            )
        every { inventoryService.inventoryOf("acme") } returns inventory

        val response = controller.inventory(workspace = "  acme  ")

        response.data shouldBe inventory
        verify(exactly = 1) { inventoryService.inventoryOf("acme") }
    }

    @Test
    fun `push applies the batch through the receive service`() {
        val batch =
            PromotionWire.Batch(
                workspace = "acme",
                sourceEnv = "staging",
                keyFingerprint = "sha256:abc",
                runId = RUN_ID,
            )
        val applied =
            PromotionWire.Applied(
                workspace = "acme",
                sourceEnv = "staging",
                templates = 0,
                pipelines = 0,
            )
        every { receiveService.apply(batch, peer) } returns applied
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(peer, null, emptyList())

        val response = controller.push(StrictRequestBodies.MAPPER.valueToTree(batch))

        response.data shouldBe applied
        // #215 C4: the batch is applied AS the authenticated peer — its identity is what the
        // received rows are attributed to.
        verify(exactly = 1) { receiveService.apply(batch, peer) }
    }

    @Test
    fun `push hands the receiver a level-2 API step as decoded, its method and pins included`() {
        // level 2: an API entry is a JSON node read the way the five arms are; the route hands the receive service the
        // decoded step, `method` and the one `pins` row as sent, and the step check (PromotionReceiveStepShapeTest)
        // judges it there. The `"bindings": []` in the text is an older sender's member: the step check reads none of it.
        val tree =
            StrictRequestBodies.MAPPER.readTree(
                """
                {"workspace": "acme", "source_env": "staging", "key_fingerprint": "sha256:abc", "run_id": "$RUN_ID",
                 "endpoints": [{"path": "/finance/v1/payments", "method": "POST", "version": 1, "body_hash": "h1",
                   "pipeline": "payments", "pipeline_version": 3, "timeout_seconds": 30, "description": "",
                   "pins": [{"family": "pipeline", "key": "payments", "version": 3, "id": "p-id", "body_hash": "ph"}],
                   "bindings": []}]}
                """.trimIndent(),
            )
        every { receiveService.apply(any(), peer) } returns
            PromotionWire.Applied(workspace = "acme", sourceEnv = "staging", templates = 0, pipelines = 0)
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(peer, null, emptyList())

        controller.push(tree)

        verify(exactly = 1) {
            receiveService.apply(
                match {
                    val entry = it.endpoints.single()
                    entry.path("method").asText() == "POST" &&
                        entry.path("path").asText() == "/finance/v1/payments" &&
                        entry
                            .path("pins")
                            .single()
                            .path("key")
                            .asText() == "payments"
                },
                peer,
            )
        }
    }

    /**
     * #523 — the answer's shape, as the route writes it: `data` holds the workspace, the source, the six counts and the
     * `objects` array — one row per object in the order of its first entry, each `family`, `id`, `object_created`,
     * `serving_version` (JSON `null` WRITTEN when the object serves none) and its `outcomes` in the step's order. The
     * sender's answer rule reads exactly these members (PromotionRunnerTest); a member renamed or dropped here is red.
     */
    @Test
    fun `push answers the step's report - the six counts and one objects row per object, serving_version null written`() {
        every { receiveService.apply(any(), peer) } returns twoObjectReport()
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(peer, null, emptyList())
        val step =
            StrictRequestBodies.MAPPER.readTree(
                """{"workspace":"acme","source_env":"staging","key_fingerprint":"sha256:abc","run_id":"$RUN_ID"}""",
            )

        val data = StrictRequestBodies.MAPPER.valueToTree<JsonNode>(controller.push(step)).path("data")

        data.fieldNames().asSequence().toList() shouldContainExactly
            listOf(
                "workspace",
                "source_env",
                "templates",
                "pipelines",
                "endpoints",
                "parameter_sets",
                "visualizations",
                "dashboards",
                "objects",
            )
        listOf("templates", "pipelines", "endpoints", "parameter_sets", "visualizations", "dashboards")
            .map { data.path(it).asInt() } shouldBe listOf(0, 3, 0, 0, 0, 0)
        data.path("objects").map { it.path("id").asText() } shouldBe listOf(B_ID, A_ID)
        data.path("objects").forEach { row ->
            row.fieldNames().asSequence().toList() shouldContainExactly
                listOf("family", "id", "object_created", "serving_version", "outcomes")
        }
        data.at("/objects/0/serving_version").asInt() shouldBe 2
        data.at("/objects/1/serving_version").isNull shouldBe true
        data.at("/objects/0/object_created").booleanValue() shouldBe true
        data.at("/objects/1/object_created").booleanValue() shouldBe false
        data.at("/objects/0/outcomes").map { it.path("version").asInt() to it.path("outcome").asText() } shouldBe
            listOf(1 to "added", 2 to "added")
        data.at("/objects/1/outcomes").map { it.path("version").asInt() to it.path("outcome").asText() } shouldBe
            listOf(1 to "unchanged")
        verify(exactly = 1) { receiveService.apply(match { it.runId == RUN_ID }, peer) }
    }

    /**
     * level 2 — REVERSED on purpose from #1153's "a GET entry is written without a method member": an API entry only ever
     * goes to a level-2 receiver (R4.1), and there `method` is written for a GET too (§A).
     */
    @Test
    fun `a GET entry is written WITH its method member at level 2`() {
        val entry =
            PromotionWire.EndpointEntry(
                path = "/finance/v1/revenue",
                method = "GET",
                version = 1,
                bodyHash = "h1",
                pipeline = "revenue",
                pipelineVersion = 2,
                timeoutSeconds = 30,
                description = "",
            )

        val written = StrictRequestBodies.MAPPER.valueToTree<JsonNode>(entry)

        written.path("method").asText() shouldBe "GET"
        written.fieldNames().asSequence().toList() shouldBe
            listOf("path", "method", "version", "body_hash", "pipeline", "pipeline_version", "timeout_seconds", "description")
    }

    /** A step of two pipelines: B created and serving 2 with two releases added, then A stored without a pointer. */
    private fun twoObjectReport() =
        PromotionWire.Applied(
            workspace = "acme",
            sourceEnv = "staging",
            templates = 0,
            pipelines = 3,
            objects =
                listOf(
                    PromotionWire.AppliedObject(
                        family = "pipeline",
                        id = B_ID,
                        objectCreated = true,
                        servingVersion = 2,
                        outcomes = listOf(outcome(1, "added"), outcome(2, "added")),
                    ),
                    PromotionWire.AppliedObject(
                        family = "pipeline",
                        id = A_ID,
                        objectCreated = false,
                        servingVersion = null,
                        outcomes = listOf(outcome(1, "unchanged")),
                    ),
                ),
        )

    private fun outcome(
        version: Int,
        outcome: String,
    ) = PromotionWire.AppliedOutcome(version = version, outcome = outcome)

    private companion object {
        /** One valid row of a LAKE datasource the fixture's workspace sees. */
        const val ROW = """{"datasource":"lake_main","written":{"catalog":null,"schema":"north","table":"events"}}"""
        const val RUN_ID = "5e0c9d1a-7b42-4c3e-8a6f-0d1e2f3a4b5c"

        /** #792 B2 — the length of each long name. */
        const val NAME_LENGTH = 64
        const val A_ID = "6a7b8c9d-0e1f-4a2b-9c3d-4e5f6a7b8c9d"
        const val B_ID = "1b2c3d4e-5f6a-4b7c-8d9e-0f1a2b3c4d5e"
    }
}

/**
 * #792 §A.2's deployment, as fakes: workspace `acme` sees `lake_main` (LAKE, default catalog `lakecat`, registered
 * `north.events` and `south.orders`), `lake_file` (LAKE, no default catalog known, registered `north.events`) and `pg_ops`
 * (not LAKE); no datasource is named `lake_none`. The parser is the real one. The registry fake records every name read.
 */
internal object LakeA2Deployment {
    const val CORRELATION_ID = "0b6f1a52-7c3e-4d7a-9f0e-5a1c2b3d4e5f"
    val ACME: UUID = UUID.fromString("7920a2a2-0000-4000-8000-000000000001")

    /** The design record's R10 request, copied literally. */
    const val R10_REQUEST = """
        { "workspace": "acme",
          "rows": [
            { "datasource": "lake_main", "written": { "catalog": "lakecat", "schema": "north",  "table": "trips" } },
            { "datasource": "lake_main", "written": { "catalog": null,      "schema": null,     "table": "orders" } },
            { "datasource": "pg_ops",    "written": { "catalog": null,      "schema": "public", "table": "users" } } ] }
    """

    /** The design record's R10 answer, copied literally. */
    const val R10_ANSWER = """
        { "schema_version": 1, "correlation_id": "0b6f1a52-7c3e-4d7a-9f0e-5a1c2b3d4e5f",
          "data": { "rows": [
            { "datasource": "lake_main", "written": { "catalog": "lakecat", "schema": "north",  "table": "trips" },
              "state": "absent", "resolved": { "namespace": ["north"], "table": "trips" } },
            { "datasource": "lake_main", "written": { "catalog": null,      "schema": null,     "table": "orders" },
              "state": "unresolved" },
            { "datasource": "pg_ops",    "written": { "catalog": null,      "schema": "public", "table": "users" },
              "state": "not_checked" } ] } }
    """

    /** The inventory's lookup on this deployment: `acme` only, anything else its `workspace.not_found`. */
    fun workspaceIdOf(name: String): UUID = if (name == "acme") ACME else throw WorkspaceNotFoundException(name)

    fun states(registryReads: MutableList<String>): LakeNameStates =
        LakeNameStates(
            DatasourceRegistry { name, workspaceId ->
                when {
                    workspaceId != ACME -> null
                    name == "lake_main" || name == "lake_file" -> DatasourceFacts(Dialect.LAKE)
                    name == "pg_ops" -> DatasourceFacts(Dialect.POSTGRES)
                    else -> null
                }
            },
            LakeTableCatalog { name ->
                registryReads += name
                when (name) {
                    "lake_main" -> listOf(table("north", "events"), table("south", "orders"))
                    "lake_file" -> listOf(table("north", "events"))
                    else -> emptyList()
                }
            },
            LakeDefaultCatalogs { name, _ -> if (name == "lake_main") "lakecat" else null },
            SqlTableReferenceExtractor(),
        )

    /** A fixture file under `promotion-wire/`, as a tree. */
    fun resource(name: String): JsonNode =
        checkNotNull(javaClass.getResourceAsStream("/promotion-wire/$name")) { "no fixture $name" }.use {
            StrictRequestBodies.MAPPER.readTree(it)
        }

    /**
     * Rows 2, 3 and 7 of a fixture file, in that order, its envelope kept — each selected by its datasource AND its three
     * written parts (row 4 is another `trips`), never by position or by the table's name alone.
     */
    fun r10Of(name: String): JsonNode {
        val tree = resource(name).deepCopy<JsonNode>()
        val holder = (tree.get("data") ?: tree) as com.fasterxml.jackson.databind.node.ObjectNode
        val wanted =
            listOf(
                listOf("lake_main", "lakecat", "north", "trips"),
                listOf("lake_main", null, null, "orders"),
                listOf("pg_ops", null, "public", "users"),
            )
        val rows = holder.get("rows").toList()
        val picked =
            wanted.map { key ->
                rows.single { row ->
                    val written = row.path("written")
                    listOf(
                        row.path("datasource").asText(),
                        written.path("catalog").takeUnless { it.isNull || it.isMissingNode }?.asText(),
                        written.path("schema").takeUnless { it.isNull || it.isMissingNode }?.asText(),
                        written.path("table").asText(),
                    ) == key
                }
            }
        holder.putArray("rows").addAll(picked)
        return tree
    }

    private fun table(
        namespace: String,
        name: String,
    ) = LakeRegisteredTable(listOf(namespace), name, "parquet", "s3://b/$namespace/$name", null, null)
}
