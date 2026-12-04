package co.datapipelines.web.pipelines

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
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
 */
class PromotionControllerTest {
    private val inventoryService = mockk<PromotionInventoryService>()
    private val receiveService = mockk<PromotionReceiveService>()
    private val controller = PromotionController(inventoryService, receiveService)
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
    fun clearContext() = SecurityContextHolder.clearContext()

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
        const val RUN_ID = "5e0c9d1a-7b42-4c3e-8a6f-0d1e2f3a4b5c"
        const val A_ID = "6a7b8c9d-0e1f-4a2b-9c3d-4e5f6a7b8c9d"
        const val B_ID = "1b2c3d4e-5f6a-4b7c-8d9e-0f1a2b3c4d5e"
    }
}
